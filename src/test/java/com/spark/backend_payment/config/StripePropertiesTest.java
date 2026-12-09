package com.spark.backend_payment.config;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class StripePropertiesTest {

	@Test
	@DisplayName("필수 Stripe 설정이 유효하면 기동 검증을 통과한다")
	void acceptsValidProperties() {
		StripeProperties properties = validProperties();

		assertThatCode(properties::validateRequiredProperties).doesNotThrowAnyException();
	}

	@Test
	@DisplayName("Secret Key 누락은 기동 실패다")
	void rejectsMissingSecretKey() {
		StripeProperties properties = validProperties();
		properties.setSecretKey(" ");

		assertThatThrownBy(properties::validateRequiredProperties)
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("STRIPE_SECRET_KEY");
	}

	@Test
	@DisplayName("잘못된 Success URL 형식은 기동 실패다")
	void rejectsInvalidSuccessUrl() {
		StripeProperties properties = validProperties();
		properties.setSuccessUrl("not-a-url");

		assertThatThrownBy(properties::validateRequiredProperties)
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("STRIPE_CHECKOUT_SUCCESS_URL");
	}

	@Test
	@DisplayName("Cancel URL 누락은 기동 실패다")
	void rejectsMissingCancelUrl() {
		StripeProperties properties = validProperties();
		properties.setCancelUrl(null);

		assertThatThrownBy(properties::validateRequiredProperties)
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("STRIPE_CHECKOUT_CANCEL_URL");
	}

	private static StripeProperties validProperties() {
		StripeProperties properties = new StripeProperties();
		properties.setSecretKey("sk_test_dummy_context_only");
		properties.setSuccessUrl("http://localhost:3000/payments/success");
		properties.setCancelUrl("https://www.respark.shop/payments/cancel");
		return properties;
	}
}
