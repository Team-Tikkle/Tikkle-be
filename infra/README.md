# Tikkle 운영 인프라

운영 AWS 자원은 모두 `infra/terraform` 코드로 만든다. 콘솔에서 손으로 만들거나 고치지 않는다 — 고칠 일이 있으면 코드를 고쳐 PR로 올리고, 머지한 뒤 `terraform apply` 한다.
리전은 서울(`ap-northeast-2`)이다. 리전이 정해진 것(Route 53 헬스 체크 지표, 루트 로그인 이벤트)만 `us-east-1`에 둔다.

장애가 났을 때와 운영 작업(값 바꾸기, 서버 다시 만들기, DB 복원 등)은 [RUNBOOK.md](RUNBOOK.md)에 있다.

## 1. 구성

```
앱 ──HTTPS──▶ api.tikkle.xyz (Route 53, tikkle.xyz 호스팅 영역)
                 │
                 ▼
           Elastic IP  ← 고정. 업비트·CoolSMS에 허용 IP로 등록돼 있다
                 │
  EC2 t4g.medium 1대 (Amazon Linux 2023 arm64, 퍼블릭 서브넷)
  ├─ nginx        TLS(certbot), 요청 수 제한, 본문 크기 제한, SSE 프록시, /healthz
  ├─ tikkle-be    앱 컨테이너. 127.0.0.1:8080(API)·8081(헬스) — 밖에서 직접 닿지 않는다
  └─ tikkle-redis Redis 7 컨테이너. AOF 영속화
                 │ 3306 (서버 보안 그룹에서만)
                 ▼
  RDS MySQL 8.4 db.t4g.micro (프라이빗 서브넷, 인터넷 연결 없음)
```

| 영역 | 무엇 | 파일 (`infra/terraform/live/`) |
| --- | --- | --- |
| 네트워크 | VPC `10.10.0.0/16`. 퍼블릭 서브넷 2개(서버), 프라이빗 서브넷 2개(DB). NAT Gateway 없음 | `network.tf` |
| 보안 그룹 | 서버: 80·443만 열림, 22번 없음. DB: 서버 보안 그룹에서 오는 3306만 | `security_groups.tf` |
| 서버 | EC2 1대. 디스크 30GB gp3 암호화, IMDSv2만, 키 페어 없음(접속은 Session Manager), 종료 방지, 하드웨어 장애 때 같은 IP로 자동 복구 | `server.tf` |
| 첫 부팅 준비 | 패키지·보안 업데이트 자동 적용·Docker·스왑 2GB·nginx·certbot 설치와 인증서 발급. 앱은 넣지 않는다(배포 때 온다) | `server_user_data.sh.tftpl` |
| 고정 IP | Elastic IP 1개. 코드로 지우지 못하게 막아 두었다 | `eip.tf` |
| DNS | `api.tikkle.xyz` → Elastic IP | `dns.tf` |
| DB | RDS MySQL 8.4, Single-AZ, 20GB(최대 50GB 자동 증가), 암호화, 자동 백업 7일, 삭제 방지, 시간대 `Asia/Seoul`, TLS 강제 | `database.tf` |
| 이미지 | ECR `tikkle-be`. 태그는 커밋 SHA, 최근 10개만 남긴다 | `ecr.tf` |
| 비밀값 | SSM Parameter Store `/tikkle/prod/` 아래 12개(SecureString) | `ssm_app.tf`, `ssm_db.tf`, `../scripts/put-app-secrets.ps1` |
| 서버 권한 | Session Manager 접속·배포 명령 받기, ECR `tikkle-be` 읽기, `/tikkle/prod` 값 읽기, 앱 로그 쓰기 | `iam_server.tf` |
| 배포 권한 | GitHub Actions OIDC 역할(액세스 키 없음). 이 레포의 `main`에서 돈 워크플로만, 태그 `Role=api` 서버에만 명령 | `iam_github.tf` |
| 관측 | 로그 그룹 `/tikkle/app`(30일), 알람 → SNS 메일, 밖에서 보는 `/healthz` 헬스 체크, 루트 계정 로그인 알림 | `monitoring.tf` |
| 감사·계정 | CloudTrail(S3 보관), IAM Access Analyzer, 계정 기본 EBS 암호화, S3 퍼블릭 접근 차단 | `audit.tf`, `account.tf` |
| 예산 | 월 예산 알림(실제 50·80·100%, 예측 100%) | `budget.tf` |

### nginx 제한 값 (`infra/nginx/tikkle.conf`)

본문 크기는 전역 1MB, 결제 수신(`POST /api/payments`)만 16KB다. 요청 수는 접속 IP 기준으로 세고, 넘으면 429로 답한다.

| 대상 | 경로 | 제한 |
| --- | --- | --- |
| SMS 발송·확인 | `/api/auth/sms/*`, `/api/auth/password/reset-sms/*` | 분당 3회 + 한 번에 5회까지 더 |
| 로그인·가입·비밀번호 재설정 | `/api/auth/login`, `/api/auth/signup`, `/api/auth/password/reset` | 분당 10회 + 한 번에 10회까지 더 |
| 결제 수신 | `POST /api/payments` (같은 주소의 GET은 세지 않는다) | 분당 30회 + 한 번에 20회까지 더 |
| 동시 연결 | 모든 경로(SSE 포함) | IP당 20개 |

