# 결제 취소 API

Issue: [#19](https://github.com/Spharos8th-SparkTeam/backend-payment/issues/19)

## API

`POST /api/v1/payments/{paymentUuid}/cancel`

- Header: `X-Member-UUID` (필수). Request Body 없음
- 성공: HTTP 200, `ApiResponse<{ paymentUuid, status, canceledAt }>`
- 중복 취소: HTTP 200, 기존 `canceledAt` 유지

## 상태 전이

| 현재 | 처리 |
|---|---|
| READY + Session 연결됨 | Expire 가능 시 `CANCELED` |
| PROCESSING | Expire 가능 시 `CANCELED` |
| READY + Session 미연결 | 거절 (`CHECKOUT_SESSION_UNAVAILABLE`) — 생성 중일 수 있음 |
| CANCELED | 멱등 성공 |
| SUCCEEDED / FAILED / REFUNDED | 거절 (`INVALID_PAYMENT_STATE`) |

## Stripe Session

| Session | 처리 |
|---|---|
| `open` | Expire 후 DB 취소 |
| `expired` | Expire 생략, DB 취소 |
| `complete` | 취소 거부 (`INVALID_PAYMENT_STATE`). 승인 Webhook 대기 |
| 조회/Expire 불확실 | DB 변경 없음 (`BAD_GATEWAY` 등) |

조회와 Expire 사이에 상태가 바뀔 수 있으므로 Expire 실패 시 Session을 재조회해 `expired` / `complete` / `open`을 구분한다.

## 변경 출처 (`payment_status_log.change_source`)

| 경로 | source | reason |
|---|---|---|
| 취소 API | `USER` | `사용자 결제 취소` |
| `checkout.session.expired` Webhook | `WEBHOOK` | `Stripe Checkout Session expired` |
| 결제 생성 중 expired 복구 | `SYSTEM` | `Stripe Checkout Session expired` |

취소 API와 expired Webhook이 경합하면 CAS 승자만 이력을 한 번 남긴다. 패자는 재조회 후 이미 `CANCELED`면 멱등 성공한다.

## 트랜잭션

1. Stripe retrieve / expire는 DB 트랜잭션 밖
2. 짧은 TX: `ForUpdate` → 상태 재검증 → `cancel` → CAS `update` + status log
3. Stripe 결과가 불확실하면 DB를 `CANCELED`로 바꾸지 않는다

## READY Session 미연결

Session 생성 중 READY는 취소 API로 닫지 않는다. 동일 `Idempotency-Key`로 결제 생성을 재시도하면 기존 생성 복구 정책이 Session을 연결하거나 확정 실패 시 `FAILED`로 슬롯을 해제한다.

클라이언트가 생성 직후 프로세스를 버리고 취소만 반복하면 READY가 남을 수 있다. 이 경우 다른 멱등 키의 신규 결제는 `ACTIVE_PAYMENT_EXISTS`로 막힌다. 배치/관리자 강제 취소는 이번 범위에서 추가하지 않는다.

## 제외

환불 API, Outbox, DB 스키마 변경, 구매 서비스 결과 전달.
