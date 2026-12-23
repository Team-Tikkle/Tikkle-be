# Tikkle 결제 → 투자 파이프라인 명세서

카드 결제 발생부터 업비트 매수 체결까지, 티끌의 핵심 파이프라인 전체를 다루는 단일 문서입니다.

| 항목 | 내용 |
| --- | --- |
| 문서 버전 | 2.4 |
| 최종 수정일 | 2026-11-18 |
| 작성 기준 | 백엔드 코드(`com.tikkle.payment` / `upbit` / `investment`) 및 `Tikkle_requirements.md`(FEAT-SYS-001~006) 대조 |
| 대체 문서 | 구 `payment_flow.md`(초기 설계서), 구 `auto_trade_flow_final.md`(FE 연동 가이드) — 본 문서로 통합 |

> **독자**: 백엔드 개발자(파이프라인·스케줄러·상태 모델), 프론트엔드/안드로이드 개발자(§3 수집 API, §8 승인 API, §9 SSE 계약).

---

## 1. 설계 원칙

1. **모든 매수는 사용자 승인을 거친다.** 자동/수동 모드 개념은 없다. 결제가 발생하면 서버는 추천 코인을 확정해 `PENDING_PURCHASE`로 적재할 뿐, 실제 돈이 움직이는 것은 사용자가 앱에서 [투자하기]를 누른 이후다.
2. **승인 전에는 업비트를 호출하지 않는다.** 결제 1건의 최초 업비트 API 호출 시점은 `POST /approve`(원화 입금 요청)다.
3. **결제 인입은 3초 예산.** 결제 건마다 무거운 AI를 호출하지 않도록, 코인 추천은 "12시간 주기 AI 유니버스(Stage 1) + 결제 시점 실시간 퀀트 스코어링(Stage 2)"의 2-Stage 구조로 처리한다.
4. **긴 대기는 SSE + 백그라운드 폴링.** 업비트 2차 인증(최대 3분대)을 HTTP 응답으로 기다리면 모바일 타임아웃이 나므로, 승인 API는 즉시 응답하고 결과는 SSE로 푸시한다. 입금/체결 상태는 서버 스케줄러가 폴링한다.
5. **가치 없는 트래픽은 원장 적재 전에 차단한다(Fail-Fast).** 중복·투자 비활성·타 카드 결제는 DB에 남지 않는다.
6. **주문 유실 방지 최우선.** 업비트에 주문이 접수된 뒤에는 어떤 실패가 나도 주문 uuid를 잃지 않도록 예외를 삼키고 비동기 추적으로 전환한다.

---

## 2. 전체 흐름도

```mermaid
sequenceDiagram
    autonumber
    participant K as 케이뱅크 앱 (푸시)
    participant A as 안드로이드 앱
    participant B as 백엔드 (Spring Boot)
    participant R as Redis
    participant AI as Gemini / DeepSeek
    participant UP as 업비트 API

    Note over K,B: ── 결제 수집 · 추천 (§3~§6) ──
    K->>A: 결제 푸시 알림 발생
    A->>B: POST /api/payments (HMAC 서명)
    B->>B: 서명·타임스탬프 검증
    B->>R: SETNX payment:tx:{id} (중복 차단)
    B->>R: 유저 설정 조회 (투자 on/off, 타겟 카드)
    B->>B: 카테고리 분류 (사전 HIT → 미스 시 Gemini 동기 호출)
    B->>B: 잔돈 계산 (0원/5,100원 미만 → NOT_INVESTED 종료)
    B->>R: AI 유니버스 캐시 조회 (ai:candidates:{성향해시})
    B->>UP: 실시간 시세 조회 → 퀀트 스코어링 → 타겟 코인 1개 확정
    B->>B: 원장 저장 (PENDING_PURCHASE)
    B-->>A: 응답 {eventId, 추천 코인, 잔돈}
    A->>A: 로컬 알림 발생 (서버 푸시 인프라 없음)

    Note over A,UP: ── 승인 · 입금 · 체결 (§7~§10) ──
    A->>B: POST /api/payments/{eventId}/approve
    B->>UP: 원화 입금 요청 (2차 인증 발송)
    UP->>A: 카카오톡/네이버/하나원큐 2차 인증 알림
    B-->>A: 200 OK → 상태 PENDING_DEPOSIT
    A->>B: GET /api/payments/{eventId}/stream (SSE 구독)
    B-->>A: event: CONNECTED

    loop 입금 폴링 (3초 주기, 최대 210초)
        B->>UP: 입금 상태 조회
        B-->>A: event: PROCESSING
    end

    B->>UP: 입금 ACCEPTED 확인 → 시장가 매수 주문
    B->>UP: 체결 퀵 체크 (0.5초 × 10회 = 최대 5초)
    B->>B: 상태 INVESTED + 포트폴리오 갱신
    B-->>A: event: SUCCESS {코인, 수량, 체결단가}
    B->>B: SSE 연결 종료 (complete)
```

---

## 3. 결제 수집 API (안드로이드 → 서버)

- **엔드포인트**: `POST /api/payments` — JWT가 아닌 **HMAC 서명 인증** (Security에서는 permitAll, 인터셉터가 검증)
- **동작 방식**: 안드로이드 앱이 케이뱅크 앱의 결제 푸시 알림을 스크래핑하여 서버로 전송한다. 매수 **제안** 알림("잔돈 N원으로 ○○ 코인에 투자할까요?")은 이 API의 **응답을 받은 앱이 직접 로컬 알림**으로 띄운다. (승인 이후의 **결과** 알림은 서버가 FCM으로 단독 발송한다 — §9.1.)

**요청 본문** (`PaymentScrapingRequest`)

| 필드 | 타입 | 설명 | 제한 |
| --- | --- | --- | --- |
| `userId` | Long | 사용자 ID | 양수 |
| `cardCompany` | String | 카드사명 (예: `KBANK`) | 50자 이하 |
| `cardNumberLast4` | String | 카드 번호 끝 4자리 | 숫자 4자리 |
| `merchant` | String | 가맹점명 원문 (예: "스타벅스 강남점") | 100자 이하 |
| `amount` | Integer | 결제 금액 | 양수 |
| `transactionId` | String | 앱이 생성한 고유 트랜잭션 ID (멱등성 키) | 255자 이하 |

- 길이 제한은 원장(`PAYMENT_EVENTS`) 컬럼 길이와 같다. 넘는 값은 잘라서 받지 않고 **400 `COMMON-002`** 로 거절한다. 필수 값이 빠졌을 때와 같은 응답이다.
- 검증은 서명 검사(§4)를 통과한 뒤, 중복 판정(§5)보다 먼저 한다. 검증에서 걸린 요청은 멱등 키와 원장을 남기지 않고 분류·추천도 하지 않는다.
- 본문은 **8KB 이하**여야 한다. 넘으면 서명 검사보다 먼저 **413 `COMMON-005`** 로 거절한다(§4). 정상 요청의 본문은 1KB에 못 미친다.

**응답 본문** (`PaymentScrapingResponse`)

| 필드 | 설명 |
| --- | --- |
| `paymentEventId` | 생성된 결제 이벤트 ID (차단 건은 `null`) |
| `actionType` | `PENDING_PURCHASE` / `IGNORE_NO_SPARE_CHANGE` / `IGNORE_MINIMUM_AMOUNT_UNMET` |
| `merchant` | 정제된 가맹점 키워드 |
| `amount` / `spareChange` | 결제 금액 / 계산된 잔돈 |
| `market` / `coinName` | 추천 코인 마켓·이름 (투자 대상 건만) |

---

## 4. 1단계 — 보안 검증 (FEAT-SYS-001)