토큰 재발급(`/api/auth/reissue`)처럼 앱이 자동으로 부르는 경로는 요청 수를 세지 않는다. 밖에서 열린 actuator 경로는 `/healthz` 하나뿐이다(서버 안 8081의 헬스 응답만 넘긴다).
앞에 로드 밸런서나 CDN을 두면 nginx가 보는 접속 IP가 그쪽 주소가 되어 모든 사용자가 한 IP로 세진다. 그때는 실제 클라이언트 IP를 읽는 설정(`real_ip_header` 등)을 함께 넣는다.

nginx 설정을 바꿨을 때 서버에 반영하는 방법은 RUNBOOK "nginx 설정을 바꿨을 때"(배포는 nginx를 건드리지 않는다).

### 서버의 상태

서버에는 다시 만들 수 없는 상태가 없다. 앱과 배포 파일은 이미지에, 설정·비밀값은 SSM에, 데이터는 RDS에 있다. Redis에는 잃어도 되는 것만 있다 — 로그인 유지 토큰(잃으면 사용자가 다시 로그인한다), 중복 결제 차단 키(DB의 거래 ID 유일 제약이 한 번 더 막는다), 문자 인증 상태와 발송 횟수, DB에서 다시 만드는 설정 캐시. 그래서 서버 디스크는 백업하지 않는다.

## 2. Terraform 쓰는 법

구성은 두 개다.

| 디렉터리 | 무엇 | 언제 |
| --- | --- | --- |
| `infra/terraform/bootstrap` | Terraform 상태를 담는 S3 버킷 | 계정에 처음 한 번 |
| `infra/terraform/live` | 위 1장의 모든 운영 자원 | 인프라를 바꿀 때마다 |

### 처음 한 번 (새 PC)

1. AWS에 로그인한다: `aws login --profile tikkle`. 이후 명령은 `AWS_PROFILE=tikkle`(PowerShell은 `$env:AWS_PROFILE = "tikkle"`)로 실행한다.
2. git에 올리지 않는 파일 두 개를 만든다.
   - `infra/terraform/backend.hcl` — `bucket = "<상태 버킷 이름>"` 한 줄. 버킷 이름에 계정 번호가 들어가 레포에 적지 않는다.
   - `infra/terraform/live/terraform.tfvars` — `terraform.tfvars.example`을 복사해 알림 받을 메일 주소를 넣는다.
3. `infra/terraform/live`에서 `terraform init -backend-config=../backend.hcl`.

### 바꿀 때

1. 브랜치에서 `.tf`를 고치고 `terraform plan`으로 바뀌는 것을 확인한다. 교체(`must be replaced`)·삭제가 있으면 왜 그런지 먼저 확인한다.
2. PR을 올린다. `infra/terraform/**`만 바뀐 머지는 앱을 다시 배포하지 않는다.
3. 머지한 뒤 최신 `main`에서 `terraform plan` → `terraform apply`.

### 알아 둘 것

- 서버의 AMI·첫 부팅 스크립트를 바꿔도 `plan`은 서버를 바꾸지 않는다(`ignore_changes`). 반영하려면 서버를 일부러 교체한다 — RUNBOOK "서버 다시 만들기".
- 지우지 못하게 막아 둔 것: Elastic IP·RDS·앱 비밀값 2개(`prevent_destroy`), RDS(삭제 방지), 서버(종료 방지). 지워야 하면 막은 설정을 먼저 푼다.
- 비밀값 12개 가운데 JWT 서명 키·업비트 키 암호화 키·DB 비밀번호는 Terraform이 적용할 때 AWS가 난수로 만들어 SSM에 바로 넣는다. 상태 파일에 남지 않고 사람도 보지 않는다. 나머지(결제 서명 키, 외부 API 키, FCM 자격 증명, DB 주소·사용자 이름)는 `put-app-secrets.ps1`로 넣거나 Terraform이 RDS에서 읽어 넣는다. SSM 값을 바꾼 뒤에는 다시 배포해야 앱에 반영된다(RUNBOOK).

## 3. 배포와 되돌리기

`main`에 머지하면 `.github/workflows/deploy.yml`이 운영 서버에 바로 배포한다. 스테이징은 없다.

