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
	private Instant createdAt;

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

	// DB에서 읽은 값을 도메인으로 복원한다. 상태 변경 이력을 새로 만들지 않는다.
	public static PaymentRefund restore(
			UUID refundUuid,
			UUID paymentUuid,
			Money amount,
			String reason,
			String idempotencyKey,
			RefundStatus status,
			String providerRefundId,
			String failureReason,
			Instant completedAt,
			Instant createdAt) {
		Payment.requireNonNull(refundUuid, "환불 식별자");
		Payment.requireNonNull(paymentUuid, "결제 식별자");
		Payment.requireNonNull(amount, "환불 금액");
		Payment.requireNonNull(status, "환불 상태");
		Payment.requireText(reason, MAX_REASON_LENGTH, "환불 사유");
		Payment.requireText(idempotencyKey, MAX_IDEMPOTENCY_KEY_LENGTH, "멱등 키");
		if (providerRefundId != null) {
			Payment.requireText(providerRefundId, MAX_PROVIDER_ID_LENGTH, "PG 환불 식별자");
		}
		if (failureReason != null) {
			Payment.requireText(failureReason, MAX_REASON_LENGTH, "환불 실패 사유");
		}

		PaymentRefund refund = new PaymentRefund(refundUuid, paymentUuid, amount, reason, idempotencyKey);
		refund.status = status;
		refund.providerRefundId = providerRefundId;
		refund.failureReason = failureReason;
		refund.completedAt = completedAt;
		refund.createdAt = createdAt;
		return refund;
	}

	public void markProcessing(String providerRefundId) {
		Payment.requireText(providerRefundId, MAX_PROVIDER_ID_LENGTH, "PG 환불 식별자");

		 // 동일한 PG 환불 ID가 다시 전달되면 현재 상태와 관계없이 중복 처리 방지
		if (providerRefundId.equals(this.providerRefundId)) {
			return;
		}
		if (status == RefundStatus.PROCESSING) {
			throw new InvalidRefundStateTransitionException("이미 다른 PG 환불 ID가 연결되어 있습니다.");
		}
		assertCanTransitionTo(RefundStatus.PROCESSING);

		status = RefundStatus.PROCESSING;
		this.providerRefundId = providerRefundId;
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
		// 다른 환불 건의 성공 결과가 반영되는 것을 방지
		if (!providerRefundId.equals(this.providerRefundId)) {
			throw new InvalidRefundStateTransitionException("기존 PG 환불 ID와 전달받은 PG 환불 ID가 일치하지 않습니다.");
		}
		// PG가 보고한 금액·통화가 다르면 상태를 바꾸지 않음
		assertProviderAmountMatches(providerAmount, providerCurrencyCode);

		status = RefundStatus.SUCCEEDED;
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

	/**
	 * Stripe가 이미 성공 처리된 환불을 사후 실패로 확정한 경우의 복구 전이.
	 * 일반 {@link #fail(String)} 과 구분하며, 동일 PG 환불 ID에 대해서만 허용한다.
	 */
	public void failAfterSucceeded(String failureReason, String expectedProviderRefundId) {
		Payment.requireText(failureReason, MAX_REASON_LENGTH, "환불 실패 사유");
		Payment.requireText(expectedProviderRefundId, MAX_PROVIDER_ID_LENGTH, "PG 환불 식별자");

		if (status == RefundStatus.FAILED) {
			if (!expectedProviderRefundId.equals(this.providerRefundId)) {
				throw new InvalidRefundStateTransitionException("이미 다른 PG 환불 정보로 실패 처리된 환불입니다.");
			}
			return;
		}
		if (status != RefundStatus.SUCCEEDED) {
			throw new InvalidRefundStateTransitionException(
					"성공 확정 이후 실패 복구는 SUCCEEDED에서만 허용됩니다. status=" + status);
		}
		if (!expectedProviderRefundId.equals(this.providerRefundId)) {
			throw new InvalidRefundStateTransitionException("기존 PG 환불 ID와 전달받은 PG 환불 ID가 일치하지 않습니다.");
		}

		status = RefundStatus.FAILED;
		this.failureReason = failureReason;
		// 더 이상 성공 완료 상태가 아니므로 refundedAt 산출 기준(completedAt)을 해제한다.
		this.completedAt = null;
	}

	/** 분쟁으로 환불이 실패한 경우 추가 환불 시 중복 보상 위험이 있다. */
	public boolean blocksNewRefundDueToDispute() {
		return status == RefundStatus.FAILED
				&& failureReason != null
				&& failureReason.contains("charge_for_pending_refund_disputed");
	}

	public boolean blocksNewRefund() {
		return status.blocksNewRefund() || blocksNewRefundDueToDispute();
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

	/** DB 생성 시각. 신규 request() 직후·미영속 객체는 null일 수 있다. */
	public Instant getCreatedAt() {
		return createdAt;
	}
}
