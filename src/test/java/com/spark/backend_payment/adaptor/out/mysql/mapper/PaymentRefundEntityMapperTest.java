package com.spark.backend_payment.adaptor.out.mysql.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import com.spark.backend_payment.adaptor.out.mysql.entity.PaymentRefundEntity;
import com.spark.backend_payment.domain.model.CurrencyCode;
import com.spark.backend_payment.domain.model.Money;
import com.spark.backend_payment.domain.model.PaymentRefund;
import com.spark.backend_payment.domain.model.RefundStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PaymentRefundEntityMapperTest {

	private final PaymentRefundEntityMapper mapper = new PaymentRefundEntityMapper();

	@Test
	@DisplayName("도메인 환불을 Entity로 변환하고 다시 복원한다")
	void mapsRefundRoundTrip() {
		Instant completedAt = Instant.parse("2026-01-02T00:00:00Z");
		PaymentRefund refund = PaymentRefund.restore(
				UUID.fromString("55555555-5555-5555-5555-555555555555"),
				UUID.fromString("11111111-1111-1111-1111-111111111111"),
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				"단순 변심",
				"refund-idem-1",
				RefundStatus.SUCCEEDED,
				"re_1",
				null,
				completedAt,
				Instant.parse("2026-01-01T00:00:00Z"));

		PaymentRefundEntity entity = mapper.toEntity(refund);
		PaymentRefund restored = mapper.toDomain(entity);

		assertThat(restored.getRefundUuid()).isEqualTo(refund.getRefundUuid());
		assertThat(restored.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
		assertThat(restored.getProviderRefundId()).isEqualTo("re_1");
		assertThat(restored.getCompletedAt()).isEqualTo(completedAt);
		assertThat(entity.getCurrencyCode()).isEqualTo("USD");
	}

	@Test
	@DisplayName("updateRefundResult는 처리 결과만 갱신하고 식별·금액·멱등키·사유는 유지한다")
	void updateRefundResultChangesOnlyResultFields() {
		PaymentRefund ready = PaymentRefund.restore(
				UUID.fromString("55555555-5555-5555-5555-555555555555"),
				UUID.fromString("11111111-1111-1111-1111-111111111111"),
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				"단순 변심",
				"refund-idem-1",
				RefundStatus.READY,
				null,
				null,
				null,
				null);
		PaymentRefundEntity entity = mapper.toEntity(ready);

		Instant completedAt = Instant.parse("2026-01-02T00:00:00Z");
		PaymentRefund succeeded = PaymentRefund.restore(
				ready.getRefundUuid(),
				ready.getPaymentUuid(),
				ready.getAmount(),
				ready.getReason(),
				ready.getIdempotencyKey(),
				RefundStatus.SUCCEEDED,
				"re_1",
				null,
				completedAt,
				null);
		mapper.updateRefundResult(entity, succeeded);

		assertThat(entity.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
		assertThat(entity.getProviderRefundId()).isEqualTo("re_1");
		assertThat(entity.getCompletedAt()).isEqualTo(completedAt);
		assertThat(entity.getRefundUuid()).isEqualTo(ready.getRefundUuid().toString());
		assertThat(entity.getAmount()).isEqualByComparingTo("25.00");
		assertThat(entity.getIdempotencyKey()).isEqualTo("refund-idem-1");
		assertThat(entity.getReason()).isEqualTo("단순 변심");
	}
}
