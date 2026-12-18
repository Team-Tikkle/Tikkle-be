# Tikkle 운영 대응

장애가 났을 때와 운영 작업을 할 때 보는 문서다. 구성은 [README.md](README.md)에 있다.

| 상황 | 절 |
| --- | --- |
| API가 응답하지 않는다(502, 시간 초과, `tikkle-api-healthz` 알람) | [1](#1-api가-응답하지-않을-때) |
| 배포 워크플로가 실패했다 | [2](#2-배포가-실패했을-때) |
| SSM 값(외부 API 키 등)을 바꿔야 한다 | [3](#3-ssm-값을-바꿀-때) |
| nginx 설정을 바꿨다 | [4](#4-nginx-설정을-바꿨을-때) |
| 서버를 새로 만들어야 한다(AMI 갱신, 서버 고장) | [5](#5-서버-다시-만들기) |
| DB를 예전 시점으로 되돌려 봐야 한다 | [6](#6-db-시점-복원) |
| 인증서 만료 경고 | [7](#7-인증서) |
| 업비트 주문·인증문자가 IP 문제로 실패한다 | [8](#8-허용-ip) |
| 알람 메일을 받았다 | [9](#9-알람별-할-일) |

**공통 원칙**

- 진행 중인 결제 건(입금·체결 대기)이 있을 때는 앱을 다시 띄우지 않는다. 어쩔 수 없으면 다시 뜬 뒤 그 건들이 이어서 처리되는지 본다(폴러는 DB 상태를 보고 이어 간다).
- 서버에서 고친 것은 서버를 다시 만들면 사라진다. 고친 내용은 코드에 넣는다.
- 로그·화면을 남에게 보낼 때 토큰·키·전화번호가 없는지 본다.

## 0. 접속과 기본 확인

### 접속

서버에는 SSH가 없다. Session Manager로 들어간다.

- 콘솔: EC2 → 인스턴스 → 이름 `tikkle-api` → 연결 → Session Manager → 연결
- CLI(Session Manager 플러그인 필요):

```powershell
aws ssm start-session --target <서버 ID> --profile tikkle --region ap-northeast-2
```

서버 ID는 콘솔에서 보거나 이렇게 찾는다.

```powershell
aws ec2 describe-instances --filters "Name=tag:Role,Values=api" "Name=instance-state-name,Values=running" --query "Reservations[].Instances[].InstanceId" --output text --profile tikkle --region ap-northeast-2
```

Windows 터미널의 Session Manager에서는 명령을 **한 줄씩** 붙여 넣는다. 여러 줄을 한 번에 붙이면 입력과 출력이 섞이고 글자가 빠진다.

### 로그

서버 밖에서: CloudWatch → 로그 그룹 `/tikkle/app` → 스트림 `tikkle-be`(앱)·`tikkle-redis`. 컨테이너가 지워진 뒤의 로그도 여기 남는다(30일).

```powershell
aws logs tail /tikkle/app --log-stream-names tikkle-be --since 30m --profile tikkle --region ap-northeast-2
```

서버 안에서: `sudo docker logs --tail 200 tikkle-be`

### 서버 기본 확인

| 확인 | 명령 | 정상 |
| --- | --- | --- |
| 컨테이너 | `sudo docker ps --format 'table {{.Names}}\t{{.Status}}'` | `tikkle-be`·`tikkle-redis` 둘 다 `Up … (healthy)` |
| 돌고 있는 버전 | `sudo docker inspect -f '{{.Config.Image}}' tikkle-be \| sed 's/.*://'` | 마지막으로 배포한 커밋 SHA(40자) |
| 앱 헬스 | `curl -s http://127.0.0.1:8081/actuator/health` | `"status":"UP"` |
| 자원 | `sudo docker stats --no-stream`, `free -m`, `df -h /` | 앱 2560MiB·Redis 256MiB 한도 아래, 디스크 여유 |
| 나가는 IP | `curl -s https://checkip.amazonaws.com` | Elastic IP와 같다(8절) |
| 배포 기록 | `sudo cat /opt/tikkle/deploy-history.log` | 마지막 줄이 `success` |
| nginx | `sudo systemctl status nginx --no-pager`, `sudo nginx -t` | `active (running)`, `syntax is ok` |

## 1. API가 응답하지 않을 때

1. 밖에서 본다: `curl -s -o /dev/null -w "%{http_code}\n" https://api.tikkle.xyz/healthz`
   - **연결이 안 되거나 시간 초과** — 서버나 nginx 문제다. EC2 콘솔에서 서버 상태 검사를 보고(9절 `tikkle-ec2-status-check`), 접속되면 nginx 상태를 본다.
   - **502** — nginx는 살아 있고 앱이 응답하지 않는다. 2번으로.
2. 서버에서 `sudo docker ps`로 `tikkle-be`를 본다.
   - 없음·`Restarting`·`unhealthy`면 `sudo docker logs --tail 200 tikkle-be`로 원인을 찾는다. 자주 있는 원인:

     | 로그 | 원인과 할 일 |
     | --- | --- |
     | Flyway 오류, `Schema-validation` | 마이그레이션이나 엔티티가 실제 스키마와 다르다. 직전 배포가 원인이면 그 전 버전으로 되돌린다(2절) |
     | `Could not resolve placeholder`, 기동 중 설정 값 오류 | SSM 값이 빠졌거나 잘못됐다(3절) |
     | DB 연결 실패 | RDS 상태(콘솔), DB 보안 그룹, `DB_URL` |
     | 메모리 부족 | `sudo docker inspect -f '{{.State.OOMKilled}}' tikkle-be`가 `true`면 컨테이너 한도(2560MiB)에 걸렸다 |

   - `Up (healthy)`인데 502면 nginx와 앱 사이 문제다. 앱의 API 포트가 답하는지(`curl -s -o /dev/null -w "%{http_code}\n" http://127.0.0.1:8080/api/notices` → 인증이 없어 `401`이면 앱은 답한다)와 `sudo tail -50 /var/log/nginx/error.log`를 본다.
3. 원인이 직전 배포면 바로 되돌린다(2절 "더 예전으로"). 원인을 고치는 것은 그 뒤에 한다.
4. 앱이 그냥 멈춰 있고 원인이 안 보이면 다시 띄운다: `sudo docker restart tikkle-be`. 컨테이너는 죽으면 스스로 다시 뜬다(`restart: unless-stopped`) — 계속 다시 뜨기만 하면 재시작으로는 안 고쳐진다.

## 2. 배포가 실패했을 때

Actions의 배포 run에서 어느 단계가 실패했는지 본다.

| 실패한 단계 | 서버 상태 | 할 일 |
| --- | --- | --- |
| 빌드·이미지 푸시 | 그대로(이전 버전이 계속 돈다) | 원인을 고쳐 다시 머지하거나, 일시적 문제면 run을 다시 실행(Re-run jobs) |
| 서버에 배포(SSM) — 로그에 `되돌리기 완료` | **서버가 스스로 직전 성공 배포로 되돌렸다** | 서비스는 직전 버전으로 돈다. 실패 원인은 CloudWatch `/tikkle/app`의 그 시각 로그(새 컨테이너는 지워졌다) |
| 서버에 배포 — `되돌리기도 healthy 가 되지 않았다` | 앱이 없을 수 있다 | 1절. 급하면 되돌리기 워크플로로 확실히 돌던 SHA를 배포한다 |
| 서버에 배포 — `태그 Role=api 인 서버를 찾지 못했다` | 서버가 SSM에 연결되지 않았다 | 서버가 켜져 있는지, 상태 검사를 본다. 서버가 2대 이상이어도 이 단계에서 멈춘다(README 5절) |

**더 예전으로 되돌리기**: Actions → `Tikkle Backend Rollback` → Run workflow(브랜치 `main`) → `image_tag`에 되돌릴 커밋 SHA(40자). ECR에는 최근 10개 이미지만 남는다. 되돌려도 DB 마이그레이션은 되돌아가지 않는다.

## 3. SSM 값을 바꿀 때

앱은 뜰 때 서버의 `.env`를 읽고, `.env`는 배포할 때마다 SSM `/tikkle/prod/`에서 새로 만든다. **SSM 값만 바꿔서는 반영되지 않는다 — 다시 배포해야 한다.**

| 값 | 누가 넣나 | 바꿀 때 주의 |
| --- | --- | --- |
| `GEMINI_API_KEY`, `DEEPSEEK_API_KEY`, `COOLSMS_API_KEY`, `COOLSMS_API_SECRET`, `COOLSMS_SENDER_NUMBER`, `FCM_CREDENTIALS_BASE64` | 사람(`put-app-secrets.ps1`) | 새 CoolSMS 키는 허용 IP 등록부터(8절) |
| `PAYMENT_SECRET_KEY` | 사람(`put-app-secrets.ps1`) | 결제 수신 서명을 확인하는 키다. 앱 담당과 시점을 맞춰서만 바꾼다 — 따로 바꾸면 결제 수신이 모두 서명 오류로 거절된다 |
| `JWT_SECRET` | Terraform(난수) | 바꾸면 모든 사용자가 로그아웃된다(다시 로그인하면 된다). 바꾸는 법: `ssm_app.tf`의 `jwt_secret_version`을 1 올려 `apply` → 아래 "같은 이미지로 다시 배포". 키가 새었을 때 쓴다 |
| `TIKKLE_ENCRYPT_SECRET_KEY` | Terraform(난수) | **바꾸지 않는다.** DB에 저장된 사용자 업비트 키를 이 키로 암호화했다 — 바꾸면 저장된 키를 모두 읽을 수 없다 |
| `DB_URL`, `DB_USERNAME` | Terraform(RDS에서) | RDS를 바꿀 때만 바뀐다 |
| `DB_PASSWORD` | Terraform(난수) | `database.tf`의 `db_password_version`을 올려 `apply` 하면 RDS와 SSM이 함께 바뀐다. 그 사이 앱은 옛 비밀번호로 새 연결을 못 맺으니 `apply` 바로 뒤에 다시 배포한다 |

사람이 넣는 값 바꾸기(`Tikkle-be` 폴더의 PowerShell). 값은 화면과 명령 이력에 남지 않는다.

```powershell
$env:AWS_PROFILE = "tikkle"; powershell -ExecutionPolicy Bypass -File .\infra\terraform\scripts\put-app-secrets.ps1 -Only <이름> -Overwrite
```

같은 이미지로 다시 배포:

1. 지금 돌고 있는 커밋 SHA를 찾는다 — 서버의 "돌고 있는 버전"(0절)이나, Actions에서 마지막으로 성공한 `Tikkle Backend CI/CD Pipeline` run의 커밋. **`main`의 마지막 커밋이 아닐 수 있다**(문서만 바뀐 머지는 배포하지 않는다).
2. Actions → `Tikkle Backend Rollback` → Run workflow(`main`) → `image_tag`에 그 SHA.
3. `.env`가 바뀌었으므로 앱 컨테이너가 새로 뜬다(그동안 502). 끝나면 0절 기본 확인.

## 4. nginx 설정을 바꿨을 때

`infra/nginx/tikkle.conf`를 고쳐 머지해도 운영 서버의 nginx는 바뀌지 않는다.

- 서버 파일(`/etc/nginx/conf.d/tikkle.conf`)은 서버의 첫 부팅 스크립트가 처음 한 번 복사했다.
- 그 뒤 certbot이 같은 파일에 443 블록·인증서 경로·HTTP 리다이렉트를 넣었다. 그래서 서버 파일은 레포 파일과 다르다.
- 배포는 nginx를 건드리지 않는다.

서버 파일을 레포 파일로 덮어쓰면 certbot이 넣은 줄이 사라진다. **바뀐 부분만 서버 파일에 넣는다.** (서버를 다시 만들면 그때의 레포 파일로 새로 시작하고 certbot이 다시 붙인다.)

Session Manager에서 한 줄씩:

```bash
# 1. 버전 확인과 백업 (백업은 conf.d 밖에 둔다. 안에 두면 함께 읽힌다)
nginx -v
sudo cp /etc/nginx/conf.d/tikkle.conf /home/ec2-user/tikkle.conf.bak-$(date +%Y%m%d%H%M)

# 2. 바뀐 부분을 서버 파일에 넣는다. certbot 이 넣은 listen 443 · ssl_* · 리다이렉트 줄은 그대로 둔다
sudo vi /etc/nginx/conf.d/tikkle.conf

# 3. 문법 확인 → 통과하면 다시 읽는다 (reload 는 열려 있는 연결을 끊지 않는다)
sudo nginx -t && sudo systemctl reload nginx

# 4. 문제가 있으면 백업으로 되돌린다
sudo cp /home/ec2-user/tikkle.conf.bak-<시각> /etc/nginx/conf.d/tikkle.conf
sudo nginx -t && sudo systemctl reload nginx
```

반영한 뒤 밖에서 확인한다.

- `https://api.tikkle.xyz/healthz` → 200
- 16KB를 넘는 `POST /api/payments` 본문 → 413
- 결제 진행 SSE(`GET /api/payments/{id}/stream`)가 버퍼링 없이 바로 이벤트를 흘린다

## 5. 서버 다시 만들기

AMI를 새로 바꿀 때, 첫 부팅 스크립트를 바꿨을 때, 서버가 고장 나 고칠 수 없을 때 한다. 새 서버가 뜨고 인증서를 받고 배포가 끝날 때까지 API가 멈추므로, 진행 중인 결제 건이 없을 때 팀에 알리고 한다.

서버에는 다시 만들 수 없는 상태가 없다(README 1절). Elastic IP는 지워지지 않고 새 서버로 옮겨 붙는다.

1. **알람 잠시 끄기** — 새 서버에 앱이 뜨기 전까지 폴러 하트비트·`/healthz` 알람이 계속 울린다. `infra/terraform/live/terraform.tfvars`에 `heartbeat_and_healthz_alarms_enabled = false`를 넣어 둔다(3번에서 함께 적용된다).
2. **종료 방지 끄기** — 종료 방지가 켜져 있으면 Terraform도 서버를 지우지 못한다.

   ```powershell
   aws ec2 modify-instance-attribute --instance-id <서버 ID> --no-disable-api-termination --profile tikkle --region ap-northeast-2
   ```

3. **교체** — `infra/terraform/live`에서. AMI를 바꾸는 경우 `server.tf`의 `api_ami_id`를 먼저 고친다.

   ```powershell
   terraform plan -replace="aws_instance.api"
   terraform apply -replace="aws_instance.api"
   ```

   `plan`에 서버와 Elastic IP 연결의 교체만 있는지(그리고 알람 설정 변경) 확인한다. **Elastic IP·RDS가 교체·삭제되면 멈춘다.** 새 서버는 코드 값대로 종료 방지가 켜진 채 만들어진다.
4. **첫 부팅 기다리기** — 새 서버에 Session Manager로 들어가 `sudo tail -f /var/log/cloud-init-output.log`. `[tikkle-bootstrap] … 끝`이 나오면 끝났다. `인증서 발급 완료`가 없으면 7절의 발급 명령을 직접 실행한다.
5. **앱 배포** — 3절 "같은 이미지로 다시 배포"와 같다(새 서버에는 앱이 없다).
6. **확인** — 0절 기본 확인 전부. 특히 나가는 IP가 Elastic IP인지(8절)와 밖에서 `/healthz` 200.
7. **알람 다시 켜기** — 1번에서 넣은 줄을 지우고 `terraform apply`.

Let's Encrypt는 같은 도메인의 인증서를 일주일에 5번까지만 새로 내준다. 서버를 짧은 시간에 여러 번 다시 만들지 않는다.

## 6. DB 시점 복원

RDS는 자동 백업을 7일 보관해서, 그 안의 아무 시각으로 복원할 수 있다. **복원은 기존 DB를 덮어쓰지 않고 새 DB 인스턴스를 만든다.** 기본은 복원본에서 필요한 데이터만 확인해 옮기고 복원본을 지우는 것이다.

1. RDS 콘솔 → `tikkle-db` → 작업 → 특정 시점으로 복원
   - 새 식별자: `tikkle-db-restore-<날짜>`
   - 인스턴스 클래스 `db.t4g.micro`, 서브넷 그룹 `tikkle-db`, 보안 그룹 `tikkle-db`, 파라미터 그룹 `tikkle-mysql84`, 퍼블릭 액세스 없음
2. 복원본의 마스터 비밀번호는 운영 DB와 같고 아무도 모른다(난수). 복원본만 콘솔에서 수정 → 마스터 암호를 임시 값으로 바꾼다. 운영 `tikkle-db`의 암호는 바꾸지 않는다.
3. 복원본은 인터넷에서 닿지 않는다. 운영 서버의 Session Manager에서 붙는다.

   ```bash
   sudo docker run --rm -it mysql:8.4 mysql -h <복원본 엔드포인트> -u <사용자 이름> -p --ssl-mode=REQUIRED tikkle_db
   ```

4. 필요한 데이터를 확인하고 옮긴 뒤 복원본을 지운다(최종 스냅샷 없이). 복원본은 Terraform이 관리하지 않는다.

운영 DB를 복원본으로 통째로 바꾸는 것은 Terraform 상태·SSM 접속 정보·배포를 함께 바꿔야 하는 큰 작업이다. 데이터만 옮겨서 안 될 때만, 따로 계획을 세워서 한다.

## 7. 인증서

`api.tikkle.xyz` 인증서는 Let's Encrypt다. 서버의 `certbot-renew.timer`가 하루 두 번 돌면서 만료 30일 전부터 갱신하고, 갱신되면 nginx를 다시 읽는다. `cert-check.yml`이 매일 09:00 KST에 남은 날수를 보고 20일 미만이면 실패한다.

서버에서 볼 것:

```bash
sudo certbot certificates
systemctl list-timers --all | grep certbot
sudo certbot renew --dry-run
```

갱신이 실패하면 `sudo certbot renew`의 오류를 본다. 흔한 원인은 80번 포트가 막힘(서버 보안 그룹), `api.tikkle.xyz`가 Elastic IP를 가리키지 않음, nginx 설정 문법 오류다.

인증서가 아예 없을 때(새 서버에서 발급 실패):

```bash
sudo certbot --nginx -d api.tikkle.xyz --non-interactive --agree-tos -m support@tikkle.xyz --redirect
```

## 8. 허용 IP

서버의 Elastic IP는 밖의 두 곳에 허용 IP로 등록돼 있다.

| 어디 | 바뀌면 |
| --- | --- |
| 사용자들의 업비트 Open API 키(앱의 키 발급 안내가 이 IP를 넣게 한다) | 모든 사용자의 업비트 입금·주문·조회가 실패한다 |
| CoolSMS API 키 | 인증문자가 나가지 않는다(`tikkle-sms-send-failed`) |

- Elastic IP는 해제하지 않는다. 코드에서도 지우지 못하게 막아 두었다(`eip.tf`).
- 서버를 바꾼 뒤에는 서버에서 `curl -s https://checkip.amazonaws.com`이 Elastic IP와 같은지 본다. Elastic IP는 `Resolve-DnsName api.tikkle.xyz`(PowerShell)나 EC2 콘솔의 탄력적 IP에서 보인다.
- CoolSMS 키를 새로 만들면 허용 IP부터 등록한다.

## 9. 알람별 할 일

| 알람 | 먼저 볼 것 | 할 일 |
| --- | --- | --- |
| `tikkle-api-healthz` | 밖에서 `/healthz` | 1절 |
| `tikkle-deposit-poller-heartbeat` · `tikkle-trade-poller-heartbeat` | 앱이 살아 있는지(1절) | 앱이 죽었으면 1절. 앱은 살았는데 폴러만 멈췄으면 로그에서 `[PollerHeartbeat]`와 스케줄러 오류를 보고 앱을 다시 띄운다. 다시 뜬 뒤 입금·체결 대기 건이 이어서 처리되는지 본다 |
| `tikkle-app-errors` | `/tikkle/app` 로그의 ERROR 줄 | 직전 배포 뒤 시작됐으면 되돌리기(2절). 업비트·AI·외부 API 오류가 몰렸으면 그쪽 상태를 본다. `인증번호 시간당 전체 발송 상한 초과`이면 그 시간의 인증번호 요청이 상한(기본 100회)을 넘은 것이다 — 그 시간이 끝날 때까지 새 인증번호 요청은 429로 거절된다. 로그의 `[SmsService]`·nginx 접근 로그로 요청이 어디서 몰렸는지 본다. 정상 사용이 늘어서라면 `application-prod.yml`에 `tikkle.sms.global-hourly-limit`을 더 크게 두고 배포한다 |
| `tikkle-sms-send-failed` | 로그의 `[SmsService]` 오류 | CoolSMS 콘솔에서 잔액·발신번호·허용 IP(8절) |
| `tikkle-ec2-status-check` | EC2 콘솔의 상태 검사 | 시스템 검사 실패는 AWS가 같은 IP로 자동 복구한다 — 끝나면 0절 확인. 인스턴스 검사 실패는 콘솔에서 재부팅, 계속되면 5절 |
| `tikkle-ec2-cpu-high` | `sudo docker stats`, 앱 로그 | 정해진 작업 시각(AI 후보 생성 02:00·14:00, 코인 동기화 04:00, 마켓 토픽 07:00·18:00 KST) 근처인지 본다. 계속 높으면 원인 요청을 찾고, 부하 때문이면 인스턴스 크기를 올린다(README 5절) |
| `tikkle-rds-cpu-high` | RDS 콘솔 모니터링 | 느린 쿼리와 그때의 앱 요청을 본다 |
| `tikkle-rds-freeable-memory-low` | RDS 콘솔 모니터링 | 잠깐이면 둔다. 계속되면 인스턴스 클래스를 올린다(`database.tf`, 짧은 중단이 따른다) |
| `tikkle-rds-free-storage-low` | RDS 저장 공간 | 저장 공간은 50GB까지 자동으로 는다. 50GB에 가까우면 `database.tf`의 `max_allocated_storage`를 올린다 |
| 루트 계정 로그인 | 내가 한 로그인인지 | 아니면 바로 루트 비밀번호를 바꾸고 MFA를 확인하고, CloudTrail에서 그 세션이 한 일을 본다 |
| 인증서 만료(GitHub 메일) | `cert-check.yml` 결과 | 7절 |
| 예산 알림 | Billing → Cost Explorer | 어느 서비스가 늘었는지 본다 |
