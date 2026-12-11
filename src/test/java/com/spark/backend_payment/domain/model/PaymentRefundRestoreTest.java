package com.spark.backend_payment.domain.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PaymentRefundRestoreTest {

	@Test
	@DisplayName("restore는 전달된 환불 상태를 유지한다")
	void restoreKeepsPersistedState() {
		PaymentRefund refund = PaymentRefund.restore(
				UUID.fromString("55555555-5555-5555-5555-555555555555"),
				UUID.fromString("11111111-1111-1111-1111-111111111111"),
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				"단순 변심",
				"refund-idem",
				RefundStatus.FAILED,
				null,
				"PG 거절",
				null,
				null);

		assertThat(refund.getStatus()).isEqualTo(RefundStatus.FAILED);
		assertThat(refund.getFailureReason()).isEqualTo("PG 거절");
		assertThat(refund.getCompletedAt()).isNull();
	}
}
