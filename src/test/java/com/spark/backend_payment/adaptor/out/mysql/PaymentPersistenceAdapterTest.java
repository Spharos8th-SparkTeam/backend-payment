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
import com.spark.backend_payment.domain.exception.ConcurrentPaymentUpdateException;
import com.spark.backend_payment.domain.exception.ConcurrentRefundUpdateException;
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
	void insertsPaymentWithStatusLog() {
		Payment.Creation creation = createPayment("idem-save-1");
		paymentPersistenceAdapter.insert(creation.payment(), creation.statusChange());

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
		paymentPersistenceAdapter.insert(creation.payment(), creation.statusChange());

		Optional<Payment> locked = paymentPersistenceAdapter.findByPaymentUuidForUpdate(
				creation.payment().getPaymentUuid());

		assertThat(locked).isPresent();
		assertThat(locked.get().getIdempotencyKey()).isEqualTo("idem-lock-1");
	}

	@Test
	@DisplayName("동일한 멱등 키로 다른 결제를 저장하면 유일성 예외를 변환한다")
	void rejectsDuplicateIdempotencyKey() {
		Payment.Creation first = createPayment("idem-dup-1");
		paymentPersistenceAdapter.insert(first.payment(), first.statusChange());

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

		assertThatThrownBy(() -> paymentPersistenceAdapter.insert(second.payment(), second.statusChange()))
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
			paymentPersistenceAdapter.insert(creation.payment(), creation.statusChange());

			Payment payment = paymentPersistenceAdapter
					.findByPaymentUuid(creation.payment().getPaymentUuid())
					.orElseThrow();
			payment.markProcessing(providerIntentId, PaymentChangeSource.SYSTEM).orElseThrow();

			PaymentStatusChange oversizedReason = new PaymentStatusChange(
					PaymentStatus.READY,
					PaymentStatus.PROCESSING,
					PaymentChangeSource.SYSTEM,
					"r".repeat(501));

			assertThatThrownBy(() -> paymentPersistenceAdapter.update(payment, oversizedReason))
					.isInstanceOf(DataIntegrityViolationException.class);

			Payment reloaded = paymentPersistenceAdapter
					.findByPaymentUuid(creation.payment().getPaymentUuid())
					.orElseThrow();
			assertThat(reloaded.getStatus()).isEqualTo(PaymentStatus.READY);
			assertThat(reloaded.getProviderIntentId()).isNull();
			assertThat(paymentStatusLogJpaRepository.findByPaymentUuidOrderByCreatedAtAsc(
							creation.payment().getPaymentUuid().toString()))
					.hasSize(1)
					.first()
					.extracting(log -> log.getCurrentStatus())
					.isEqualTo(PaymentStatus.READY);
			assertThat(paymentJpaRepository.findByPaymentUuid(
							creation.payment().getPaymentUuid().toString()))
					.get()
					.extracting(entity -> entity.getVersion())
					.isEqualTo(0L);
		} finally {
			cleanupCommittedPayment(creation.payment().getPaymentUuid());
		}
	}

	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	@DisplayName("provider_intent UNIQUE 위반은 멱등 키 충돌로 변환하지 않는다")
	void doesNotMapProviderIntentConflictToIdempotencyException() {
		String sharedIntent = "pi_idempotency_key_1_" + UUID.randomUUID();
		Payment.Creation firstCreation = createPayment("idem-intent-1-" + UUID.randomUUID());
		Payment.Creation secondCreation = createPayment("idem-intent-2-" + UUID.randomUUID());
		try {
			paymentPersistenceAdapter.insert(firstCreation.payment(), firstCreation.statusChange());
			Payment first = paymentPersistenceAdapter
					.findByPaymentUuid(firstCreation.payment().getPaymentUuid())
					.orElseThrow();
			PaymentStatusChange firstProcessing =
					first.markProcessing(sharedIntent, PaymentChangeSource.SYSTEM).orElseThrow();
			paymentPersistenceAdapter.update(first, firstProcessing);

			paymentPersistenceAdapter.insert(secondCreation.payment(), secondCreation.statusChange());
			Payment second = paymentPersistenceAdapter
					.findByPaymentUuid(secondCreation.payment().getPaymentUuid())
					.orElseThrow();
			PaymentStatusChange secondProcessing =
					second.markProcessing(sharedIntent, PaymentChangeSource.SYSTEM).orElseThrow();

			assertThatThrownBy(() -> paymentPersistenceAdapter.update(second, secondProcessing))
					.isInstanceOf(DataIntegrityViolationException.class)
					.isNotInstanceOf(IdempotencyKeyConflictException.class);
		} finally {
			cleanupCommittedPayment(firstCreation.payment().getPaymentUuid());
			cleanupCommittedPayment(secondCreation.payment().getPaymentUuid());
		}
	}

	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	@DisplayName("오래된 PROCESSING 객체는 확정된 SUCCEEDED 결제를 FAILED로 덮어쓰지 못한다")
	void rejectsStaleFailedOverwriteAfterSucceeded() {
		String idempotencyKey = "idem-cas-payment-" + UUID.randomUUID();
		String providerIntentId = "pi_cas_" + UUID.randomUUID();
		Payment.Creation creation = createPayment(idempotencyKey);
		try {
			paymentPersistenceAdapter.insert(creation.payment(), creation.statusChange());

			Payment processingPayment = paymentPersistenceAdapter
					.findByPaymentUuid(creation.payment().getPaymentUuid())
					.orElseThrow();
			PaymentStatusChange processingChange = processingPayment
					.markProcessing(providerIntentId, PaymentChangeSource.SYSTEM)
					.orElseThrow();
			paymentPersistenceAdapter.update(processingPayment, processingChange);

			Payment staleProcessing = paymentPersistenceAdapter
					.findByPaymentUuid(creation.payment().getPaymentUuid())
					.orElseThrow();
			Long versionAfterProcessing = paymentJpaRepository
					.findByPaymentUuid(creation.payment().getPaymentUuid().toString())
					.orElseThrow()
					.getVersion();

			Payment winner = paymentPersistenceAdapter
					.findByPaymentUuid(creation.payment().getPaymentUuid())
					.orElseThrow();
			PaymentStatusChange succeededChange = winner
					.succeed(
							"ch_cas_" + UUID.randomUUID(),
							winner.getAmount().getAmount(),
							"USD",
							PaymentChangeSource.WEBHOOK,
							Instant.parse("2026-01-01T01:00:00Z"))
					.orElseThrow();
			paymentPersistenceAdapter.update(winner, succeededChange);

			Long versionAfterSucceeded = paymentJpaRepository
					.findByPaymentUuid(creation.payment().getPaymentUuid().toString())
					.orElseThrow()
					.getVersion();
			assertThat(versionAfterSucceeded).isEqualTo(versionAfterProcessing + 1);

			PaymentStatusChange staleFailedChange = staleProcessing
					.fail("card_declined", "실패", PaymentChangeSource.WEBHOOK, Instant.parse("2026-01-01T02:00:00Z"))
					.orElseThrow();

			assertThatThrownBy(() -> paymentPersistenceAdapter.update(staleProcessing, staleFailedChange))
					.isInstanceOf(ConcurrentPaymentUpdateException.class);

			Payment reloaded = paymentPersistenceAdapter
					.findByPaymentUuid(creation.payment().getPaymentUuid())
					.orElseThrow();
			assertThat(reloaded.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
			assertThat(reloaded.getFailureCode()).isNull();
			assertThat(paymentJpaRepository.findByPaymentUuid(
							creation.payment().getPaymentUuid().toString()))
					.get()
					.extracting(entity -> entity.getVersion())
					.isEqualTo(versionAfterSucceeded);
			assertThat(paymentStatusLogJpaRepository.findByPaymentUuidOrderByCreatedAtAsc(
							creation.payment().getPaymentUuid().toString()))
					.extracting(log -> log.getCurrentStatus())
					.containsExactly(PaymentStatus.READY, PaymentStatus.PROCESSING, PaymentStatus.SUCCEEDED)
					.doesNotContain(PaymentStatus.FAILED);
		} finally {
			cleanupCommittedPayment(creation.payment().getPaymentUuid());
		}
	}

	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	@DisplayName("오래된 PROCESSING 환불 객체는 확정된 SUCCEEDED 환불을 FAILED로 덮어쓰지 못한다")
	void rejectsStaleFailedOverwriteAfterRefundSucceeded() {
		String paymentKey = "idem-cas-refund-pay-" + UUID.randomUUID();
		String refundKey = "idem-cas-refund-" + UUID.randomUUID();
		String providerIntentId = "pi_cas_refund_" + UUID.randomUUID();
		String providerRefundId = "re_cas_" + UUID.randomUUID();
		Payment.Creation creation = createPayment(paymentKey);
		UUID refundUuid = UUID.randomUUID();
		try {
			paymentPersistenceAdapter.insert(creation.payment(), creation.statusChange());
			Payment payment = paymentPersistenceAdapter
					.findByPaymentUuid(creation.payment().getPaymentUuid())
					.orElseThrow();
			PaymentStatusChange processing =
					payment.markProcessing(providerIntentId, PaymentChangeSource.SYSTEM).orElseThrow();
			paymentPersistenceAdapter.update(payment, processing);
			payment = paymentPersistenceAdapter
					.findByPaymentUuid(creation.payment().getPaymentUuid())
					.orElseThrow();
			PaymentStatusChange succeeded = payment
					.succeed(
							"ch_cas_refund_" + UUID.randomUUID(),
							payment.getAmount().getAmount(),
							"USD",
							PaymentChangeSource.WEBHOOK,
							Instant.parse("2026-01-01T01:00:00Z"))
					.orElseThrow();
			paymentPersistenceAdapter.update(payment, succeeded);

			payment = paymentPersistenceAdapter
					.findByPaymentUuid(creation.payment().getPaymentUuid())
					.orElseThrow();
			PaymentRefund refund = PaymentRefund.request(refundUuid, payment, "단순 변심", refundKey);
			paymentRefundPersistenceAdapter.insert(refund);

			PaymentRefund processingRefund = paymentRefundPersistenceAdapter
					.findByRefundUuid(refundUuid)
					.orElseThrow();
			processingRefund.markProcessing(providerRefundId);
			paymentRefundPersistenceAdapter.update(processingRefund, RefundStatus.READY);

			PaymentRefund staleProcessing = paymentRefundPersistenceAdapter
					.findByRefundUuid(refundUuid)
					.orElseThrow();

			PaymentRefund winner = paymentRefundPersistenceAdapter
					.findByRefundUuid(refundUuid)
					.orElseThrow();
			winner.succeed(
					providerRefundId,
					winner.getAmount().getAmount(),
					"USD",
					Instant.parse("2026-01-01T02:00:00Z"));
			paymentRefundPersistenceAdapter.update(winner, RefundStatus.PROCESSING);

			staleProcessing.fail("환불 실패");
			assertThatThrownBy(
							() -> paymentRefundPersistenceAdapter.update(staleProcessing, RefundStatus.PROCESSING))
					.isInstanceOf(ConcurrentRefundUpdateException.class);

			PaymentRefund reloaded = paymentRefundPersistenceAdapter
					.findByRefundUuid(refundUuid)
					.orElseThrow();
			assertThat(reloaded.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
			assertThat(reloaded.getFailureReason()).isNull();
		} finally {
			cleanupCommittedRefund(refundUuid);
			cleanupCommittedPayment(creation.payment().getPaymentUuid());
		}
	}

	@Test
	@DisplayName("환불을 저장하고 결제 UUID로 조회한다")
	void insertsAndFindsRefund() {
		Payment.Creation creation = createPayment("idem-refund-1");
		Payment payment = creation.payment();
		paymentPersistenceAdapter.insert(payment, creation.statusChange());

		PaymentStatusChange processing =
				payment.markProcessing("pi_refund_1", PaymentChangeSource.SYSTEM).orElseThrow();
		paymentPersistenceAdapter.update(payment, processing);

		PaymentStatusChange succeeded = payment
				.succeed(
						"ch_refund_1",
						payment.getAmount().getAmount(),
						"USD",
						PaymentChangeSource.WEBHOOK,
						Instant.parse("2026-01-01T01:00:00Z"))
				.orElseThrow();
		paymentPersistenceAdapter.update(payment, succeeded);

		PaymentRefund refund =
				PaymentRefund.request(UUID.randomUUID(), payment, "단순 변심", "refund-idem-save-1");
		paymentRefundPersistenceAdapter.insert(refund);

		assertThat(paymentRefundPersistenceAdapter.findByPaymentUuid(payment.getPaymentUuid()))
				.hasSize(1)
				.first()
				.extracting(PaymentRefund::getStatus)
				.isEqualTo(RefundStatus.READY);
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

	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	@DisplayName("오래된 PROCESSING 취소는 확정된 SUCCEEDED를 CANCELED로 덮어쓰지 못한다")
	void rejectsStaleCancelOverwriteAfterSucceeded() {
		String idempotencyKey = "idem-cas-cancel-" + UUID.randomUUID();
		Payment.Creation creation = createPayment(idempotencyKey);
		try {
			paymentPersistenceAdapter.insert(creation.payment(), creation.statusChange());

			Payment processingPayment = paymentPersistenceAdapter
					.findByPaymentUuid(creation.payment().getPaymentUuid())
					.orElseThrow();
			PaymentStatusChange processingChange = processingPayment
					.attachCheckoutSession("cs_cas_" + UUID.randomUUID(), PaymentChangeSource.SYSTEM)
					.orElseThrow();
			paymentPersistenceAdapter.update(processingPayment, processingChange);

			Payment staleProcessing = paymentPersistenceAdapter
					.findByPaymentUuid(creation.payment().getPaymentUuid())
					.orElseThrow();

			Payment winner = paymentPersistenceAdapter
					.findByPaymentUuid(creation.payment().getPaymentUuid())
					.orElseThrow();
			winner.attachProviderIntentId("pi_cas_cancel_" + UUID.randomUUID());
			PaymentStatusChange succeededChange = winner
					.succeed(
							"ch_cas_cancel_" + UUID.randomUUID(),
							winner.getAmount().getAmount(),
							"USD",
							PaymentChangeSource.WEBHOOK,
							Instant.parse("2026-01-01T01:00:00Z"))
					.orElseThrow();
			paymentPersistenceAdapter.update(winner, succeededChange);

			PaymentStatusChange staleCancelChange = staleProcessing
					.cancel("사용자 결제 취소", PaymentChangeSource.USER, Instant.parse("2026-01-01T02:00:00Z"))
					.orElseThrow();

			assertThatThrownBy(() -> paymentPersistenceAdapter.update(staleProcessing, staleCancelChange))
					.isInstanceOf(ConcurrentPaymentUpdateException.class);

			Payment reloaded = paymentPersistenceAdapter
					.findByPaymentUuid(creation.payment().getPaymentUuid())
					.orElseThrow();
			assertThat(reloaded.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
			assertThat(reloaded.getCanceledAt()).isNull();
			assertThat(paymentStatusLogJpaRepository.findByPaymentUuidOrderByCreatedAtAsc(
							creation.payment().getPaymentUuid().toString()))
					.extracting(log -> log.getCurrentStatus())
					.containsExactly(PaymentStatus.READY, PaymentStatus.PROCESSING, PaymentStatus.SUCCEEDED)
					.doesNotContain(PaymentStatus.CANCELED);
		} finally {
			cleanupCommittedPayment(creation.payment().getPaymentUuid());
		}
	}

	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	@DisplayName("이미 CANCELED인 결제에 대한 중복 취소 CAS는 이력을 추가하지 않고 충돌한다")
	void rejectsStaleDuplicateCancelAfterCanceled() {
		String idempotencyKey = "idem-cas-cancel-dup-" + UUID.randomUUID();
		Payment.Creation creation = createPayment(idempotencyKey);
		try {
			paymentPersistenceAdapter.insert(creation.payment(), creation.statusChange());

			Payment processingPayment = paymentPersistenceAdapter
					.findByPaymentUuid(creation.payment().getPaymentUuid())
					.orElseThrow();
			PaymentStatusChange processingChange = processingPayment
					.attachCheckoutSession("cs_cas_dup_" + UUID.randomUUID(), PaymentChangeSource.SYSTEM)
					.orElseThrow();
			paymentPersistenceAdapter.update(processingPayment, processingChange);

			Payment staleProcessing = paymentPersistenceAdapter
					.findByPaymentUuid(creation.payment().getPaymentUuid())
					.orElseThrow();

			Payment winner = paymentPersistenceAdapter
					.findByPaymentUuid(creation.payment().getPaymentUuid())
					.orElseThrow();
			PaymentStatusChange cancelChange = winner
					.cancel("Stripe Checkout Session expired", PaymentChangeSource.WEBHOOK, Instant.parse("2026-01-01T01:00:00Z"))
					.orElseThrow();
			paymentPersistenceAdapter.update(winner, cancelChange);

			PaymentStatusChange staleUserCancel = staleProcessing
					.cancel("사용자 결제 취소", PaymentChangeSource.USER, Instant.parse("2026-01-01T02:00:00Z"))
					.orElseThrow();

			assertThatThrownBy(() -> paymentPersistenceAdapter.update(staleProcessing, staleUserCancel))
					.isInstanceOf(ConcurrentPaymentUpdateException.class);

			assertThat(paymentStatusLogJpaRepository.findByPaymentUuidOrderByCreatedAtAsc(
							creation.payment().getPaymentUuid().toString()))
					.extracting(log -> log.getCurrentStatus())
					.containsExactly(PaymentStatus.READY, PaymentStatus.PROCESSING, PaymentStatus.CANCELED);
			Payment reloaded = paymentPersistenceAdapter
					.findByPaymentUuid(creation.payment().getPaymentUuid())
					.orElseThrow();
			assertThat(reloaded.getCanceledAt()).isEqualTo(Instant.parse("2026-01-01T01:00:00Z"));
		} finally {
			cleanupCommittedPayment(creation.payment().getPaymentUuid());
		}
	}

	private void cleanupCommittedPayment(UUID paymentUuid) {
		String uuid = paymentUuid.toString();
		paymentStatusLogJpaRepository
				.findByPaymentUuidOrderByCreatedAtAsc(uuid)
				.forEach(paymentStatusLogJpaRepository::delete);
		paymentJpaRepository.findByPaymentUuid(uuid).ifPresent(paymentJpaRepository::delete);
		paymentJpaRepository.flush();
		paymentStatusLogJpaRepository.flush();
	}

	private void cleanupCommittedRefund(UUID refundUuid) {
		paymentRefundJpaRepository
				.findByRefundUuid(refundUuid.toString())
				.ifPresent(paymentRefundJpaRepository::delete);
		paymentRefundJpaRepository.flush();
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
