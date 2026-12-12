package com.spark.backend_payment.application.port.out;

import java.math.BigDecimal;
import java.util.Optional;

public interface StripeWebhookVerificationPort {

	VerifiedStripeWebhookEvent verify(String payload, String stripeSignature);

	record VerifiedStripeWebhookEvent(
			String eventId,
			String eventType,
			Optional<CheckoutSessionEvent> checkoutSession,
			Optional<RefundEvent> refund) {}

	record CheckoutSessionEvent(
			String sessionId,
			String paymentStatus,
			String paymentIntentId,
			Long amountTotalMinor,
			String currency,
			String clientReferenceId,
			String paymentUuidMetadata,
			String tradeUuidMetadata,
			String environmentMetadata) {

		public Optional<BigDecimal> amountMajorUnits() {
			if (amountTotalMinor == null) {
				return Optional.empty();
			}
			return Optional.of(BigDecimal.valueOf(amountTotalMinor, 2));
		}
	}

	record RefundEvent(
			String refundId,
			String status,
			Long amountMinor,
			String currency,
			String failureReason,
			String paymentIntentId,
			String chargeId,
			String paymentUuidMetadata,
			String refundUuidMetadata,
			String environmentMetadata) {

		public Optional<BigDecimal> amountMajorUnits() {
			if (amountMinor == null) {
				return Optional.empty();
			}
			return Optional.of(BigDecimal.valueOf(amountMinor, 2));
		}
	}
}