`RequestBodyCachingFilter`(본문 크기 확인 + 캐싱) → `PaymentSecurityInterceptor` 순으로 동작한다.

| 검증 | 규칙 | 실패 시 |
| --- | --- | --- |
| 본문 크기 | 8KB 이하. `Content-Length`가 상한을 넘으면 본문을 읽지 않고 거절하고, 길이를 알리지 않은 요청은 상한까지만 읽어 넘는지 확인한다. 서명을 확인하기 전에 본문을 메모리에 올리기 때문에 가장 먼저 본다 | `COMMON-005` (413) |
| 헤더 존재 | `X-Tikkle-Signature`, `X-Tikkle-Timestamp`(epoch 초) 필수 | `PAYMENT-001` (401) |
| 전송 지연 | 서버 시각과 타임스탬프 차이가 **±5분(300초) 이내** | `PAYMENT-002` (401) |
| 서명 무결성 | `HMAC-SHA256(rawBody + timestamp, secretKey)`를 Base64로 비교. 시크릿은 앱(`VITE_PAYMENT_SECRET_KEY`)과 서버(`tikkle.payment.secret-key`)가 공유 | `PAYMENT-001` (401) |
| 필터 구성 | 본문 캐싱 필터 미적용 시 (설정 오류) | `PAYMENT-010` (500) |

---

## 5. 2단계 — Fail-Fast 필터링 (FEAT-SYS-002)

세 검사 모두 **원장(ledger) 적재 이전에** 예외를 던진다. 차단된 트래픽은 DB에 남지 않는다.

| 순서 | 검사 | 방법 | 실패 시 |
| --- | --- | --- | --- |
| 1 | **중복 결제 차단** | Redis `SETNX payment:tx:{transactionId}` (TTL 24h). 선점 실패 = 중복 (Redis 장애 시 건너뜀) | `PAYMENT-009` (409) |
| 2 | **투자 비활성** | Redis 유저 설정 캐시(`user:settings:v2:{userId}`)의 `isInvestmentEnabled` 확인 (미스 시 DB 폴백 후 re-warming, Redis 장애 시 DB 값만 사용) | `PAYMENT-011` (409) |
| 3 | **타겟 카드 매칭** | 요청의 카드사+끝4자리가 등록된 타겟 카드와 일치해야 함 | `PAYMENT-008` (409) |

**멱등 키(`payment:tx:{transactionId}`)를 남기는 경우와 지우는 경우**

| 요청의 결과 | 멱등 키 | 같은 요청이 다시 오면 |
| --- | --- | --- |
| 처리 완료 (승인 대기 또는 미투자로 원장 저장) | 유지 (TTL 24h) | 1번에서 `PAYMENT-009` |
| 중복으로 거절 (`PAYMENT-009`) | 유지 — 중복 요청은 먼저 온 요청이 남긴 키를 지우지 않는다 | 1번에서 `PAYMENT-009` |
| 2·3번에서 차단 (투자 비활성, 타겟 카드 불일치) | 삭제 | 다시 판정해 같은 응답 |
| 이후 단계에서 예외 (처리 실패) | 삭제 | 처음부터 다시 처리 — 일시 오류로 정상 결제가 영구 차단되지 않게 한다 |
| Redis 장애로 1번을 확인하지 못함 | 선점하지 않음 — 키 없이 2번부터 처리한다 | 이미 원장에 저장된 건이면 저장 단계에서 `PAYMENT-009` |

> 멱등 키가 없는 상태(TTL 만료, Redis 초기화 등)에서 이미 처리한 요청이 다시 오면 Redis 단계를 지나 분류·추천까지 실행되지만, 원장 저장이 DB 유니크 제약(`transaction_id`)에 걸려 `PAYMENT-009`(409)로 끝난다. 미투자로 끝나는 경로도 같다. 이때 그 요청이 새로 선점한 키는 지우지 않으므로 다음 요청부터는 다시 1번에서 끝난다.

**Redis 장애 시**

앱은 전송에 실패한 결제를 다시 보내지 않으므로, Redis가 응답하지 않아도 결제를 거절하지 않고 DB로 처리한다.

- Redis 명령은 최대 1초만 기다린다(`spring.data.redis.timeout`). 결제 한 건이 Redis를 부르는 곳은 멱등 키·유저 설정·추천 후보군 세 곳이라, 장애 중에는 응답이 최대 약 3초 늦어진다.
- 유저 설정과 추천 후보군은 DB에서 읽고, 응답하지 않는 Redis에 다시 적재하지 않는다.
- 멱등 키를 확인하지 못한 결제마다 ERROR 로그가 한 줄 남는다(운영 알람 대상).
- 처리에 실패한 뒤 멱등 키를 지우지 못하면 로그만 남기고 원래 오류를 응답한다.

---

## 6. 3단계 — 분류 · 잔돈 계산 · 코인 추천

### 6.1 2-Tier 카테고리 분류 (FEAT-SYS-003)

1. **1차 (사전 HIT)**: `PAYMENT_CATEGORY_MAPPING` 테이블에서 가맹점명 부분 일치 검색 → 히트 시 즉시 확정
2. **2차 (AI 폴백)**: 미스 시 **동기 Gemini 호출**(gemini-2.5-flash)로 핵심 키워드 추출 + 7개 카테고리(CAFE/MART/FOOD/SHOPPING/TRAFFIC/CULTURE/ETC) 중 분류. 결과는 사전에 저장되어 **전역적으로 학습 누적**된다(다음부터는 1차에서 히트). AI가 돌려준 키워드가 100자(원장 `merchant` 컬럼 길이)를 넘으면 100자로 잘라 사전과 원장에 쓴다.
3. **AI 장애 폴백**: 응답 5초 초과·오류·데이터 누락 시 `ETC` 카테고리로 폴백하고 파이프라인은 중단 없이 진행한다.

### 6.2 잔돈 계산 (`SpareChangeCalculator`)

해당 카테고리에 설정된 유저의 잔돈 규칙(`RuleType`)을 적용한다. (규칙 미설정 시 `USER-005`)

| 규칙 | 계산식 | 예 (결제 13,500원) |
| --- | --- | --- |
| `ROUND_UP_10000` ~ `ROUND_UP_50000` | `(N - amount % N) % N` — N원 단위 올림 차액 | 1만 올림 → 6,500원 |
| `PERCENT_10` ~ `PERCENT_30` | `amount × N%` (내림) | 20% → 2,700원 |

**조기 차단 (원장에는 `NOT_INVESTED`로 기록됨)**

| 조건 | actionType | 비고 |
| --- | --- | --- |
| 잔돈 = 0원 | `IGNORE_NO_SPARE_CHANGE` | 올림 규칙에서 정확히 단위 배수 결제 시 발생 |
| 잔돈 < **5,100원** | `IGNORE_MINIMUM_AMOUNT_UNMET` | 업비트 최소 주문 금액(5,000원) + 수수료 여유분 |

### 6.3 타겟 코인 추천 — 2-Stage 퀀트 엔진 (FEAT-SYS-006)

**Stage 1 — AI 유니버스 (12시간 주기, 사전 생성)**

- `AiPortfolioScheduler`가 매일 **02:00 / 14:00 KST**에 실행된다.
- 시황 데이터(거래소 API, CoinGecko, Fear & Greed 등)를 수집한 뒤 LLM(**DeepSeek**, OpenAI 호환 API)을 호출해, **9가지 성향 조합(RiskTolerance × TrendSensitivity)별 추천 코인 15개** 유니버스를 생성한다.
- 결과는 Redis `ai:candidates:{RISK:TREND}` (TTL 12h)와 DB `AI_RECOMMENDATION_HISTORY`에 저장된다.

