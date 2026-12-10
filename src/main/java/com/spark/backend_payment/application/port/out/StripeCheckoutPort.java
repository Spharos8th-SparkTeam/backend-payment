package com.spark.backend_payment.application.port.out;

import com.spark.backend_payment.domain.model.Money;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

public interface StripeCheckoutPort {

	CheckoutSessionResult createCheckoutSession(CreateCheckoutSessionCommand command);

	Optional<CheckoutSessionResult> retrieveCheckoutSession(String sessionId);

	Optional<PaymentIntentSnapshot> retrievePaymentIntent(String paymentIntentId);

	record CreateCheckoutSessionCommand(
			UUID paymentUuid,
			UUID tradeUuid,
			String productName,
			Money amount,
			String stripeIdempotencyKey,
			String environment) {}

	record CheckoutSessionResult(
			String sessionId, String checkoutUrl, String status, String paymentIntentId) {

		public boolean isOpen() {
			return "open".equalsIgnoreCase(status);
		}

		public boolean isExpired() {
			return "expired".equalsIgnoreCase(status);
		}

		public boolean isComplete() {
			return "complete".equalsIgnoreCase(status);
		}
	}

	record PaymentIntentSnapshot(
			String paymentIntentId,
			String status,
			String latestChargeId,
			BigDecimal amount,
			String currencyCode,
			String paymentUuidMetadata,
			String tradeUuidMetadata,
			String environmentMetadata) {}
}
