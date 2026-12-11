package com.spark.backend_payment.application.port.out;

import com.spark.backend_payment.domain.model.Money;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

public interface StripeCheckoutPort {

	CheckoutSessionResult createCheckoutSession(CreateCheckoutSessionCommand command);

	Optional<CheckoutSessionResult> retrieveCheckoutSession(String sessionId);

	/**
	 * open Session을 expire한다.
	 *
	 * <p>성공 시 expire 이후 Session 스냅샷을 반환한다. 이미 종료되었거나 리소스가 없으면
	 * empty를 반환하므로 호출측에서 재조회해 상태를 구분한다. 연결 실패·타임아웃 등 불확실한
	 * 결과는 {@link com.spark.backend_payment.common.error.BusinessException}으로 던진다.
	 */
	Optional<CheckoutSessionResult> expireCheckoutSession(String sessionId);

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