**Stage 2 — 실시간 스코어링 (결제 시점, `PortfolioScoringEngine`)**

1. 유저 성향 해시로 Redis에서 후보군 조회 (미스 시 DB 최신 이력 폴백 + Redis 재적재, Redis 장애 시 DB 최신 이력만 사용)
2. `COIN_METADATA`에 존재하는 유효 마켓만 필터링 (메타데이터는 `CoinSyncScheduler`가 매일 04:00 KST와 서버 기동 시 동기화하며, 원화(`KRW-`) 마켓만 활성으로 둔다)
3. 업비트 실시간 시세 일괄 조회 + 유저의 **최근 매수 이력 10건** 조회
4. AHP 가중치(합계 1.0, 성향에 따라 동적 배분) 기반 점수 산출:
   - **AI 순위 점수** (Stage 1 순서), **테마 적합도** (관심 테마 일치 여부 0/100), **트렌드 점수** (등락률 시그모이드), **리스크 점수** (위험 감수 성향별 등락률 해석), **분산 성향** (최근 매수 이력과의 중복 회피)
   - **밈 코인**: `MemeAcceptance = NONE`이면 밈 코인은 **영구 탈락**, 수용도가 높으면 소폭 가점(최대 3점)
5. 최고 점수 코인 1개를 최종 확정

**폴백**: 프로필 없음 · 캐시/파싱 실패 · 유효 후보 없음 등 어떤 단계에서 실패하든 **`KRW-BTC`(비트코인)로 폴백**하여 파이프라인은 항상 결과를 낸다.

### 6.4 승인 대기 적재 (FEAT-SYS-004)

- 추천 코인과 함께 원장을 **`PENDING_PURCHASE`** 상태로 저장하고, 앱에 `paymentEventId` + 추천 정보를 응답한다.
- 앱은 이 응답으로 로컬 알림을 띄운다. 사용자가 알림(또는 결제 내역의 '대기 중' 건)을 탭하면 **잔돈 투자 확인 화면**(화면설명서 PAY-04)으로 진입한다.
- **24시간 내 미승인** 시 `PendingOrderExpirationScheduler`(매시 정각)가 `NOT_INVESTED`로 만료 처리한다.

---

## 7. 상태 모델 (PaymentStatus)

```mermaid
stateDiagram-v2
    [*] --> NOT_INVESTED : 잔돈 0원 / 5,100원 미만<br>사용자 거절 / 24h 만료
    [*] --> PENDING_PURCHASE : 추천 완료, 승인 대기

    PENDING_PURCHASE --> PENDING_DEPOSIT : 승인 → 입금 요청 성공
    PENDING_PURCHASE --> NOT_INVESTED : 거절(reject) / 24h 만료

    PENDING_DEPOSIT --> PENDING_TRADE : 입금 확인 → 매수 주문 접수<br>(5초 내 체결 미확인)
    PENDING_DEPOSIT --> INVESTED : 입금 확인 → 매수 주문 → 5초 내 체결
    PENDING_DEPOSIT --> PENDING_PURCHASE : 2차 인증 타임아웃(210초) / 입금 취소<br>→ 재승인 가능 상태로 복구
    PENDING_DEPOSIT --> FAILED : 입금 거절, 키 만료, 주문 거절<br>/ 810초간 입금 상태나 매수 주문 결과 확인 불가

    PENDING_TRADE --> INVESTED : 체결 확인 (10초 폴링)<br>10분 뒤 취소한 주문의 부분 체결분 포함
    PENDING_TRADE --> FAILED : 10분 미체결 → 주문 취소<br>/ 체결 수량 0 / 키 만료<br>/ 20분간 주문 상태 확인 불가

    INVESTED --> [*]
    FAILED --> [*]
    NOT_INVESTED --> [*]
```

### 7.1 상태 정의

| 상태 | 의미 |
| --- | --- |
| `NOT_INVESTED` | 투자 대상 제외 (잔돈 미달, 사용자 거절, 24시간 만료) |
| `PENDING_PURCHASE` | 코인 추천 완료, 사용자 매수 승인 대기 중 |
| `PENDING_DEPOSIT` | 승인 완료, 업비트 원화 입금(2차 인증) 대기 중. 입금은 확인됐지만 매수 주문이 접수됐는지 아직 확인하지 못한 건도 여기에 머문다 (§10.2) |
| `PENDING_TRADE` | 매수 주문 접수 완료, 체결 대기 중 (백그라운드 추적) |
| `INVESTED` | 매수 체결 완료 — 최종 성공 |
| `FAILED` | 입금/매수 실패 (사유는 `reason` 컬럼에 기록. 255자를 넘는 사유는 앞 255자만 저장한다) |

### 7.2 프론트엔드 노출 상태 매핑 (`PaymentViewStatus`)

결제 내역 API는 내부 6개 상태를 4개로 축약해 내려준다.

| 내부 상태 | FE 노출 | `expiredAt` (해당 단계 마감) | 추가 필드 |
| --- | --- | --- | --- |
| `PENDING_PURCHASE` | `PENDING` | 생성 시각 + **24시간** | 추천 코인 정보 |
| `PENDING_DEPOSIT` | `IN_PROGRESS` | 입금 요청 시각 + **210초** | — |
| `PENDING_TRADE` | `IN_PROGRESS` | 주문 접수 시각 + **10분** | — |
| `INVESTED` | `INVESTED` | — | 체결 수량·단가 |
| `NOT_INVESTED` / `FAILED` | `CANCELED` | — | — |

> **`PENDING`과 `IN_PROGRESS`를 반드시 구분할 것.** `PENDING`만이 승인/거절 가능한 상태다.
> 이전에는 승인 이후 단계(`PENDING_DEPOSIT`/`PENDING_TRADE`)도 `PENDING`으로 내려가, 앱이 이미 승인된 건에
> 승인 버튼을 계속 노출했고 사용자가 누르면 `PAYMENT-006`이 발생했다. `IN_PROGRESS`에서는 승인/거절 버튼을
> 숨기고 진행 상태만 표시한다.

---

## 8. 승인 / 거절 API (FEAT-SYS-005)

### 8.1 `POST /api/payments/{eventId}/approve` — 매수 승인

- 본인 소유 + `PENDING_PURCHASE` 상태의 건만 승인 가능
- 연동 계좌와 2차 인증 수단이 등록되어 있어야 한다
- 성공 시: 업비트에 **원화 입금 요청**(잔돈 금액, 등록된 2차 인증 수단으로 인증 발송) → `PENDING_DEPOSIT` 전이 + `deposit_uuid` 저장 → `200 OK` 즉시 응답
- **업비트 응답을 기다리는 동안 결제 건을 잠그지 않고 DB 연결도 쥐지 않는다.** 입금 요청 전에 `deposit_requested_at`에 요청 시작 시각을 "승인 진행 중" 표시로 먼저 기록하고(상태는 `PENDING_PURCHASE` 그대로), 응답을 받으면 표시가 그대로인지 확인한 뒤 `PENDING_DEPOSIT`으로 바꾼다. 표시가 걸린 지 30초가 안 된 건은 같은 건의 두 번째 승인·거절이 `PAYMENT-006`으로 바로 거절되고 24시간 만료도 건너뛴다. 30초가 지난 표시는 효력이 없다(서버가 업비트 호출 도중 멈춘 경우 다시 승인 가능). 입금 대기 210초 타임아웃은 이 요청 시작 시각부터 잰다
- 상태 전이(승인 진행 중 표시, 입금 대기 전환, 거절·만료)는 모두 "지금 상태가 조건에 맞을 때만 바꾸는" UPDATE 한 문장이라, 먼저 바꾼 쪽만 성공하고 늦은 쪽이 앞선 결과를 덮어쓰지 않는다
- **입금 요청 실패 시 `FAILED`로 마킹하지 않고 `PENDING_PURCHASE`를 유지한다.** 실제 출금은 2차 인증 완료 후에 일어나므로 요청 실패 시점에 되돌릴 것이 없고, 실패 확정 시 일시 오류만으로 투자 기회가 사라지기 때문이다(재시도 가능).

