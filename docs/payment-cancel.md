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
| READY + Session 미연결 | 아래 **Session 미연결 READY** 정책 |
| CANCELED | 멱등 성공 |
| SUCCEEDED / REFUNDED | 거절 (`INVALID_PAYMENT_STATE`, `4900`). 구매 서비스는 이 코드를 결제 완료로 본다. |
| FAILED | 거절 (`PAYMENT_NOT_COMPLETED`, `4906`). 결제 완료(`4900`)와 구분한다. |

## Session 미연결 READY

Session이 없다는 이유만으로 바로 `CANCELED`하지 않는다. Stripe에서 Session 생성에 성공했으나 DB 저장에 실패했을 수 있다.

결제 생성과 동일한 Stripe 멱등 키(`checkout-session:{paymentUuid}`)로 복구를 시도한다. 결제 `termsAgreedAt` 기준 **24시간(Stripe 멱등 키 최소 보존)** 이내일 때만 복구를 호출한다. 경과 후에는 키 만료로 새 Session이 생길 수 있어 재생성·임의 취소를 하지 않고 `CHECKOUT_SESSION_UNAVAILABLE`로 거절한다.

| 상황 | 처리 |
|---|---|
| Session 생성 진행 중 (`idempotency_key_in_use`) | 거절 (`CHECKOUT_SESSION_UNAVAILABLE`) — 재시도. DB 유지 |
| 복구 거절(인증·권한·요청 검증 등 `CheckoutSessionCreationRejectedException`) | 거절 (`CHECKOUT_SESSION_UNAVAILABLE`). **미생성으로 단정하지 않음**. DB 유지 |
| 복구된 Session이 `open` | Expire 성공 후 Session ID 저장과 함께 `CANCELED` |
| 복구된 Session이 `expired` | Session ID 저장과 함께 `CANCELED` |
| 복구된 Session이 `complete` | 거절 (`INVALID_PAYMENT_STATE`) — 승인 Webhook 대기 |
| Stripe 연결/결과 불확실 | DB 유지 (`BAD_GATEWAY` 등) |
| 멱등 키 보존 기간 경과 | 거절 (`CHECKOUT_SESSION_UNAVAILABLE`) — 재생성하지 않음 |

복구 Session을 expire한 뒤 짧은 TX에서 `provider_session_id`와 `CANCELED`를 함께 커밋한다. 만료 Webhook이 Session ID로 결제를 조회할 수 있고, 이미 `CANCELED`면 이력 없이 멱등 처리한다. 커밋 직전에 다른 Session ID가 연결되어 있으면 거절하고 재시도한다.

## Stripe Session (이미 연결된 경우)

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

1. Stripe retrieve / expire / (미연결 시) idempotent create는 DB 트랜잭션 밖
2. 짧은 TX: `ForUpdate` → 상태 재검증 → `cancel` → CAS `update` + status log
3. Stripe 결과가 불확실하면 DB를 `CANCELED`로 바꾸지 않는다

## 제외

환불 API, DB 스키마 변경, 구매 서비스 결과 전달. 승인 전 취소는 결제 이벤트를 발행하지 않는다.

멱등 키 보존 기간이 지난 Session 미연결 READY의 관리자/배치 강제 해제, Stripe Search 기반 orphan Session 조회는 후속이다.
