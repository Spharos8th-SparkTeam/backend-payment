package com.spark.backend_payment.adaptor.out.mysql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.spark.backend_payment.adaptor.out.mysql.entity.PaymentWebhookEntity;
import com.spark.backend_payment.adaptor.out.mysql.mapper.PaymentEntityMapper;
import com.spark.backend_payment.adaptor.out.mysql.mapper.PaymentRefundEntityMapper;
import com.spark.backend_payment.adaptor.out.mysql.repository.PaymentJpaRepository;
import com.spark.backend_payment.adaptor.out.mysql.repository.PaymentRefundJpaRepository;
import com.spark.backend_payment.adaptor.out.mysql.repository.PaymentStatusLogJpaRepository;
import com.spark.backend_payment.adaptor.out.mysql.repository.PaymentWebhookJpaRepository;
import com.spark.backend_payment.domain.exception.IdempotencyKeyConflictException;
import com.spark.backend_payment.domain.model.CurrencyCode;
import com.spark.backend_payment.domain.model.Money;
import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentChangeSource;
import com.spark.backend_payment.domain.model.PaymentMethod;
import com.spark.backend_payment.domain.model.PaymentProvider;
import com.spark.backend_payment.domain.model.PaymentRefund;
import com.spark.backend_payment.domain.model.PaymentStatus;
import com.spark.backend_payment.domain.model.PaymentStatusChange;
import com.spark.backend_payment.domain.model.PaymentWebhookStatus;
import com.spark.backend_payment.domain.model.RefundStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({
	PaymentPersistenceAdapter.class,
	PaymentRefundPersistenceAdapter.class,
	PaymentEntityMapper.class,
	PaymentRefundEntityMapper.class
})
class PaymentPersistenceAdapterTest {

	@Autowired
	private PaymentPersistenceAdapter paymentPersistenceAdapter;

	@Autowired
	private PaymentRefundPersistenceAdapter paymentRefundPersistenceAdapter;

	@Autowired
	private PaymentStatusLogJpaRepository paymentStatusLogJpaRepository;

	@Autowired
	private PaymentJpaRepository paymentJpaRepository;

	@Autowired
	private PaymentRefundJpaRepository paymentRefundJpaRepository;

	@Autowired
	private PaymentWebhookJpaRepository paymentWebhookJpaRepository;

	@Test
	@DisplayName("결제와 상태 변경 이력을 같은 트랜잭션으로 저장한다")
	void savesPaymentWithStatusLog() {
		Payment.Creation creation = createPayment("idem-save-1");
		paymentPersistenceAdapter.save(creation.payment(), creation.statusChange());

		Optional<Payment> found =
				paymentPersistenceAdapter.findByPaymentUuid(creation.payment().getPaymentUuid());
		assertThat(found).isPresent();
		assertThat(found.get().getStatus()).isEqualTo(PaymentStatus.READY);
		assertThat(paymentStatusLogJpaRepository.findByPaymentUuidOrderByCreatedAtAsc(
						creation.payment().getPaymentUuid().toString()))
				.hasSize(1)
				.first()
				.extracting(log -> log.getCurrentStatus())
				.isEqualTo(PaymentStatus.READY);
	}

	@Test
	@Transactional
	@DisplayName("비관적 잠금 조회로 결제를 읽는다")
	void findsPaymentForUpdate() {
		Payment.Creation creation = createPayment("idem-lock-1");
		paymentPersistenceAdapter.save(creation.payment(), creation.statusChange());

		Optional<Payment> locked = paymentPersistenceAdapter.findByPaymentUuidForUpdate(
				creation.payment().getPaymentUuid());

		assertThat(locked).isPresent();
		assertThat(locked.get().getIdempotencyKey()).isEqualTo("idem-lock-1");
	}

	@Test
	@DisplayName("동일한 멱등 키로 다른 결제를 저장하면 유일성 예외를 변환한다")
	void rejectsDuplicateIdempotencyKey() {
		Payment.Creation first = createPayment("idem-dup-1");
		paymentPersistenceAdapter.save(first.payment(), first.statusChange());

		Payment.Creation second = Payment.create(
				UUID.randomUUID(),
				UUID.randomUUID(),
				UUID.randomUUID(),
				UUID.randomUUID(),
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				PaymentMethod.CARD,
				PaymentProvider.STRIPE,
				"상품",
				"PURCHASE_TERMS",
				"v1",
				Instant.parse("2026-01-01T00:00:00Z"),
				"idem-dup-1",
				PaymentChangeSource.USER);

		assertThatThrownBy(() -> paymentPersistenceAdapter.save(second.payment(), second.statusChange()))
				.isInstanceOf(IdempotencyKeyConflictException.class);
	}

	@Test
	@DisplayName("환불을 저장하고 결제 UUID로 조회한다")
	void savesAndFindsRefund() {
		Payment.Creation creation = createPayment("idem-refund-1");
		Payment payment = creation.payment();
		paymentPersistenceAdapter.save(payment, creation.statusChange());

		payment.markProcessing("pi_refund_1", PaymentChangeSource.SYSTEM);
		PaymentStatusChange succeeded = payment
				.succeed(
						"ch_refund_1",
						payment.getAmount().getAmount(),
						"USD",
						PaymentChangeSource.WEBHOOK,
						Instant.parse("2026-01-01T01:00:00Z"))
				.orElseThrow();
		paymentPersistenceAdapter.save(payment, succeeded);

		PaymentRefund refund =
				PaymentRefund.request(UUID.randomUUID(), payment, "단순 변심", "refund-idem-save-1");
		paymentRefundPersistenceAdapter.save(refund);

		assertThat(paymentRefundPersistenceAdapter.findByPaymentUuid(payment.getPaymentUuid()))
				.hasSize(1)
				.first()
				.extracting(PaymentRefund::getStatus)
				.isEqualTo(RefundStatus.READY);
		assertThat(paymentRefundJpaRepository.count()).isEqualTo(1);
	}

	@Test
	@DisplayName("웹훅 Entity를 provider_event_id 기준으로 저장한다")
	void savesWebhookEntity() {
		PaymentWebhookEntity entity = new PaymentWebhookEntity(
				"evt_test_1",
				UUID.randomUUID().toString(),
				"payment_intent.succeeded",
				PaymentWebhookStatus.RECEIVED,
				null,
				Instant.parse("2026-01-01T00:00:00Z"),
				null);

		paymentWebhookJpaRepository.saveAndFlush(entity);

		assertThat(paymentWebhookJpaRepository.findById("evt_test_1")).isPresent();
		assertThat(paymentJpaRepository.count()).isZero();
	}

	private static Payment.Creation createPayment(String idempotencyKey) {
		return Payment.create(
				UUID.randomUUID(),
				UUID.randomUUID(),
				UUID.randomUUID(),
				UUID.randomUUID(),
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				PaymentMethod.CARD,
				PaymentProvider.STRIPE,
				"상품",
				"PURCHASE_TERMS",
				"v1",
				Instant.parse("2026-01-01T00:00:00Z"),
				idempotencyKey,
				PaymentChangeSource.USER);
	}
}
