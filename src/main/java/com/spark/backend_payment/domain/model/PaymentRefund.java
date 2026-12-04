package com.spark.backend_payment.domain.model;

import com.spark.backend_payment.domain.exception.InvalidRefundStateTransitionException;
import com.spark.backend_payment.domain.exception.PaymentAmountMismatchException;
import com.spark.backend_payment.domain.exception.RefundNotAllowedException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

// 결제와 생명주기를 분리한 전액 환불. 환불 이력은 payment_status_log가 아닌 이 객체의 상태로 관리
public class PaymentRefund {

	private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 120;
	private static final int MAX_PROVIDER_ID_LENGTH = 255;
	private static final int MAX_REASON_LENGTH = 500;

	private final UUID refundUuid;
	private final UUID paymentUuid;
	private final Money amount;
	private final String reason;
	private final String idempotencyKey;

	private RefundStatus status;
	private String providerRefundId;
	private String failureReason;
	private Instant completedAt;

	private PaymentRefund(
			UUID refundUuid, UUID paymentUuid, Money amount, String reason, String idempotencyKey) {
		this.refundUuid = refundUuid;
		this.paymentUuid = paymentUuid;
		this.amount = amount;
		this.reason = reason;
		this.idempotencyKey = idempotencyKey;
		this.status = RefundStatus.READY;
	}

	public static PaymentRefund request(
			UUID refundUuid, Payment payment, String reason, String idempotencyKey) {
		Payment.requireNonNull(refundUuid, "환불 식별자");
		Payment.requireNonNull(payment, "결제");
		Payment.requireText(reason, MAX_REASON_LENGTH, "환불 사유");
		Payment.requireText(idempotencyKey, MAX_IDEMPOTENCY_KEY_LENGTH, "멱등 키");

		if (payment.getStatus() != PaymentStatus.SUCCEEDED) {
			throw new RefundNotAllowedException("승인 완료된 결제만 환불할 수 있습니다.");
		}

		// 부분 환불은 지원하지 않으므로 결제 금액 전체로 고정
		return new PaymentRefund(
				refundUuid, payment.getPaymentUuid(), payment.getAmount(), reason, idempotencyKey);
	}

	public void markProcessing() {
		// SUCCEEDED는 반드시 PROCESSING을 거친 상태이므로 처리 중 알림 재전달로 보고 무시
		if (status == RefundStatus.PROCESSING || status == RefundStatus.SUCCEEDED) {
			return;
		}
		assertCanTransitionTo(RefundStatus.PROCESSING);
		status = RefundStatus.PROCESSING;
	}

	public void succeed(
			String providerRefundId,
			BigDecimal providerAmount,
			String providerCurrencyCode,
			Instant now) {
		Payment.requireText(providerRefundId, MAX_PROVIDER_ID_LENGTH, "PG 환불 식별자");
		Payment.requireNonNull(now, "처리 시각");

		if (status == RefundStatus.SUCCEEDED) {
			if (!providerRefundId.equals(this.providerRefundId)) {
				throw new InvalidRefundStateTransitionException("이미 다른 PG 환불 정보로 성공 처리된 환불입니다.");
			}
			assertProviderAmountMatches(providerAmount, providerCurrencyCode);
			return;
		}
		assertCanTransitionTo(RefundStatus.SUCCEEDED);
		// PG가 보고한 금액·통화가 다르면 상태를 바꾸지 않음
		assertProviderAmountMatches(providerAmount, providerCurrencyCode);

		status = RefundStatus.SUCCEEDED;
		this.providerRefundId = providerRefundId;
		this.completedAt = now;
	}

	public void fail(String failureReason) {
		Payment.requireText(failureReason, MAX_REASON_LENGTH, "환불 실패 사유");

		if (status == RefundStatus.FAILED) {
			return;
		}
		assertCanTransitionTo(RefundStatus.FAILED);

		status = RefundStatus.FAILED;
		this.failureReason = failureReason;
	}

	public boolean blocksNewRefund() {
		return status.blocksNewRefund();
	}

	private void assertProviderAmountMatches(BigDecimal providerAmount, String providerCurrencyCode) {
		if (!amount.matchesProvider(providerAmount, providerCurrencyCode)) {
			throw new PaymentAmountMismatchException("PG 환불 금액 또는 통화가 요청 정보와 일치하지 않습니다.");
		}
	}

	private void assertCanTransitionTo(RefundStatus target) {
		if (!status.canTransitionTo(target)) {
			throw new InvalidRefundStateTransitionException(
					"허용되지 않는 환불 상태 전이입니다. from=" + status + ", to=" + target);
		}
	}

	public UUID getRefundUuid() {
		return refundUuid;
	}

	public UUID getPaymentUuid() {
		return paymentUuid;
	}

	public Money getAmount() {
		return amount;
	}

	public String getReason() {
		return reason;
	}

	public String getIdempotencyKey() {
		return idempotencyKey;
	}

	public RefundStatus getStatus() {
		return status;
	}

	public String getProviderRefundId() {
		return providerRefundId;
	}

	public String getFailureReason() {
		return failureReason;
	}

	public Instant getCompletedAt() {
		return completedAt;
	}
}
