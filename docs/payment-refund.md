# 결제 환불 API

Issue: [#21](https://github.com/Spharos8th-SparkTeam/backend-payment/issues/21)

## API

`POST /api/v1/payments/{paymentUuid}/refund`

- Header: `X-Member-UUID` (필수), `Idempotency-Key` (필수)
- Body: `{ "reason": "사용자 환불 사유" }` (필수, 최대 500자)
- 성공: HTTP 200, `ApiResponse<{ paymentUuid, refundUuid, paymentStatus, refundStatus, amount, currencyCode, completedAt }>`
- Stripe Refund가 `pending` / `requires_action`이면 `refundStatus=PROCESSING`, `paymentStatus=SUCCEEDED`로 200 반환

## 권한·검증

- 구매자 본인만 환불 가능 (`LoginMember` + `verifyBuyer`)
- `SUCCEEDED` 결제만 신규 환불 허용
- 전액 환불만 지원. 금액은 서버가 결제 금액으로 결정한다
- 사용자 `reason`은 `payment_refund.reason`에 저장한다
- Stripe Refund reason은 항상 `requested_by_customer` (사용자 입력과 분리)
- **구매 서비스의 거래 상태·환불 가능 여부 검증은 후속 연동 작업**이다
- 환경변수 기반 환불 API 활성/비활성 기능은 **사용하지 않으며, 현재 구현에도 없다**
- 구매 연동 전 기술적 한계: 배송 중·구매확정 거래도 결제 상태가 `SUCCEEDED`이면 환불 요청이 가능하다
- 해당 검증이 완료되기 전까지 **운영 배포 및 실제 사용자 대상 환불 기능 제공은 보류**한다

## 상태 전이

### PaymentRefund

| 현재 | 처리 |
|---|---|
| READY → PROCESSING | Stripe Refund ID 연결 |
| PROCESSING → SUCCEEDED | Stripe `succeeded` 확정 |
| PROCESSING → FAILED | Stripe `failed` / `canceled` 확정 |
| READY → FAILED | 도메인 허용. 네트워크/인증 오류만으로 실패 확정하지 않음 |

### Payment

- Stripe Refund `succeeded` 확인 시에만 `SUCCEEDED → REFUNDED`
- `PROCESSING` / `FAILED` 환불 중에는 Payment를 `SUCCEEDED`로 유지
- 환불 성공 시 `payment_refund` / `payment` / `payment_status_log`를 동일 트랜잭션으로 반영
- Stripe가 성공 이후 환불 실패를 확정하면(재조회 확인) `PaymentRefund SUCCEEDED→FAILED`, `Payment REFUNDED→SUCCEEDED` 복구. 승인 시각·Intent/Charge 유지, `change_source=WEBHOOK`
- `charge_for_pending_refund_disputed` 실패는 신규 환불을 막는다(중복 보상 방지). 자동 재환불은 하지 않는다

## Stripe 연동

- PaymentIntent ID 우선. 없으면 Charge ID 사용
- metadata: `paymentUuid`, `refundUuid`, `environment`
- Stripe API 호출은 DB 트랜잭션 밖
- 동일 멱등 키 재요청: 기존 환불 결과 반환 또는 READY 복구
- READY + `provider_refund_id` 없음: 환불 `createdAt` 기준 **24시간(Stripe 멱등 키 최소 보존)** 이내일 때만 동일 키로 재생성. 경과 시 재요청하지 않음 (`INVALID_PAYMENT_STATE`)
- 동일 키 + 다른 요청 내용 → `IDEMPOTENCY_KEY_CONFLICT`
- 이미 `REFUNDED`여도 동일 멱등 키면 기존 성공 결과 반환
- 서로 다른 멱등 키로 활성 환불(READY/PROCESSING/SUCCEEDED)이 있으면 신규 거절
- `FAILED`가 확정된 경우에만 새 멱등 키로 재시도 허용

## Webhook

| 이벤트 | 처리 |
|---|---|
| `refund.created` | 환불 상태 반영 |
| `refund.updated` | 환불 상태 반영 |
| `refund.failed` | 환불 실패 반영 |
| `charge.refunded` | **이번 구현 제외** |

- 기존 서명 검증·이벤트 멱등(`payment_webhook`) 재사용
- `provider_refund_id` 우선 매핑. 없으면 metadata `refundUuid`로 연결
- 금액·통화·PaymentIntent/Charge·metadata UUID 정합성 검증
- 종료 상태(SUCCEEDED/FAILED)에 역순 이벤트가 와도 상태를 되돌리지 않음
- API 응답과 Webhook 동시성은 환불/결제 ForUpdate + CAS로 제어

## REFUNDED 이후 동일 거래 재결제

- `REFUNDED`는 `active_trade_uuid`를 유지한다 (`FAILED`/`CANCELED`만 슬롯 해제)
- 동일 `tradeUuid`로 신규 결제 요청 시 `ACTIVE_PAYMENT_EXISTS`(409)
- 전액 환불된 거래는 종료된 것으로 보고, 다시 구매하려면 **신규 거래**를 생성하는 방향을 기본안으로 한다
- 구매 서비스의 거래 종료·재구매 정책은 연동 작업에서 최종 확정한다
- 현재 중복 결제 방지 로직 및 상태 전이 정책은 변경하지 않는다

## 환불 상세 조회

`GET /api/v1/payments/{paymentUuid}/refund`

- Header: `X-Member-UUID` (필수)
- 성공: HTTP 200, `ApiResponse<{ refundUuid, paymentUuid, refundAmount, currencyCode, refundStatus, reason, requestedAt, refundedAt }>`
- 구매자 본인만 조회 (`LoginMember` + `verifyBuyer`). 권한 검증 이후 환불 정보를 조회한다
- Stripe API 호출 및 상태 변경 없음. 읽기 전용 트랜잭션
- 해당 결제의 환불 중 `createdAt`이 가장 늦은 1건을 반환한다. 동률이면 `refundUuid` 문자열 내림차순
- `READY`, `PROCESSING`, `SUCCEEDED`, `FAILED` 모두 조회 가능. 이전 성공보다 더 최근 실패·처리 중 요청을 우선한다
- `reason` ← 구매자가 입력한 환불 요청 사유
- `refundAmount` ← `amount`, `requestedAt` ← `createdAt`
- `refundedAt` ← `SUCCEEDED` 상태의 `completedAt`, 그 외 `null` (사후 실패 복구 포함)
- `failureReason`, `providerRefundId`, `idempotencyKey`는 응답에서 제외
- 결제 없음 또는 환불 없음: 404 `NOT_FOUND`
- 다른 구매자: 403 `PAYMENT_ACCESS_DENIED`
- 결제 상세 조회의 5년 조회 제한은 적용하지 않는다
- 전체 환불 이력 조회 API는 제공하지 않는다

## 장기간 READY 환불 운영 복구 절차

Stripe 응답 유실·Webhook 미수신으로 `provider_refund_id`가 NULL인 `READY` 환불이 24시간 이상 남을 수 있다. **자동 복구 배치·관리자 복구 API는 현재 없다.** 아래는 운영자 수동 확인 절차다.

### 안전 원칙

- 24시간 경과만으로 `FAILED` 처리하지 않는다
- `provider_refund_id` NULL만으로 환불 미생성을 단정하지 않는다
- Stripe 환불 목록 조회 결과가 비어 있다는 이유만으로 활성 환불 슬롯을 해제하지 않는다
- 실제 환불 여부가 불확실하면 `READY`와 결제 활성 슬롯을 유지한다
- 수동 SQL로 상태·활성 슬롯을 임의 변경하지 않는다

### 1) DB에서 후보 조회

```sql
SELECT refund_uuid, payment_uuid, status, provider_refund_id, idempotency_key,
       amount, currency_code, created_at, updated_at
FROM payment_refund
WHERE status = 'READY'
  AND provider_refund_id IS NULL
  AND created_at < (UTC_TIMESTAMP(6) - INTERVAL 24 HOUR);
```

결제 쪽 Intent/Charge:

```sql
SELECT payment_uuid, trade_uuid, status, provider_intent_id, provider_charge_id, amount, currency_code
FROM payment
WHERE payment_uuid = '<payment_uuid>';
```

### 2) Stripe에서 실제 환불 내역 확인

참고: [List refunds](https://docs.stripe.com/api/refunds/list), [Idempotent requests](https://docs.stripe.com/api/idempotent_requests)

- Dashboard: PaymentIntent / Charge 상세의 Refunds
- API: `GET /v1/refunds?payment_intent=<pi_...>` 또는 `?charge=<ch_...>`
- **페이지네이션**: `has_more`가 true이면 `starting_after`로 끝까지 조회. 첫 페이지만 보고 부재를 단정하지 않는다

### 3) 정합성 대조

각 Stripe Refund에 대해 확인한다.

- metadata `paymentUuid` / `refundUuid` / `environment`가 DB와 일치하는가
- 금액·통화가 결제·환불 원장과 일치하는가
- Refund ID가 다른 `payment_refund.provider_refund_id`와 충돌하지 않는가

### 4) 상황별 대응

| Stripe 상태 | 대응 |
|---|---|
| `succeeded` (정합) | Webhook 재전송 또는 기존 웹훅 재처리로 DB 반영. 성공 시 Payment `REFUNDED` |
| `pending` / `requires_action` | DB를 `PROCESSING`으로 맞출 수 있으면 웹훅 재처리. 불확실하면 READY 유지 후 재확인 |
| `failed` / `canceled` (정합) | 웹훅 재처리로 `FAILED` 반영. 결제 `SUCCEEDED` 유지 |
| 해당 PI/Charge에 환불 없음 | **미생성으로 단정하지 않음**. 다른 Charge·계정·환경·페이지 누락 가능성을 재확인. 불확실하면 READY 유지 |
| 조회 오류·권한·계정 불일치 | DB 변경 없음. 원인 해결 후 재조회 |

### 5) Webhook 재처리

- Stripe Dashboard/CLI로 동일 `refund.*` 이벤트를 재전송할 수 있으면 기존 웹훅 경로를 우선 사용한다
- `payment_webhook`이 `FAILED`인 이벤트는 재수신 시 복구 가능하다. `PROCESSED`는 덮어쓰지 않는다

### 6) 현재 구현으로 복구할 수 없는 경우

- 멱등 키 24시간 경과 + `provider_refund_id` NULL + Stripe에도 매칭 환불이 확인되지 않음 → 앱 API만으로는 READY를 해제하지 않는다
- 운영 대응: Stripe·DB 증거를 기록하고, 개발/인프라와 함께 원인 분석. **임의 SQL 상태 변경 금지**
- 향후: 배치 기반 결제·환불 정합성 복구(Stripe List + metadata 매칭 + 안전한 상태 반영) 및 관리자 복구 API로 확장

## 제외

- 구매 서비스 연동 및 구매 상태 검증
- 부분 환불
- 전체 환불 이력 조회 API
- 배치 기반 정합성 복구
- 관리자 복구 API
- 환경변수 기반 환불 API 차단

환불 성공 확정 시 `PAYMENT_REFUNDED` Outbox 이벤트는 같은 트랜잭션에서 저장한다. 상세는 `docs/payment-events.md`를 참고한다.

구매 서비스 거래 상태 검증 및 환불 결과 연동은 운영 공개 전 필수 후속 작업이다.