| 에러 | 코드 | 상황 |
| --- | --- | --- |
| 결제 건 없음/타인 소유 | `PAYMENT-004` (404) | 존재하지 않거나 남의 건 (소유 여부 노출 방지를 위해 동일 처리) |
| 상태 부적합 | `PAYMENT-006` (400) | `PENDING_PURCHASE`가 아닌 건 승인/거절 시도, 승인이 진행 중인(30초 안) 건의 승인/거절 시도 |
| 연동 계좌 없음 | `USER-003` (404) | 업비트 키 미등록 |
| 2차 인증 수단 없음 | `USER-004` (400) | twoFactorProvider 미설정 |
| 업비트 키 만료 | `UPBIT-010` (401) | 응답 code `UPBIT_INVALID_KEY` → **FE는 업비트 재연동 화면으로 유도** |
| 입금 요청 실패 | `PAYMENT-007` (500) | 기타 업비트 통신 오류 (상태는 PENDING_PURCHASE 유지) |

### 8.2 `POST /api/payments/{eventId}/reject` — 매수 거절

- 본인 소유 + `PENDING_PURCHASE` 건만 가능 → `NOT_INVESTED` 전이 (사유: "사용자에 의한 매수 거절")
- 승인이 진행 중인 건(8.1의 진행 중 표시가 30초 안)과 그 사이 승인된 건은 거절하지 않는다(`PAYMENT-006`)

### 8.3 `GET /api/payments/{eventId}/stream` — SSE 구독

- 헤더: `Accept: text/event-stream`, `Authorization: Bearer {JWT}`
- 구독 전 소유권 검증(타인 건은 `PAYMENT-004`) 후 emitter 등록. **연결 유지 시간 210초**(업비트 2차 인증 3분 + 여유)
- approve가 `200 OK`로 떨어지는 **즉시** 구독할 것 (2차 인증 완료가 매우 빠를 수 있음)
- **재구독 가능하며, 재구독이 정상 경로다.** 2차 인증은 카카오·네이버 등 외부 앱에서 완료하므로 이 구간에서 앱 이탈은 필연이고, 그때 SSE는 반드시 끊긴다. 앱 복귀 시 `GET /api/payments/in-progress`로 진행 중인 `eventId`를 얻어 다시 구독하면 된다.
- 서버는 구독 직후 `CONNECTED`에 이어 **현재 상태 스냅샷을 1회 발송**한다(§9). 끊겨 있던 동안 확정된 결과가 그대로 전달되며, 이미 종료된 건이면 최종 이벤트를 보내고 연결을 즉시 닫으므로 210초를 헛되이 기다리지 않는다.
- **구독이 열려 있는 동안 서버는 DB 연결을 쥐지 않는다.** 연결은 구독 순간 소유권과 현재 상태를 읽을 때만 쓰고 바로 돌려준다. OSIV(`spring.jpa.open-in-view`)를 다시 켜면 구독 하나가 연결 풀(기본 10개)의 연결 하나를 최대 210초 차지해, 구독 10개에 다른 API까지 멈춘다.
- 같은 `eventId`로 다시 구독하면 서버가 이전 커넥션을 `complete()` 하고 교체한다(좀비 커넥션 누적 방지).
- 210초가 지나면 서버가 스트림을 직접 닫는다(`complete()`). 앱 이탈로 끊긴 연결·서버가 닫은 연결·시간 초과는 모두 정상 경로라 서버 로그는 WARN·INFO만 남기고 오류 알람에 잡히지 않는다. 스트림이 끝난 뒤 서블릿 컨테이너가 같은 요청을 다시 디스패치(ASYNC·ERROR)해도, 원 요청이 이미 인가를 통과했으므로 다시 인가하지 않는다.

### 8.4 `GET /api/payments/in-progress` — 진행 중인 건 조회

- 승인 이후 아직 끝나지 않은 건(`PENDING_DEPOSIT`, `PENDING_TRADE`)을 최신순 배열로 반환. 없으면 빈 배열
- 앱 재진입(onResume) 시 호출해 화면을 복구하고, 반환된 `eventId`로 §8.3을 재구독하는 것이 표준 복구 절차다
- 응답 필드: `eventId`, `status`(내부 상태 그대로), `merchant`, `amount`, `spareChange`, `targetCoinMarket`, `targetCoinName`, `expiresAt`, `createdAt`
- `expiresAt`은 **현재 단계**의 마감 시각이다 (`PENDING_DEPOSIT` → 입금 요청 + 210초, `PENDING_TRADE` → 주문 접수 + 10분). 남은 시간 표시에 그대로 쓸 수 있다
- 업비트 조회(입금 상태, 주문 상태)나 매수 주문·주문 취소가 계속 실패하면 `expiresAt`이 지난 뒤에도 최대 10분간 진행 중으로 남을 수 있다 (§10.1, §10.2, §10.3). 이 경우 `expiresAt`은 과거 시각이다
- `PENDING_PURCHASE`(승인 대기)는 포함하지 않는다. 그건 진행 중인 건이 아니라 대기 목록이며 결제 피드가 담당한다

---

## 9. SSE 이벤트 계약 (FE 연동 가이드)

서버가 `event:` 이름과 `data:`(JSON 또는 문자열)를 내려보낸다. **최종 이벤트 수신 시 서버가 연결을 스스로 종료(complete)** 하므로, FE는 최종 이벤트를 받은 직후 반드시 `close()`(또는 abort)를 호출해 브라우저의 자동 재연결을 차단해야 한다.

| 이벤트 | 구분 | 상황 | FE 처리 (화면설명서 연계) |
| --- | --- | --- | --- |
| `CONNECTED` | 진행 | 연결 성공 직후 1회 (타임아웃 방지 더미) | 로딩 유지 |
| `PROCESSING` | 진행 | 3초마다 — 2차 인증 대기 폴링 중 (업비트 입금 조회가 실패했거나 매수 주문 결과를 확인하지 못한 주기에는 보내지 않는다) | "2차 인증을 완료해 주세요" 화면 유지 (PAY-05) |
| `SUCCESS` | **최종** | 체결 완료 (즉시 체결 또는 지연 체결) | 매수 완료 화면 (PAY-06) |
| `PENDING_TRADE` | **최종** | 주문 접수됐으나 5초 내 미체결 → 백그라운드 추적 전환 | "주문 접수 완료" 화면. 사용자를 붙잡지 말 것 — 체결 시 결제 내역에 반영됨 |
| `DEPOSIT_FAILED` | **최종** | 입금 거절 (케이뱅크 잔액 부족 등). **출금된 원화 없음** | 입금 실패 화면 |
| `TRADE_FAILED` | **최종** | 업비트가 매수 주문을 거절(잔액 부족 등). **원화는 업비트 계좌에 잔류** — 반드시 고지 | 매수 실패 화면 + 원화 보관 안내 |
| `TIMEOUT` | **최종** | 210초 내 2차 인증 미완료, 또는 업비트에서 입금이 취소됨. **결제 건은 `PENDING_PURCHASE`로 복구되어 재승인 가능** | 시간 초과 안내 (§11.1 참고) |
| `UPBIT_INVALID_KEY` | **최종** | 진행 중 키 만료/권한 박탈 감지 → `FAILED` | 재연동 유도 → 업비트 계정 관리 화면 |
| `FAILED` | **최종** | 입금 상태(§10.1)나 매수 주문의 결과(§10.2, §10.3)를 끝내 확인하지 못한 경우 → `FAILED`. 서버 오류가 이어진 경우도 여기에 든다. 원화 위치를 단정하지 않는다 | 일반 실패 안내 |
| `CLOSED` | **최종** | 재구독했으나 이미 `NOT_INVESTED`로 종료된 건 (거절·24시간 만료) | 진행 화면을 닫고 결제 내역으로 이동 |

