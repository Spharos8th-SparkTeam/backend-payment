package com.spark.backend_payment.application.port.out;

import java.math.BigDecimal;
import java.util.Optional;

public interface StripeWebhookVerificationPort {

	VerifiedStripeWebhookEvent verify(String payload, String stripeSignature);

	record VerifiedStripeWebhookEvent(
			String eventId, String eventType, Optional<CheckoutSessionEvent> checkoutSession) {}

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
}
