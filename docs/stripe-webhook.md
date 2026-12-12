# Stripe Webhook 결제 결과 처리

Issue: [#17](https://github.com/Spharos8th-SparkTeam/backend-payment/issues/17)

## API

`POST /api/v1/payments/webhooks/stripe`

- Stripe → Gateway → payment-service
- Header: `Stripe-Signature` (필수)
- Body: 원본 JSON payload (서명 검증용, 파싱 전 변조 금지)
- 사용자 Access Token / Gateway Internal Token **불필요**
- 성공: HTTP 200
- 서명 실패·헤더 누락·비정상 payload: HTTP 400
- 일시 장애·매핑 실패·정합성 오류: HTTP 5xx (또는 금액 불일치 시 400)

서명 검증은 **backend-payment**에서만 수행한다. Gateway는 인증 예외와 라우팅만 담당한다.

## Gateway 인증 예외 (필수 선행 배포)

Webhook 수신을 위해 Gateway에서 다음 **POST 경로만** 사용자 인증 예외로 등록해야 한다.

`POST /api/v1/payments/webhooks/stripe`

- 결제 생성·조회·취소·환불 API는 예외 대상이 아니다.
- `/api/v1/payments/**` 전체를 공개하면 안 된다.
- 기존 라우트 `Path=/api/v1/payments/**`로 웹훅 경로 전달은 가능하다.

| 구분 | 상태 |
|---|---|
| 로컬 Gateway 코드 반영 | 개발 PC/워크스페이스에 반영된 것과 별개로 취급 |
| 원격 브랜치 머지 | Gateway 저장소 PR 머지 완료 여부는 별도 확인 |
| Dev/Prod 실제 배포 | **머지 ≠ 배포 완료.** 배포 확인 전 “완료”로 기록하지 않는다 |

Gateway 인증 예외가 배포되지 않은 환경에서는 Stripe → Gateway 호출이 401로 거절될 수 있다.

## 이벤트 정책

| 이벤트 | 처리 |
|---|---|
| `checkout.session.completed` | **승인 기준.** `payment_status=paid` + Session/Intent 금액·통화·UUID 검증 후 `PROCESSING → SUCCEEDED` |
| `checkout.session.expired` | READY/PROCESSING만 `CANCELED`. SUCCEEDED 역전 없음 |
| `payment_intent.succeeded` | 상태 변경 없음 (중복 승인 방지) |
| `payment_intent.payment_failed` | 상태 변경 없음 (카드 재시도 가능) |
| `refund.created` / `refund.updated` / `refund.failed` | 환불 상태 반영. `succeeded` 확정 시에만 Payment `REFUNDED`. SUCCEEDED 이후 실패는 Stripe 재조회 후 실제 실패만 복구. 상세는 `docs/payment-refund.md` |
| `charge.refunded` | **미처리** (이번 구현 제외, 수신 시 unsupported로 PROCESSED) |
| 그 외 | 상태 변경 없이 PROCESSED |

Checkout Session 생성 시 결제 수단은 **CARD만** 허용한다.

### 환불 웹훅

- Refund metadata의 `paymentUuid` / `refundUuid` / `environment`로 환경 구분 및 조기 도착 매핑
- `provider_refund_id` 우선, 없으면 metadata `refundUuid`로 `payment_refund` 연결
- 금액·통화·PaymentIntent/Charge 정합성 검증. 종료 상태 역전 금지
- 환불 API 응답과 Webhook 동시성은 ForUpdate + CAS로 제어

### 승인 멱등 (SUCCEEDED / REFUNDED)

- 동일 Session·Intent·Charge·금액이면 상태/이력 변경 없이 webhook만 `PROCESSED`
- Intent/Charge 등 충돌 정보는 정상 중복과 구분하여 webhook `FAILED` + non-2xx
- `attachProviderIntentId`는 **PROCESSING** 승인 경로에서만 호출한다

## 환경 구분

Checkout Session / PaymentIntent / Refund metadata에 `environment`를 넣는다.

| 설정 | 예 |
|---|---|
| `STRIPE_ENVIRONMENT` | `local` / `dev` / `prod` |

- metadata `environment`가 있고 현재 설정과 다르면 무시(2xx)
- metadata가 없는 기존 Session은 Session ID·결제 원장 매핑으로 계속 검증
- 매핑 실패(현재 환경으로 보이는 completed)는 5xx로 재시도 가능하게 둔다

## Webhook Secret 설정

| 환경 | Signing Secret 출처 | 앱 환경변수 |
|---|---|---|
| Local | Stripe CLI `stripe listen` 출력 `whsec_…` 또는 Dashboard 로컬 Endpoint | `.env`의 `STRIPE_WEBHOOK_SECRET` |
| Dev | Dev Endpoint Signing Secret | GitHub `STRIPE_WEBHOOK_SECRET_DEV` → 컨테이너 `STRIPE_WEBHOOK_SECRET` |
| Prod | Prod Endpoint Signing Secret | GitHub `STRIPE_WEBHOOK_SECRET_PROD` → 컨테이너 `STRIPE_WEBHOOK_SECRET` |

- Secret Key(`sk_…`)와 Webhook Secret(`whsec_…`)은 서로 다른 값이다.
- Secret 미설정 시 애플리케이션 기동 실패. 서명 검증 우회 없음.
- Dev/Prod Endpoint·Secret을 분리해 환경 간 이벤트 혼입을 줄인다.

## 멱등·동시성

- `payment_webhook.provider_event_id` PK로 수신 기록
- 상태: `RECEIVED` → `PROCESSED` / `FAILED` (스키마에 PROCESSING 없음)
- `RECEIVED`는 영구 선점이 아님. 재수신 시 복구 가능
- `FAILED` 재처리 가능. `PROCESSED`는 FAILED로 덮어쓰지 않음
- 최종 TX에서 webhook 행 잠금 + 결제 CAS + `payment_status_log` 원자 반영
- Stripe API 호출은 DB 트랜잭션 밖
- 취소 API(`USER`)와 `checkout.session.expired`(`WEBHOOK`)가 경합하면 CAS 승자만 이력을 남긴다. 이미 `CANCELED`면 웹훅/취소 모두 멱등 처리한다.
- 승인(`SUCCEEDED`) 이후 expired/cancel은 상태를 역전하지 않는다.

## 로컬 테스트 (Stripe CLI)

```bash
# 1) .env 에 STRIPE_SECRET_KEY, STRIPE_WEBHOOK_SECRET, STRIPE_ENVIRONMENT=local
# 2) 앱 기동 후 포트 확인
# 3) Gateway 경유 시: 로컬 Gateway에 웹훅 인증 예외가 반영·기동되어 있어야 한다
stripe listen --forward-to localhost:{GATEWAY_OR_APP_PORT}/api/v1/payments/webhooks/stripe
# 4) listen 이 출력한 whsec_ 를 STRIPE_WEBHOOK_SECRET 에 넣고 앱 재기동
# 5) 결제 요청 API로 Checkout Session 생성 → Sandbox 카드 결제
# 6) DB 검증 (아래 SQL)
```

`stripe trigger` 이벤트는 DB 결제와 연결되지 않을 수 있으므로 E2E와 구분한다.

## DB 검증 SQL

```sql
SELECT payment_uuid, status, provider_session_id, provider_intent_id, provider_charge_id, approved_at
FROM payment
WHERE payment_uuid = '{paymentUuid}';

SELECT provider_event_id, payment_uuid, event_type, status, error_message, received_at, processed_at
FROM payment_webhook
ORDER BY received_at DESC
LIMIT 20;

SELECT payment_uuid, previous_status, current_status, change_source, reason, created_at
FROM payment_status_log
WHERE payment_uuid = '{paymentUuid}'
ORDER BY created_at;
```

## Dev/Prod 배포 전 필수

1. GitHub Secrets: `STRIPE_WEBHOOK_SECRET_DEV` / `STRIPE_WEBHOOK_SECRET_PROD`
2. 컨테이너에 `STRIPE_WEBHOOK_SECRET`, `STRIPE_ENVIRONMENT` 주입 (CI 반영)
3. Stripe Dashboard에 Endpoint 등록  
   - Dev/Prod 각각 Endpoint + Signing Secret  
   - URL: `https://{gateway-host}/api/v1/payments/webhooks/stripe`
4. **Gateway** `POST /api/v1/payments/webhooks/stripe` 인증 예외 **머지 및 해당 환경 배포 완료** 확인
5. Secret 등록 **이전**에 payment 코드 배포 시 기동 실패 → 배포 순서 준수

## 제외 범위

구매 서비스 결과 전달과 배치 정합성. 결제 성공·환불 완료 Outbox는 `docs/payment-events.md`를 참고한다.

승인 전 결제 취소 API는 `docs/payment-cancel.md`를 참고한다.