**구독 직후 상태 스냅샷**

재구독이 정상 경로이므로(§8.3), 서버는 `CONNECTED` 직후 결제 건의 현재 상태를 아래 규칙으로 **1회 더** 발송한다. 이벤트 이름과 data 형태는 위 표와 완전히 동일하므로 FE는 별도 분기 없이 기존 핸들러로 처리하면 된다.

| 구독 시점의 내부 상태 | 발송 이벤트 | 연결 |
| --- | --- | --- |
| `PENDING_DEPOSIT` | `PROCESSING` | 유지 (이후 폴링이 계속 발송) |
| `PENDING_PURCHASE` | `TIMEOUT` | 즉시 종료 — 승인 건이 없거나 210초 타임아웃·입금 취소로 복구된 상태이므로 재승인 안내 |
| `PENDING_TRADE` | `PENDING_TRADE` | 즉시 종료 |
| `INVESTED` | `SUCCESS` | 즉시 종료 |
| `FAILED` | `FAILED` | 즉시 종료 |
| `NOT_INVESTED` | `CLOSED` | 즉시 종료 |

**데이터 예시**

```json
// SUCCESS
{ "status": "SUCCESS", "message": "시장가 매수 체결 완료",
  "targetCoinName": "이더리움", "investedVolume": 0.00190715, "investedPrice": 2725000.0 }

// PENDING_TRADE
{ "status": "PENDING_TRADE",
  "message": "주문 접수됨. 5초 내 체결이 확인되지 않아 비동기 추적으로 전환. 스트림 종료되며 최종 결과는 결제 내역 재조회로 확인 필요" }

// TRADE_FAILED
{ "status": "TRADE_FAILED", "message": "업비트 매수 주문 접수 실패. 입금된 원화는 업비트 계좌에 잔류" }
```

> `CONNECTED` / `PROCESSING` / `TIMEOUT`의 data는 JSON이 아닌 **평문 문자열**이므로 무조건 `JSON.parse` 하지 말 것. 나머지 이벤트는 위 예시와 같은 JSON 객체다. (현재 FE는 `CONNECTED`/`PROCESSING`을 파싱 없이 무시하도록 구현되어 있다.)

### 9.1 FCM 결과 알림 (SSE 보완)

SSE는 사용자가 승인 화면에서 대기하는 **최대 3분 구간**만 커버한다. 지연 체결·10분 타임아웃·24시간 만료처럼 **SSE가 이미 끊긴 뒤 확정되는 결과**, 그리고 앱을 떠난 상태에서 도착하는 실패는 서버가 **FCM**으로 단독 발송한다. SSE와 FCM은 경쟁이 아니라 **역할 분담**이다.

**승인 이후 결제 건이 끝나는 경로는 아래가 전부이고, 모든 경로가 FCM 대상이다.** 어느 하나라도 빠지면 사용자는 결과를 통보받지 못한 채 방치된다.

두 폴러는 판정만 하고, 기록과 알림은 `PurchaseResultHandler` 한 곳에서 한다. 체결되지 못하고 끝나는 경우의 상태·사유·SSE·FCM은 `PurchaseEnding` 표에 모여 있다. 순서는 항상 **지금 상태 확인 → 기록 → 커밋 → SSE → (필요하면) FCM**이다. 기록에 실패하면 SSE도 FCM도 보내지 않고, 주기를 시작할 때 읽은 상태에서 그 사이 바뀐 건은 덮어쓰지도 알리지도 않는다.

| `NotificationType` | 발송 지점 (`PurchaseEnding`) | 대응 SSE 이벤트 | SSE 억제 |
| --- | --- | --- | --- |
| `TRADE_SUCCESS` | 입금 폴러, 즉시 체결 (`PurchaseResultHandler.complete`) | `SUCCESS` | **적용** |
| `TRADE_FAILED` | 입금 폴러, 매수 주문 거절 (`ORDER_REJECTED`) | `TRADE_FAILED` | **적용** |
| `DEPOSIT_FAILED` | 입금 폴러, 입금 거절 (`DEPOSIT_REJECTED`) | `DEPOSIT_FAILED` | **적용** |
| `DEPOSIT_TIMEOUT` | 입금 폴러, 2차 인증 시간 초과 (`DEPOSIT_TIMEOUT`) | `TIMEOUT` | **적용** |
| `DEPOSIT_FAILED` | 입금 폴러, 입금 취소 (`DEPOSIT_CANCELLED`, 재승인 가능) | `TIMEOUT` | **적용** |
| `UPBIT_INVALID_KEY` | 입금 폴러, 키 만료·권한 없음 (`INVALID_KEY`) | `UPBIT_INVALID_KEY` | **적용** |
| `DEPOSIT_FAILED` | 입금 폴러, 입금 상태 확인 불가 (`DEPOSIT_UNCONFIRMED`) | `FAILED` | 미적용 — 일반 실패 화면에는 입금 내역을 확인하라는 안내가 없어 항상 발송 |
| `TRADE_FAILED` | 입금 폴러, 매수 주문 결과 확인 불가 (`ORDER_UNCONFIRMED`) | `FAILED` | 미적용 — 일반 실패 화면에는 주문 내역을 확인하라는 안내가 없어 항상 발송 |
| `TRADE_SUCCESS` | 체결 폴러, 지연 체결 (`PurchaseResultHandler.complete`) | `SUCCESS` | 미적용(지연 구간, 사실상 항상 끊김) |
| `TRADE_FAILED` | 체결 폴러, 체결 수량 0 (`ORDER_NOT_FILLED`) / 코인 정보 누락 (`COIN_MISSING`) | `TRADE_FAILED` | 미적용 |
| `TRADE_TIMEOUT` | 체결 폴러, 10분 미체결 취소 (`ORDER_TIMEOUT`) | `TRADE_FAILED` | 미적용 |
| `TRADE_FAILED` | 체결 폴러, 주문 상태 확인 불가 (`EXECUTION_UNCONFIRMED`) | `FAILED` | 미적용 |
| `UPBIT_INVALID_KEY` | 체결 폴러, 키 만료·권한 없음 (`INVALID_KEY`) | `UPBIT_INVALID_KEY` | 미적용 |
| `ORDER_EXPIRED` | `PendingOrderExpirationScheduler.expireOldPendingOrders` | (없음) | 미적용 |