1. **PR 테스트**: `main`으로 가는 PR은 `ci.yml`의 `test`(Testcontainers로 MySQL·Redis를 띄워 전체 테스트)를 통과해야 머지할 수 있다(`main` 보호).
2. **빌드**: jar를 만들고(테스트는 PR에서 통과했으므로 다시 돌리지 않는다) 이미지를 만들어 ECR에 커밋 SHA 태그로 올린다. 이미지에는 jar와 함께 `docker-compose.yml`·`infra/deploy-remote.sh`·`infra/deploy-env.py`·운영 yml이 들어간다 — 서버가 받는 배포 파일이 늘 그 커밋의 것이다.
3. **배포**: SSM 명령으로 태그 `Role=api` 서버에서 `deploy-remote.sh`를 실행한다. SSM 값으로 `.env`를 새로 만들고, 컨테이너를 바꿔 띄우고, 앱이 healthy가 될 때까지 기다린다. **실패하면 서버가 마지막으로 성공한 배포로 스스로 되돌리고 워크플로가 실패로 끝난다.**
4. 배포하는 동안 앱이 다시 뜨는 20~40초 동안 API가 502를 낼 수 있고, 입금·체결 폴러가 멈춘다. 진행 중인 결제 건(입금·체결 대기)이 없을 때 머지한다.

운영 이미지와 배포 과정에 들어가지 않는 파일(문서, `infra/terraform/**`, `infra/nginx/**`, 다른 워크플로 등 — `deploy.yml`의 `paths-ignore`)만 바뀐 머지는 배포하지 않는다.

**더 예전 버전으로 되돌리기**: Actions → `Tikkle Backend Rollback` → Run workflow(`main`) → 되돌릴 커밋 SHA(40자). ECR에 남은 최근 10개 이미지 중에서만 고를 수 있다. 같은 워크플로에 지금 돌고 있는 SHA를 넣으면 같은 이미지로 다시 배포한다(SSM 값을 바꿨을 때).

**DB 스키마**는 앱이 뜰 때 Flyway가 바꾼다(`src/main/resources/db/migration`). 이미지를 되돌려도 이미 적용된 마이그레이션은 되돌아가지 않는다 — 스키마를 바꾸는 PR은 옛 코드가 새 스키마에서도 뜨는지 확인한 뒤 머지한다.

## 4. 관측과 알람

앱·Redis 로그는 CloudWatch Logs `/tikkle/app`(스트림 `tikkle-be`·`tikkle-redis`)에 30일 남는다. 알람은 SNS로 메일을 보낸다. 메일 구독은 받는 사람이 확인 메일의 링크를 눌러야 시작된다.

| 알람 | 울리는 때 |
| --- | --- |
| `tikkle-app-errors` | 앱 ERROR 로그가 이어진다(5분 창 3개 중 2개에서 5줄 이상) |
| `tikkle-sms-send-failed` | 인증문자 발송 실패가 15분에 3건 이상 |
| `tikkle-deposit-poller-heartbeat` · `tikkle-trade-poller-heartbeat` | 입금·체결 폴러가 5분 동안 돌지 않았다 |
| `tikkle-ec2-status-check` | 서버 상태 검사 실패(2분) |
| `tikkle-ec2-cpu-high` · `tikkle-rds-cpu-high` | CPU 평균 80% 초과 15분 |
| `tikkle-rds-free-storage-low` | DB 여유 저장 공간 2GiB 미만 |
| `tikkle-rds-freeable-memory-low` | DB 여유 메모리 100MiB 미만 15분 |
| `tikkle-api-healthz` | 밖에서 `https://api.tikkle.xyz/healthz`가 실패한다 |
| 루트 계정 로그인 | 루트 계정으로 콘솔에 로그인했다 |
| 인증서 만료 | `cert-check.yml`이 매일 09:00 KST에 남은 날수를 보고 20일 미만이면 실패한다(GitHub이 메일로 알린다) |

알람마다 할 일은 RUNBOOK "알람별 할 일".

## 5. 규모와 확장 방침

**지금은 서버 1대다.** 코드가 한 대를 전제로 한다.

- 스케줄러(입금·체결 폴러, AI 후보 생성, 코인 동기화 등)에 분산 잠금이 없다. 두 대가 돌면 같은 결제 건을 두 번 처리할 수 있다.
- SSE 연결이 그 연결을 받은 서버의 메모리에만 있다.
- 배포 스크립트(`.github/scripts/deploy-via-ssm.sh`)는 `Role=api` 서버가 정확히 1대일 때만 배포한다.

여러 대로 나누고 자동으로 늘리는 구성(로드 밸런서, 스케줄러 잠금, 서버 간 SSE 이벤트 전달, 자동 확장)은 다음 작업으로 따로 설계한다. **그 전까지 서버를 2대 이상 띄우지 않는다.** 부하가 늘면 먼저 인스턴스 크기를 올린다(`server.tf`의 `instance_type`, 서버 재시작이 따른다).

## 6. 하지 않는 것

- **Elastic IP를 해제하거나 바꾸지 않는다.** 사용자들의 업비트 API 키와 CoolSMS가 이 IP를 허용 목록에 두고 있다. 바뀌면 모든 사용자의 업비트 주문과 인증문자가 멈춘다.
- NAT Gateway를 만들지 않는다(월 $32 이상). DB는 인터넷에 나갈 일이 없고 서버는 퍼블릭 서브넷에 있다.
- 서버에 SSH 키나 22번 포트를 열지 않는다. 접속은 Session Manager로만 한다.
- 콘솔에서 자원을 손으로 고치지 않는다. 급해서 고쳤다면 같은 내용을 코드에 넣어 `plan`이 깨끗해지게 한다.
