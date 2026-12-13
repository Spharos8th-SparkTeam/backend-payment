package com.spark.backend_payment.adaptor.out.mysql.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import com.spark.backend_payment.adaptor.out.mysql.entity.PaymentEntity;
import com.spark.backend_payment.adaptor.out.mysql.entity.PaymentStatusLogEntity;
import com.spark.backend_payment.domain.model.CurrencyCode;
import com.spark.backend_payment.domain.model.Money;
import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentChangeSource;
import com.spark.backend_payment.domain.model.PaymentMethod;
import com.spark.backend_payment.domain.model.PaymentProvider;
import com.spark.backend_payment.domain.model.PaymentStatus;
import com.spark.backend_payment.domain.model.PaymentStatusChange;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PaymentEntityMapperTest {

	private final PaymentEntityMapper mapper = new PaymentEntityMapper();

	@Test
	@DisplayName("도메인 결제를 Entity로 변환하고 다시 복원한다")
	void mapsPaymentRoundTrip() {
		Instant now = Instant.parse("2026-01-01T00:00:00Z");
		Payment payment = Payment.restore(
				UUID.fromString("11111111-1111-1111-1111-111111111111"),
				UUID.fromString("22222222-2222-2222-2222-222222222222"),
				UUID.fromString("33333333-3333-3333-3333-333333333333"),
				UUID.fromString("44444444-4444-4444-4444-444444444444"),
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				PaymentMethod.CARD,
				PaymentProvider.STRIPE,
				"상품",
				"PURCHASE_TERMS",
				"v1",
				now,
				"idem-1",
				PaymentStatus.PROCESSING,
				"cs_test_1",
				"pi_1",
				null,
				null,
				null,
				null,
				null,
				null);

		PaymentEntity entity = mapper.toEntity(payment);
		Payment restored = mapper.toDomain(entity);

		assertThat(restored.getPaymentUuid()).isEqualTo(payment.getPaymentUuid());
		assertThat(restored.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
		assertThat(restored.getProviderSessionId()).isEqualTo("cs_test_1");
		assertThat(restored.getProviderIntentId()).isEqualTo("pi_1");
		assertThat(restored.getAmount()).isEqualTo(payment.getAmount());
		assertThat(entity.getProviderSessionId()).isEqualTo("cs_test_1");
		assertThat(entity.getCurrencyCode()).isEqualTo("USD");
	}

	@Test
	@DisplayName("상태 변경 이력을 Entity로 변환한다")
	void mapsStatusChange() {
		UUID paymentUuid = UUID.fromString("11111111-1111-1111-1111-111111111111");
		PaymentStatusChange change =
				new PaymentStatusChange(null, PaymentStatus.READY, PaymentChangeSource.USER, null);

		PaymentStatusLogEntity entity = mapper.toStatusLogEntity(paymentUuid, change);

		assertThat(entity.getPaymentUuid()).isEqualTo(paymentUuid.toString());
		assertThat(entity.getPreviousStatus()).isNull();
		assertThat(entity.getCurrentStatus()).isEqualTo(PaymentStatus.READY);
		assertThat(entity.getChangeSource()).isEqualTo(PaymentChangeSource.USER);
	}

	@Test
	@DisplayName("updatePaymentResult는 처리 결과만 갱신하고 식별·금액·멱등키는 유지한다")
	void updatePaymentResultChangesOnlyResultFields() {
		Instant now = Instant.parse("2026-01-01T00:00:00Z");
		Payment ready = Payment.restore(
				UUID.fromString("11111111-1111-1111-1111-111111111111"),
				UUID.fromString("22222222-2222-2222-2222-222222222222"),
				UUID.fromString("33333333-3333-3333-3333-333333333333"),
				UUID.fromString("44444444-4444-4444-4444-444444444444"),
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				PaymentMethod.CARD,
				PaymentProvider.STRIPE,
				"상품",
				"PURCHASE_TERMS",
				"v1",
				now,
				"idem-1",
				PaymentStatus.READY,
				null,
				null,
				null,
				null,
				null,
				null,
				null,
				null);
		PaymentEntity entity = mapper.toEntity(ready);

		Payment succeeded = Payment.restore(
				ready.getPaymentUuid(),
				ready.getTradeUuid(),
				ready.getBuyerUuid(),
				ready.getProductUuid(),
				ready.getAmount(),
				ready.getMethod(),
				ready.getProvider(),
				ready.getProductNameSnapshot(),
				ready.getTermsCode(),
				ready.getTermsVersion(),
				ready.getTermsAgreedAt(),
				ready.getIdempotencyKey(),
				PaymentStatus.SUCCEEDED,
				null,
				"pi_1",
				"ch_1",
				now,
				null,
				null,
				null,
				null);
		mapper.updatePaymentResult(entity, succeeded);

		assertThat(entity.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
		assertThat(entity.getProviderIntentId()).isEqualTo("pi_1");
		assertThat(entity.getProviderChargeId()).isEqualTo("ch_1");
		assertThat(entity.getApprovedAt()).isEqualTo(now);
		assertThat(entity.getPaymentUuid()).isEqualTo(ready.getPaymentUuid().toString());
		assertThat(entity.getAmount()).isEqualByComparingTo("25.00");
		assertThat(entity.getIdempotencyKey()).isEqualTo("idem-1");
		assertThat(entity.getTradeUuid()).isEqualTo(ready.getTradeUuid().toString());
	}
}