- **억제 규칙**: SSE **발송에 실제로 성공했으면** 동일 이벤트의 FCM은 보내지 않는다. `SseConnectionManager.send()`의 **반환값**으로 판정한다.
- **발송 실패는 예외로 전파하지 않는다.** `send()`는 끊긴 연결(`IOException`)뿐 아니라 이미 완료된 연결(`IllegalStateException`)로의 발송도 `false`로 돌려주고 그 연결을 맵에서 지운다. 연결이 닫힌 뒤 맵에서 지우는 콜백은 비동기로 돌아 닫힌 연결이 잠시 남을 수 있는데, 이때 예외가 호출부로 나가면 뒤이은 FCM 발송까지 빠지거나 진행 중인 결제 건이 실패로 기록된다.
- **커넥션 존재 여부로 판정하면 안 된다.** 서버는 다음 쓰기를 시도할 때 비로소 클라이언트의 끊김을 알게 되므로, 앱을 떠난 직후에는 emitter가 잠시 맵에 남아 "연결됨"으로 보인다. 그 상태에서 발송이 `IOException`으로 실패해도 FCM이 억제되어 결과가 유실된다. **하필 입금을 확인한 폴링 주기가 곧 최종 결과를 보내는 주기**여서 가장 중요한 이벤트가 이 창에 걸린다. 이 때문에 `isConnected()`는 제거했다.
- **입금 210초 타임아웃**(`DEPOSIT_TIMEOUT`)도 FCM 대상이다. 2차 인증은 카카오·네이버 앱에서 완료하므로 이 구간의 사용자는 대부분 티끌 앱을 떠나 있고, SSE는 끊겨 있다. "사용자가 화면 앞에 있으므로 SSE만으로 충분하다"는 초기 가정은 성립하지 않아 인증을 놓친 사용자가 아무 통보도 받지 못했다. `PENDING_PURCHASE`로 복구되어 재승인이 가능하므로 알림 본문은 재승인을 안내한다.
- **남은 한계(알려진 이슈)**: `send()` 성공은 소켓에 써 넣는 데 성공했다는 뜻이지 앱이 실제로 화면에 표시했다는 보장은 아니다. 확실한 해법은 서버가 항상 FCM을 보내고 FE가 `eventId` 기준으로 중복을 제거하는 것이지만, 현재는 "FE에 중복 처리 부담을 주지 않는다"는 방침을 유지한다.
- **발송이 생략되는 두 경우는 INFO로 로깅한다** — `tikkle.fcm.enabled=false`(빈 없음), 디바이스 토큰 0건. 생략되면 사용자에게 아무 흔적도 남지 않으므로, 로그가 없으면 "코드 누락인지 환경 문제인지" 구분할 수 없다.
- **발송 3원칙**: ① 트랜잭션 커밋 이후 발송(롤백 시 허위 알림 방지. 폴러의 결과는 SSE도 커밋 뒤에 보낸다) ② 발송 실패는 상위로 전파하지 않고 로깅만(결제 파이프라인 비차단) ③ FCM이 무효 판정한 토큰(`UNREGISTERED`/`INVALID_ARGUMENT`)은 즉시 정리.
- **비활성 스위치**: `tikkle.fcm.enabled=false`(로컬 기본값)이면 `FirebaseMessaging` 빈이 없어 발송은 no-op이 된다. 페이로드·딥링크 상세 계약은 `Tikkle_notification_spec.md` §7 참조.

---

## 10. 승인 이후 백그라운드 파이프라인

### 10.1 입금 폴링 — `UpbitDepositPollingScheduler` (3초 주기)

`PENDING_DEPOSIT` 상태의 모든 건에 대해 `deposit_uuid`로 업비트 입금 상태를 조회한다.

> **대기 건은 주기를 시작할 때 한 번의 조회로 읽는다**(결제 건·연동 계좌·코인을 조인). 대기 건이 늘어도 대기 중인 동안의 SQL은 주기마다 한 번이다. 업비트 키는 암호문 그대로 읽어 자기 차례에 복호화하므로, 한 사용자의 키를 복호화할 수 없어도 다른 사용자의 건은 그대로 처리한다. 체결 폴링(§10.3)도 같다.

> **타임아웃 판정은 입금 상태 조회 뒤에 한다.** 경과 시간만으로 먼저 끊으면, 폴링이 다른 작업에 밀려 지연됐을 때 **실제로 도착한 입금까지 조회 없이 타임아웃 처리**된다. 그 뒤 사용자가 재승인하면 두 번째 입금 요청이 나가 **원화가 이중 입금**되고 첫 입금분은 업비트에 잔류한다. 계좌 정보가 없어 조회 자체가 불가능한 경우에만 경과 시간으로 판단한다.
>
> **조회가 실패하면 실패로 확정하지 않는다.** 조회 실패는 입금의 실제 상태를 알 수 없다는 뜻이다. 그 사이 사용자가 2차 인증을 마치면 원화는 입금되는데, 건을 실패로 끝내면 주문도 추적도 남지 않는다. 승인 대기로 되돌리는 것도 안 된다. 입금 여부를 모르는 채 재승인을 열면 이중 입금이 될 수 있다. 상태를 그대로 두고 다음 주기에 다시 조회하며, 타임아웃 뒤 10분이 더 지나도록(입금 요청 + 810초) 확인되지 않으면 확인 불가로 종결한다.

| 입금 상태 | 처리 |
| --- | --- |
| 그 외 (대기 중) | SSE `PROCESSING` 발송 후 다음 주기 대기 |
| `ACCEPTED` | 즉시 시장가 매수 실행 (§10.2). **210초가 지났더라도 입금이 도착했으면 매수한다** |
| `REJECTED` | `FAILED` 마킹 + SSE `DEPOSIT_FAILED` + FCM `DEPOSIT_FAILED` (출금된 원화 없음) |
| `CANCELLED` | 210초를 기다리지 않고 바로 **`PENDING_PURCHASE`로 복구**(재승인 가능) + SSE `TIMEOUT` + FCM `DEPOSIT_FAILED`(다시 승인할 수 있다고 안내). 취소된 입금은 원화가 움직이지 않아 재승인해도 이중 입금이 되지 않는다 |
| **210초 경과 + 입금 미도착** | **`PENDING_PURCHASE`로 복구**(재승인 가능) + SSE `TIMEOUT` + FCM `DEPOSIT_TIMEOUT` |
| 업비트 401/403 | `FAILED` + SSE `UPBIT_INVALID_KEY` + FCM `UPBIT_INVALID_KEY` |
| 입금 상태 조회 실패 (5xx·429·타임아웃 등) | 상태를 바꾸지 않고 다음 주기에 다시 조회. SSE·FCM 없음. 210초가 지났어도 승인 대기로 되돌리지 않는다 |
| **810초(210초 + 10분) 경과 + 여전히 조회 실패** | `FAILED`(사유: 입금 상태 확인 불가) + SSE `FAILED` + FCM `DEPOSIT_FAILED`(업비트에서 입금 내역을 확인하도록 안내, SSE 전달 여부와 무관하게 발송). 2차 인증을 마쳤는지 알 수 없으므로 **원화 위치를 단정하지 않는다** |
| 그 외 예기치 못한 오류 (DB 연결 부족 등) | 상태를 바꾸지 않고 다음 주기에 처음부터 다시 처리. 입금이나 매수가 이미 이뤄졌을 수 있어 실패로 확정하지 않는다 |
| **810초 경과 + 예기치 못한 오류** | 입금을 확인하기 전이면 위의 입금 상태 확인 불가와 같고, 입금을 확인한 뒤면 매수 주문 결과 확인 불가(§10.2)로 종결한다 |

### 10.2 시장가 매수 — `UpbitTradeService`

