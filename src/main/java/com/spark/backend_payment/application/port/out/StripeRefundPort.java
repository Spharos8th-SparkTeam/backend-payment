package com.spark.backend_payment.application.port.out;

import com.spark.backend_payment.domain.model.Money;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

public interface StripeRefundPort {

	RefundResult createRefund(CreateRefundCommand command);

	Optional<RefundResult> retrieveRefund(String providerRefundId);

	record CreateRefundCommand(
			String paymentIntentId,
			String chargeId,
			Money amount,
			String stripeIdempotencyKey,
			UUID paymentUuid,
			UUID refundUuid,
			String environment) {
	}

	record RefundResult(
			String refundId,
			String status,
			BigDecimal amount,
			String currencyCode,
			String failureReason,
			String paymentIntentId,
			String chargeId,
			String paymentUuidMetadata,
			String refundUuidMetadata,
			String environmentMetadata) {

		public boolean isSucceeded() {
			return "succeeded".equalsIgnoreCase(status);
		}

		public boolean isPending() {
			return "pending".equalsIgnoreCase(status) || "requires_action".equalsIgnoreCase(status);
		}

		public boolean isFailed() {
			return "failed".equalsIgnoreCase(status);
		}

		public boolean isCanceled() {
			return "canceled".equalsIgnoreCase(status);
		}
	}
}
