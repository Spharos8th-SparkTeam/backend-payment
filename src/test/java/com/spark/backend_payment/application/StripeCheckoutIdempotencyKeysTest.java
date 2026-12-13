package com.spark.backend_payment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class StripeCheckoutIdempotencyKeysTest {

	@Test
	@DisplayName("Checkout Session 멱등 키는 checkout-session:{paymentUuid} 포맷이다")
	void buildsCheckoutSessionKey() {
		UUID paymentUuid = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");

		assertThat(StripeCheckoutIdempotencyKeys.forCheckoutSession(paymentUuid))
				.isEqualTo("checkout-session:aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
	}

	@Test
	@DisplayName("paymentUuid가 null이면 NPE다")
	void rejectsNullPaymentUuid() {
		assertThatThrownBy(() -> StripeCheckoutIdempotencyKeys.forCheckoutSession(null))
				.isInstanceOf(NullPointerException.class);
	}
}