1. **수수료 역산**: 주문 금액 = 잔돈 ÷ 1.0005 (내림). 수수료(0.05%) 포함 총 출금액이 잔돈을 초과하지 않도록 보정
2. **멱등 주문**: 주문 identifier로 `tikkle-{eventId}` 고정값을 사용한다. 업비트는 계정 단위로 이미 쓴 identifier를 다시 받지 않으므로(400 `duplicated_identifier`), 같은 결제 건을 다시 요청해도 중복 주문되지 않는다. 요청이 실패하면 identifier로 주문을 조회해 아래처럼 처리한다

   | 주문 요청 | identifier 조회 | 처리 |
   | --- | --- | --- |
   | 실패 (종류 무관) | 주문이 있음 | 그 주문을 이어서 추적 |
   | 업비트가 거절 (잔액 부족, 최소 주문 금액 미달 등 4xx) | 주문이 없음 (404) | `FAILED` + SSE `TRADE_FAILED` + FCM `TRADE_FAILED`. 원화는 업비트 계좌에 잔류 |
   | 업비트가 거절 | 조회 실패 | **결과를 모름** |
   | 응답 없음·5xx·408·418·429, 식별자 중복(`duplicated_identifier`), 업비트 점검(403 `market_offline`) | 주문이 없음 (404) 또는 조회 실패 | **결과를 모름** |
   | 401, 점검이 아닌 403 | (조회하지 않음) | `FAILED` + SSE `UPBIT_INVALID_KEY` + FCM `UPBIT_INVALID_KEY` |

   - **결과를 모르면 실패로 확정하지 않는다.** 응답을 받지 못한 요청은 업비트가 아직 처리하는 중일 수 있어, 바로 뒤의 조회에 주문이 없어도 접수되지 않았다고 볼 수 없다. 이때 "원화는 업비트에 있다"고 끝내면 실제로 산 코인을 기록하지 못한다
   - 결과를 모르는 건은 `PENDING_DEPOSIT`에 그대로 두고 다음 주기(3초)에 같은 identifier로 다시 요청한다. SSE·FCM은 보내지 않는다
   - 입금 요청 뒤 810초가 지나도록 모르면 `FAILED`(사유: 매수 주문 결과 확인 불가) + SSE `FAILED` + FCM `TRADE_FAILED`(업비트 앱에서 주문 내역을 확인하도록 안내, SSE 전달 여부와 무관하게 발송)로 종결한다. **원화 위치를 단정하지 않는다**
3. **퀵 체결 확인**: 0.5초 간격 × 최대 10회(약 5초) 주문 상태 폴링
   - 시장가 매수는 부분 체결 후 잔량이 `cancel` 되는 것이 정상 흐름이므로 **`done`과 `cancel` 모두 체결 확인 대상**이며, 개별 체결 내역(trades)의 수량·금액을 합산해 평균 단가를 계산한다
   - 체결 확인 → `INVESTED` + `PORTFOLIOS` 갱신 + SSE `SUCCESS` + FCM `TRADE_SUCCESS`(연결이 끊겨 있을 때) + 연결 종료
   - `INVESTED`와 `PORTFOLIOS`는 **한 트랜잭션에서 저장한다**. 저장에 실패하면 둘 다 남지 않고, 다음 주기에 같은 주문을 identifier로 찾아 다시 저장하므로 보유 수량이 두 번 더해지지 않는다
   - 5초 내 미확인 → `PENDING_TRADE` 전이 + SSE `PENDING_TRADE` + 연결 종료 (이후는 §10.3)
4. **주문 접수 후에는 예외를 밖으로 던지지 않는다.** uuid를 잃으면 사용자의 코인이 유실되므로, 체결 확인 중 오류가 나도 `PENDING_TRADE`로 전환해 스케줄러가 이어서 추적한다.

### 10.3 지연 체결 추적 — `UpbitTradePollingScheduler` (10초 주기)

`PENDING_TRADE` 상태의 건을 계속 추적한다. FE 연결은 이미 끊긴 상태일 수 있으며, 결과는 원장에 반영되고 앱은 결제 내역 재조회로 확인한다.

> **판정은 항상 주문 상태 조회 결과로 한다.** 10분 타임아웃은 아직 체결되지 않은 주문을 취소하는 시점일 뿐이다. 경과 시간만으로 먼저 끊으면, 폴링이 밀리거나 서버가 재시작되어 10분 뒤에 건을 봤을 때 **이미 체결된 주문까지 조회 없이 실패로 기록**되어 코인은 매수됐는데 원장에는 없는 상태가 된다. 입금 폴링(§10.1)과 같은 원칙이다.
>
> **조회나 취소가 실패하면 실패로 확정하지 않는다.** 주문의 실제 상태를 모르는 채로 "원화는 업비트에 있다"고 알릴 수 없기 때문이다. 상태를 그대로 두고 다음 주기에 다시 시도하며, 타임아웃 뒤 10분이 더 지나도록(주문 접수 + 20분) 확인되지 않으면 확인 불가로 종결한다.

| 상황 | 처리 |
| --- | --- |
| `done`/`cancel` + 체결 수량 > 0 | 부분 체결 포함 합산 → `INVESTED` + 포트폴리오 갱신 + SSE `SUCCESS` + FCM `TRADE_SUCCESS`. **10분이 지난 뒤에 발견해도 체결로 반영한다** |
| `done`/`cancel` + 체결 수량 0 | `FAILED` + SSE `TRADE_FAILED` + FCM `TRADE_FAILED` (원화는 업비트 잔류) |
| `targetCoin` 정보 누락 | `FAILED` + SSE `TRADE_FAILED` + FCM `TRADE_FAILED` (원화는 업비트 잔류) |
| 미체결 + 10분 전 | 다음 주기 대기 |
| **미체결 + 10분 경과** | 주문 취소를 요청한 뒤 **다시 조회**한다 — 시장 변동성에 물리는 것 방지 |
| ↳ 재조회: 체결 수량 > 0 | 취소 전에 체결된 분량을 합산 → `INVESTED` (위 첫 행과 같은 처리) |
| ↳ 재조회: 체결 수량 0 | `FAILED` + SSE `TRADE_FAILED` + FCM `TRADE_TIMEOUT`. **취소된 원화는 환불되지 않고 업비트 계좌에 보관** |
| ↳ 재조회: 취소가 아직 반영되지 않음 | 다음 주기에 다시 확인 |
| 주문 조회·취소 실패 (5xx·429·타임아웃 등) | 상태를 바꾸지 않고 다음 주기에 재시도. 조회가 실패하면 취소도 요청하지 않는다 |
| **20분 경과 + 여전히 확인 불가** | `FAILED`(사유: 주문 상태 확인 불가) + SSE `FAILED` + FCM `TRADE_FAILED`(업비트 앱에서 주문 내역을 확인하도록 안내). 체결됐는지, 미체결 주문이 남아 있는지 알 수 없으므로 **원화 위치를 단정하지 않는다** |
| 연동 계좌 정보가 없음 | 주문을 조회할 수 없다. 20분까지 기다렸다가 위의 확인 불가와 같게 종결 |
| 업비트 401/403 | `FAILED` + SSE `UPBIT_INVALID_KEY` + FCM `UPBIT_INVALID_KEY` |

> **원화가 업비트에 남는 실패는 반드시 통보한다.** 이전에는 체결 수량 0 / `targetCoin` 누락 두 경로가 SSE도 FCM도 없이 조용히 `FAILED`로만 끝나, 사용자가 자기 원화가 업비트에 있다는 사실을 알 방법이 없었다.

### 10.4 스케줄러 요약

