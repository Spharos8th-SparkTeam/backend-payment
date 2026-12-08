package com.spark.backend_payment.domain.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PaymentRestoreTest {

	@Test
	@DisplayName("restore는 전달된 상태를 유지하고 새 이력을 만들지 않는다")
	void restoreKeepsPersistedState() {
		Instant now = Instant.parse("2026-01-01T00:00:00Z");
		Payment payment = Payment.restore(
				UUID.fromString("11111111-1111-1111-1111-111111111111"),
				UUID.fromString("22222222-2222-2222-2222-222222222222"),
				UUID.fromString("33333333-3333-3333-3333-333333333333"),
				UUID.fromString("44444444-4444-4444-4444-444444444444"),
				Money.of(new BigDecimal("10.00"), CurrencyCode.USD),
				PaymentMethod.CARD,
				PaymentProvider.STRIPE,
				"상품",
				"TERMS",
				"v1",
				now,
				"idem",
				PaymentStatus.SUCCEEDED,
				null,
				"pi_1",
				"ch_1",
				now,
				null,
				null,
				null,
				null);

		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
		assertThat(payment.getProviderChargeId()).isEqualTo("ch_1");
		assertThat(payment.getApprovedAt()).isEqualTo(now);
	}
}
