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
2. 멱등키 선조회 → 있으면 구매 재조회 없이 Session 재사용(200)
3. 없으면 구매 서비스 `GET /api/v1/orders/{tradeId}` 조회
4. `AWAITING_PAYMENT` + `PENDING` + 구매자 일치 + `paidAt == null`
5. 금액 = `productPriceAmount + deliveryFeeAmount` (USD)
6. TX1: Payment READY 저장
7. TX 밖: Stripe Checkout Session 생성
8. TX2: `attachCheckoutSession` → PROCESSING + 이력
9. 신규 201 / 멱등 재사용 200 + `checkoutUrl`

Success/Cancel URL 도달만으로 성공·취소를 확정하지 않는다. 웹훅 전 내부 상태는 PROCESSING일 수 있다.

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
| `STRIPE_SECRET_KEY` | Stripe Secret (Sandbox) |
| `STRIPE_CHECKOUT_SUCCESS_URL` | 예: `http://localhost:3000/payments/success` |
| `STRIPE_CHECKOUT_CANCEL_URL` | 예: `http://localhost:3000/payments/cancel` |
| `STRIPE_WEBHOOK_SECRET` | 후속 웹훅. **미설정이어도 결제 요청 기동 가능** |

### Config Server 변경 제안 (직접 수정)

`backend-payment.yml`:

```yaml
stripe:
  secret-key: ${STRIPE_SECRET_KEY}
  webhook-secret: ${STRIPE_WEBHOOK_SECRET:}
  success-url: ${STRIPE_CHECKOUT_SUCCESS_URL}
  cancel-url: ${STRIPE_CHECKOUT_CANCEL_URL}
```

### GitHub Actions Secrets

- `STRIPE_SECRET_KEY_DEV` → 컨테이너 `STRIPE_SECRET_KEY`
- `STRIPE_SECRET_KEY_PROD` → 컨테이너 `STRIPE_SECRET_KEY`

Success/Cancel URL은 Config Server에서 주입한다.

## DB 변경

신규: `docs/database/payment-current.sql`  
기존 DB: `docs/database/payment-alter-checkout-session.sql`

- `provider_session_id VARCHAR(255) NULL` + `UNIQUE(provider_name, provider_session_id)`
- `active_trade_uuid` GENERATED + `UNIQUE` 복구

실제 Local/Dev/Prod 적용은 사용자가 수행한다.

## 프론트 연동

1. 결제 요청 API 호출 → `checkoutUrl`로 이동
2. Success: `paymentUuid` 쿼리로 상세 조회 API 호출해 상태 확인
3. Cancel: 동일하게 상세 조회로 확인 (자동 CANCELED 아님)

## Swagger Sandbox 테스트

1. Config/`.env`에 Stripe test key와 URL 설정
2. DB ALTER 적용
3. `bootRun` 후 Swagger에서 `POST /api/v1/payments`
4. 반환 URL로 Stripe 테스트 카드 결제
5. 웹훅 미구현이므로 내부 상태는 자동 SUCCEEDED가 되지 않는다

## Stripe 장애

- 확정 실패: 결제 READY 유지 가능. 동일 멱등키로 Session 복구
- 타임아웃 등 불확실: FAILED로 확정하지 않음 (재결제 슬롯 오픈 방지)
- Stripe Idempotency-Key: `checkout-session:{paymentUuid}` (무기한 보장 가정 금지)

## 후속 작업

- 웹훅: `checkout.session.completed` / `expired`, `payment_intent.succeeded` / `payment_failed`
- Session 만료 시 활성 결제 해제
- 취소·환불
- Outbox / 구매 서비스 결과 전달
- 약관 회원 API 재검증