| 스케줄러 | 주기 | 역할 |
| --- | --- | --- |
| `UpbitDepositPollingScheduler` | 3초 | `PENDING_DEPOSIT` 입금 확인 → 매수 실행 (입금 상태나 매수 주문 결과를 모르면 810초까지 재시도) |
| `UpbitTradePollingScheduler` | 10초 | `PENDING_TRADE` 체결 추적 (10분 미체결 시 주문 취소, 20분까지 확인 재시도) |
| `PendingOrderExpirationScheduler` | 매시 정각 | 24시간 경과한 `PENDING_PURCHASE` → `NOT_INVESTED`. 승인이 진행 중이거나 그 사이 승인된 건은 건너뛰고, 실제로 바뀐 건에만 FCM `ORDER_EXPIRED` |
| `AiPortfolioScheduler` | 02:00 / 14:00 KST | 성향 조합별 AI 추천 유니버스 생성 (DeepSeek) |
| `CoinSyncScheduler` | 04:00 KST + 서버 기동 시 | 업비트 원화 마켓 메타데이터 동기화 (원화 외 마켓은 비활성). 실패해도 예외를 던지지 않아 기동을 막지 않고, 기존 메타데이터로 계속 운영한다 |

**폴링 로그 기준** — 기다리는 동안에는 INFO 이상 로그를 남기지 않는다. 폴러가 돌고 있는지는 1분마다 남는 `[PollerHeartbeat]`로 확인한다.

| 상황 | 로그 |
| --- | --- |
| 입금·체결을 기다리는 중, SSE 연결 없음 | DEBUG |
| 결제 건의 상태가 바뀜 | `[PurchaseResultHandler]` INFO 한 줄 (이전 상태, 바뀐 상태, 사유) |
| 업비트 조회·주문 실패 | ERROR 한 줄 — 결제 번호, 응답 코드, 응답 본문 앞부분. 스택은 남기지 않는다 |
| 결과를 확인하지 못하고 종결 | ERROR 한 줄 |
| 예상하지 못한 오류 | ERROR + 스택 |
| 결제 수신·매수 승인을 업무 규칙으로 거절 (카드 불일치, 규칙 없음 등) | WARN 한 줄. 오류 알람은 ERROR 줄 수를 세므로 정상 거절을 ERROR로 남기지 않는다 |

> 분산 락이 없으므로 **단일 인스턴스 구동을 가정**한다. 다중 인스턴스 배포 시 스케줄러 중복 실행 문제가 발생한다.

**스레드 격리 정책** — 스프링 기본 스케줄러 풀은 크기가 1이라 오래 걸리는 작업 하나가 나머지 전부를 막는다. `SchedulingConfig`에서 전용 `TaskScheduler`(풀 5, `tikkle-sched-*`)를 구성하고, 수 분이 걸리는 작업은 `@Async`로 스케줄러 스레드를 즉시 반납한다.

| 작업 | 처리 |
| --- | --- |
| `AiPortfolioScheduler` (정기 실행 + 기동 시 실행) | `@Async` — 9개 조합 × 최대 3회 재시도로 수십 분이 걸릴 수 있다. 기동 시 실행은 9개 조합 모두 최근 12시간 안에 만든 이력이 있으면 건너뛴다 |
| `MarketTopicScheduler` (기동 시 실행) | `@Async` — 외부 RSS 호출이 기동을 막지 않도록 |
| 입금·체결 폴링 | 스케줄러 스레드에서 직접 실행 (짧고 주기가 촘촘함) |

> 이 격리가 없으면 AI 유니버스 생성이 도는 **14:00에 3초 주기 입금 폴링이 수십 분간 멈춘다.** 사용자가 결제하는 시간대이고, 그 사이 도착한 입금이 타임아웃으로 오판되어 원화 이중 입금으로 이어진다(§10.1).

---

## 11. 실패 케이스 총정리 — "내 돈은 어디에 있는가"

| 실패 지점 | 상태 | 원화 위치 | 사용자 안내 |
| --- | --- | --- | --- |
| 승인 시 입금 요청 실패 | `PENDING_PURCHASE` 유지 | 케이뱅크 (이동 없음) | 재시도 유도 |
| 2차 인증 210초 초과 | `PENDING_PURCHASE` 복구 | 케이뱅크 (이동 없음) | 재승인 가능 |
| 입금 거절 (`DEPOSIT_FAILED`) | `FAILED` | 케이뱅크 (이동 없음) | 계좌 잔액 확인 안내 |
| 업비트에서 입금 취소 | `PENDING_PURCHASE` 복구 | 케이뱅크 (이동 없음) | 재승인 가능 |
| 입금 상태 확인 불가 (810초간 조회 실패) | `FAILED` | **단정할 수 없음** — 2차 인증을 마쳤으면 업비트 계좌, 아니면 케이뱅크 (이동 없음) | 업비트에서 입금 내역 확인 안내 |
| 업비트가 매수 주문을 거절 (`TRADE_FAILED`) | `FAILED` | **업비트 계좌 잔류** | 업비트에서 직접 매수/출금 안내 **(필수 고지)** |
| 매수 주문 접수 여부 확인 불가 (입금 요청 뒤 810초까지) | `FAILED` | **단정할 수 없음** — 접수됐으면 코인으로, 아니면 업비트 계좌의 원화로 남아 있다 | 업비트 앱에서 주문 내역 확인 안내 |
| 10분 미체결 → 주문 취소 | `FAILED` | **업비트 계좌 잔류** | 결제 내역에서 취소 확인 |
| 체결 수량 0 | `FAILED` | **업비트 계좌 잔류** | 〃 |
| 매수 주문 상태 확인 불가 (20분간 조회·취소 실패) | `FAILED` | **단정할 수 없음** — 체결됐으면 코인으로, 아니면 업비트 계좌의 원화나 미체결 주문으로 남아 있다 | 업비트 앱에서 주문 내역 확인 안내 |
| 진행 중 키 만료 (`UPBIT_INVALID_KEY`) | `FAILED` | 단계에 따라 상이 | 업비트 재연동 유도 |
| 24시간 미승인 | `NOT_INVESTED` | 케이뱅크 (이동 없음) | 만료 표시 |

### 11.1 알려진 이슈 / 개선 후보

- **TIMEOUT 처리 FE-BE 불일치**: 백엔드는 2차 인증 타임아웃 시 건을 `PENDING_PURCHASE`로 복구해 재승인이 가능하지만, 현재 FE(`PaymentReviewView`)는 `TIMEOUT` 수신 시 해당 건을 로컬에서 '취소'로 표시한다. 목록을 새로고침하면 다시 '대기 중'으로 보이므로, FE가 TIMEOUT을 "재시도 가능" UX로 바꾸는 것이 정합적이다.
- **FE 재구독 미구현 (BE 준비 완료)**: 2차 인증 구간의 앱 이탈은 정상 경로이므로 FE는 앱 재진입(onResume) 시 ① `GET /api/payments/in-progress` 호출 → ② 진행 중인 건이 있으면 해당 화면 복구 → ③ 그 `eventId`로 `/stream` 재구독, 의 순서를 구현해야 한다. 서버는 구독 직후 상태 스냅샷을 보내므로 끊겨 있던 동안의 결과가 유실되지 않는다.
- **승인 버튼 노출 조건**: 결제 피드에서 승인/거절 버튼은 `status == PENDING`일 때만 노출할 것. `IN_PROGRESS`는 이미 승인된 건이라 요청하면 `PAYMENT-006`이 떨어진다.
- **업비트 키 사전 점검**: 앱 부팅 시 `GET /api/users/me`의 `hasUpbitKey: false`를 감지하면 재연동을 선제 안내할 수 있다 (온보딩 화면의 키 만료 재연동 모드로 연결됨).

---

## 12. 관련 문서

- `Tikkle_requirements.md` — §5 FEAT-SYS-001~006 엔진 명세 (본 문서의 상위 요구사항)
- `Tikkle_ERD.md` — `PAYMENT_EVENTS`, `AI_RECOMMENDATION_HISTORY`, `PORTFOLIOS` 등 전체 스키마
- `화면설명서/화면설명서.md` — §7 결제 내역 & 잔돈 투자 (PAY-01~07) 화면 명세
