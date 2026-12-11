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

## 운영 접근 제한

- `payment.refund.enabled` / `PAYMENT_REFUND_ENABLED` 로 환불 API를 제어한다
- Gateway 경유·서비스 직접 호출 모두 애플리케이션에서 차단한다 (`FORBIDDEN`)
- local/dev 기본값 `true`, prod 배포 워크플로는 `PAYMENT_REFUND_ENABLED=false`
- 기존 결제 생성·조회·취소·Webhook에는 영향 없음

## 제외

- 구매 서비스 연동 및 구매 상태 검증
- 부분 환불
- 환불 상세 조회 API
- Outbox
- 배치 기반 정합성 복구

구매 상태 검증이 완료되기 전까지 운영 환경에 환불 기능을 공개하지 않는다.
