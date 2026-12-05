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
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Propagation;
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
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	@DisplayName("이력 저장 실패 시 외부 트랜잭션 없이도 결제 상태 변경이 롤백된다")
	void rollsBackPaymentWhenStatusLogFailsWithoutOuterTransaction() {
		String idempotencyKey = "idem-atomic-rollback-" + UUID.randomUUID();
		String providerIntentId = "pi_atomic_" + UUID.randomUUID();
		Payment.Creation creation = createPayment(idempotencyKey);
		try {
			paymentPersistenceAdapter.save(creation.payment(), creation.statusChange());

			Payment payment = paymentPersistenceAdapter
					.findByPaymentUuid(creation.payment().getPaymentUuid())
					.orElseThrow();
			payment.markProcessing(providerIntentId, PaymentChangeSource.SYSTEM);
			payment.succeed(
							"ch_atomic_" + UUID.randomUUID(),
							payment.getAmount().getAmount(),
							"USD",
							PaymentChangeSource.WEBHOOK,
							Instant.parse("2026-01-01T01:00:00Z"))
					.orElseThrow();

			PaymentStatusChange oversizedReason = new PaymentStatusChange(
					PaymentStatus.PROCESSING,
					PaymentStatus.SUCCEEDED,
					PaymentChangeSource.WEBHOOK,
					"r".repeat(501));

			assertThatThrownBy(() -> paymentPersistenceAdapter.save(payment, oversizedReason))
					.isInstanceOf(RuntimeException.class);

			Payment reloaded = paymentPersistenceAdapter
					.findByPaymentUuid(creation.payment().getPaymentUuid())
					.orElseThrow();
			assertThat(reloaded.getStatus()).isEqualTo(PaymentStatus.READY);
			assertThat(reloaded.getProviderIntentId()).isNull();
			assertThat(reloaded.getProviderChargeId()).isNull();
			assertThat(paymentStatusLogJpaRepository.findByPaymentUuidOrderByCreatedAtAsc(
							creation.payment().getPaymentUuid().toString()))
					.hasSize(1)
					.first()
					.extracting(log -> log.getCurrentStatus())
					.isEqualTo(PaymentStatus.READY);
		} finally {
			cleanupCommittedPayment(creation.payment().getPaymentUuid());
		}
	}

	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	@DisplayName("provider_intent UNIQUE 위반은 멱등 키 충돌로 변환하지 않는다")
	void doesNotMapProviderIntentConflictToIdempotencyException() {
		String sharedIntent = "pi_shared_intent_" + UUID.randomUUID();
		Payment.Creation firstCreation = createPayment("idem-intent-1-" + UUID.randomUUID());
		Payment.Creation secondCreation = createPayment("idem-intent-2-" + UUID.randomUUID());
		try {
			Payment first = firstCreation.payment();
			first.markProcessing(sharedIntent, PaymentChangeSource.SYSTEM);
			paymentPersistenceAdapter.save(
					first,
					new PaymentStatusChange(
							PaymentStatus.READY, PaymentStatus.PROCESSING, PaymentChangeSource.SYSTEM, null));

			Payment second = secondCreation.payment();
			second.markProcessing(sharedIntent, PaymentChangeSource.SYSTEM);

			assertThatThrownBy(() -> paymentPersistenceAdapter.save(
							second,
							new PaymentStatusChange(
									PaymentStatus.READY,
									PaymentStatus.PROCESSING,
									PaymentChangeSource.SYSTEM,
									null)))
					.isInstanceOf(DataIntegrityViolationException.class)
					.isNotInstanceOf(IdempotencyKeyConflictException.class);
		} finally {
			cleanupCommittedPayment(firstCreation.payment().getPaymentUuid());
			cleanupCommittedPayment(secondCreation.payment().getPaymentUuid());
		}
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
		String eventId = "evt_" + UUID.randomUUID();
		PaymentWebhookEntity entity = new PaymentWebhookEntity(
				eventId,
				UUID.randomUUID().toString(),
				"payment_intent.succeeded",
				PaymentWebhookStatus.RECEIVED,
				null,
				Instant.parse("2026-01-01T00:00:00Z"),
				null);

		paymentWebhookJpaRepository.saveAndFlush(entity);

		assertThat(paymentWebhookJpaRepository.findById(eventId)).isPresent();
	}

	private void cleanupCommittedPayment(UUID paymentUuid) {
		String uuid = paymentUuid.toString();
		paymentStatusLogJpaRepository.findByPaymentUuidOrderByCreatedAtAsc(uuid).forEach(paymentStatusLogJpaRepository::delete);
		paymentJpaRepository.findByPaymentUuid(uuid).ifPresent(paymentJpaRepository::delete);
		paymentJpaRepository.flush();
		paymentStatusLogJpaRepository.flush();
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
