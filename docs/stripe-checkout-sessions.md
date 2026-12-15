# Stripe Checkout Sessions 결제 요청

Issue: [#15](https://github.com/Spharos8th-SparkTeam/backend-payment/issues/15)

## 선택 이유

- Hosted Checkout으로 PCI 범위를 Stripe 쪽으로 유지한다.
- 중고거래 상품별 금액·상품명을 `price_data`로 동적 전달한다.
- Embedded Checkout / Payment Element / Payment Links는 사용하지 않는다.

## PaymentIntent 방식과의 차이

| 항목 | PaymentIntent | Checkout Sessions (이번) |
|---|---|---|
| 클라이언트 연동 | `clientSecret` | `checkoutUrl` 리다이렉트 |
| 생성 직후 Intent ID | 있음 | 없을 수 있음 |
| 내부 상태 | Intent 연결 시 PROCESSING | Session 연결 시 PROCESSING |
| 저장 식별자 | `provider_intent_id` | `provider_session_id` (+ 이후 Intent/Charge) |

## 처리 흐름

1. Gateway 인증 (`X-Member-UUID`, `X-Internal-Token`) + `Idempotency-Key`
2. 멱등키 선조회 → 있으면 **거래 payable 재검증** 후 open Session 재사용(200)
3. 없으면 구매 서비스 `GET /api/v1/orders/{tradeId}` 조회
4. `AWAITING_PAYMENT` + `PENDING` + 구매자 일치 + `paidAt == null`
5. 금액 = `productPriceAmount + deliveryFeeAmount` (USD, 스냅샷 유지). Stripe 최소 `$0.50`
6. 다른 멱등 키의 활성 결제가 expired Session이면 CANCELED로 슬롯 해제 후 신규 진행
7. TX1: Payment READY 저장
8. TX 밖: Stripe Checkout Session 생성
9. TX2: `attachCheckoutSession` → PROCESSING + 이력
10. 구매 서비스 `POST /api/v1/internal/orders/{tradeId}/payment-bound`로 `paymentUuid`를 연결한다. 성공 전에 `checkoutUrl`을 반환하지 않는다.
11. 신규 201 / 멱등 재사용 200 + `checkoutUrl`

### Payment Bound

- 요청 Header는 `X-Member-UUID`, `X-Internal-Token`이다. 전달 토큰은 결제 요청에서 검증한 토큰이며 `exp`가 있어야 한다.
- 거래에 연결된 `paymentUuid`가 없거나 현재 결제 UUID와 같으면 `previousPaymentUuid`를 보내지 않는다. 같은 UUID 재연결은 멱등이다.
- 거래에 다른 `paymentUuid`가 있으면 그 값을 `previousPaymentUuid`로 보낸다. 이전 결제가 로컬에 있으면 `FAILED` 또는 `CANCELED`일 때만 새 UUID 연결을 허용한다.
- Bound가 거절되면 Checkout Session을 expire하고 결제를 `CANCELED`로 정리한 뒤 URL을 반환하지 않는다.
- Bound 타임아웃·응답 유실은 같은 `paymentUuid`로 최대 3회 재시도한다. 재시도 후에도 거래의 `paymentUuid`가 현재 결제와 같으면 연결된 것으로 보고 URL을 반환한다.
- 만료가 확정되지 않으면 결제를 임의로 취소하지 않고 URL만 반환하지 않는다. 같은 멱등 키 재시도로 Bound를 다시 시도한다.
- 거래 `paymentStatus`가 `PENDING`, `FAILED`, `CANCELED`이고 phase가 `AWAITING_PAYMENT`, `paidAt`이 없으면 결제할 수 있다. `FAILED`·`CANCELED` 이후 재결제가 가능하다.
- `REFUNDED` 이후 같은 거래의 재결제는 허용하지 않는다. 환불된 거래는 취소 절차를 따르고, 다시 구매하려면 새 거래를 만든다.
- Stripe Session `expired`는 기존처럼 결제 상태 `CANCELED`로 매핑한다. 별도 `EXPIRED` 상태는 두지 않는다. 결제 상세의 `FAILED`, `CANCELED`는 구매 서비스 재결제 판단과 맞다.

Success/Cancel URL 도달만으로 성공·취소를 확정하지 않는다. 웹훅 전 내부 상태는 PROCESSING일 수 있다.

### Session expired

- Stripe 조회 결과가 `expired`로 **확정**된 경우에만 해당 결제를 `CANCELED`로 커밋한다.
- 만료 Session을 확인한 현재 요청은 결제를 `CANCELED`로 커밋한 뒤 `CHECKOUT_SESSION_UNAVAILABLE`(`4904`)를 반환한다.
- 이후 동일 멱등 키로 재요청하면 신규 결제를 만들지 않고 `PAYMENT_RETRY_WITH_NEW_KEY`(`409` / `4905`)를 반환한다.
- 새 멱등 키로 요청하면 만료 슬롯 해제 후 재결제가 가능하다. `4905`는 신규 키 사용 가능 여부만 알리며 결제 성공을 보장하지 않는다.
- `complete`·조회 실패·타임아웃·Session 미연결은 임의 취소하지 않는다.

### 사용자 결제 취소

`POST /api/v1/payments/{paymentUuid}/cancel`로 Session이 연결된 승인 전 결제를 취소한다.
`open` Session은 Expire하고, `expired`는 DB만 `CANCELED`로 맞춘다. 상세는 `docs/payment-cancel.md`.

### 아직 해결되지 않는 문제 (후속)

구매 서비스 거래 취소와 결제 Session Expire의 **서비스 간 자동 연동**은 후속이다.
사용자가 결제 취소 API를 호출하면 Hosted Checkout URL은 Expire로 닫힌다.

## API 예시

`POST /api/v1/payments`

Headers: `X-Member-UUID`, `X-Internal-Token`, `Idempotency-Key`

```json
{
  "tradeUuid": "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
  "methodCode": "CARD",
  "termsCode": "PAYMENT",
  "termsVersion": "2026-01",
  "termsAgreed": true
}
```

Response `data`:

```json
{
  "paymentUuid": "...",
  "tradeUuid": "...",
  "amount": 125.00,
  "currencyCode": "USD",
  "status": "PROCESSING",
  "checkoutUrl": "https://checkout.stripe.com/..."
}
```

## 환경변수

| 이름 | 용도 |
|---|---|
| `STRIPE_SECRET_KEY` | Stripe Secret (Sandbox/Live) |
| `STRIPE_CHECKOUT_SUCCESS_URL` | 프론트 Success URL (http/https) |
| `STRIPE_CHECKOUT_CANCEL_URL` | 프론트 Cancel URL (http/https) |
| `STRIPE_WEBHOOK_SECRET` | Webhook Signing Secret (`whsec_…`). **필수** |
| `STRIPE_ENVIRONMENT` | Checkout metadata `environment` (`local`/`dev`/`prod`). **필수** |

기동 시 Secret Key·Webhook Secret·Environment·Success/Cancel URL을 검증한다. 공백·비 http(s) URL이면 애플리케이션이 기동하지 않는다.

웹훅 상세는 `docs/stripe-webhook.md`를 참고한다.

### Config Server

공통 `backend-payment.yml`: 기본값 없이 `${STRIPE_CHECKOUT_*}` 매핑.  
로컬만 `backend-payment-local.yml`에 localhost 기본값.

프론트 경로가 확정되면 아래 형태로 Secret에 넣는다. **경로 문자열은 프론트 확정 전 임의 고정하지 않는다.**

| 환경 | 프론트 베이스 | Secret 예시 키 |
|---|---|---|
| Local | `http://localhost:3000` | `.env` / local yml 기본값 |
| Dev | `https://dev-frontend-user-lemon.vercel.app` | `STRIPE_CHECKOUT_SUCCESS_URL_DEV` / `_CANCEL_URL_DEV` |
| Prod | `https://www.respark.shop` | `STRIPE_CHECKOUT_SUCCESS_URL_PROD` / `_CANCEL_URL_PROD` |

### GitHub Actions

`gradle.yml` Dev/Prod 배포가 컨테이너에 주입:

- `STRIPE_SECRET_KEY`
- `STRIPE_CHECKOUT_SUCCESS_URL`
- `STRIPE_CHECKOUT_CANCEL_URL`

## DB 변경

신규: `docs/database/payment-current.sql`  
기존 DB: `docs/database/payment-alter-checkout-session.sql`

- `provider_session_id VARCHAR(255) NULL` + `UNIQUE(provider_name, provider_session_id)`
- `active_trade_uuid` GENERATED + `UNIQUE` 복구

실제 Local/Dev/Prod 적용은 사용자가 수행한다. 이번 안전성 개선은 **스키마 변경 없음**.

## 프론트 연동

1. 결제 요청 API 호출 → `checkoutUrl`로 이동
2. Success: `paymentUuid` 쿼리로 상세 조회 API 호출해 상태 확인
3. Cancel URL 도달만으로 자동 CANCELED 되지 않는다. 취소를 확정하려면 `POST /api/v1/payments/{paymentUuid}/cancel` 호출
4. Session 만료 후 재결제: **새 Idempotency-Key** 사용
5. 동일 키의 `FAILED` / `CANCELED` 재요청은 `409` / `4905`이다. 이 응답을 받으면 새 Idempotency-Key를 발급한다.
6. 502 / 5200은 기존 멱등 키를 유지한다. 4900, 4902, 4904는 신규 키 교체 신호로 사용하지 않는다.
7. 최초 502에서 `paymentUuid`를 저장하지 못했더라도, 동일 키 재요청의 `4905`로 신규 키 사용 가능 여부를 판단한다.

| 응답 | 처리 정책 |
|---|---|
| 502 / 5200 | 기존 멱등 키 유지 |
| 409 / 4900 | 기존 상태 오류 처리 |
| 409 / 4901 | 동일 키 요청 데이터 충돌 처리 |
| 409 / 4902 | 활성 결제 존재 처리 |
| 409 / 4904 | 기존 Session 사용 불가 정책 유지 |
| 409 / 4905 | 신규 멱등 키 발급 가능 |

## Swagger Sandbox 테스트

1. Config/`.env`에 Stripe test key와 URL 설정
2. DB ALTER 적용
3. `bootRun` 후 Swagger에서 `POST /api/v1/payments`
4. 반환 URL로 Stripe 테스트 카드 결제
5. 웹훅 미구현이므로 내부 상태는 자동 SUCCEEDED가 되지 않는다

## Stripe 장애

- **미생성 확정**(InvalidRequest·인증/권한 등): READY → FAILED, 이력·failedAt 저장, 활성 슬롯 해제. 최초 응답은 502 / 5200이며 기존 멱등 키를 유지한다. 동일 멱등 키 재요청은 재생성하지 않고 409 / 4905를 반환한다. 신규 멱등 키로 재결제할 수 있으나, 거래 상태·구매자·활성 결제 검증은 그대로 적용된다.
- 동일 키 + `FAILED`/`CANCELED`: 409 / 4905. 동일 키 + `SUCCEEDED`/`REFUNDED`: 409 / 4902.
- 신규 키 요청은 거래 상태 검증을 활성 결제 조회보다 먼저 수행한다. 거래 상태 검증 실패는 409 / 4903 (`TRADE_NOT_PAYABLE`)이며, 결제 완료로 `paidAt`이 설정된 거래 등에서는 4903이 4902보다 먼저 반환될 수 있다. 거래 상태 검증을 통과한 뒤 활성 결제가 있으면 409 / 4902이다.
- **생성 여부 불확실**(연결 실패·타임아웃·429·5xx): READY와 기존 멱등 키를 유지한다. 동일 멱등 키로 Session 복구 가능하며, 이 경우 4905를 반환하지 않는다.
- 멱등 키 처리 중 충돌: 기존 재조회 복구 유지
- Stripe Idempotency-Key: `checkout-session:{paymentUuid}` (무기한 보장 가정 금지)

## 후속 작업

- 구매 서비스 거래 취소 ↔ 결제 Session Expire 자동 연동
- 환불
- 구매 서비스 결과 전달. 결제 성공 Outbox는 `docs/payment-events.md`를 참고한다.
- 약관 회원 API 재검증
