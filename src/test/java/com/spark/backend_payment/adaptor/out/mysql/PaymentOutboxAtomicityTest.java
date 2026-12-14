package com.spark.backend_payment.adaptor.out.mysql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.spark.backend_payment.adaptor.out.mysql.entity.PaymentStatusLogEntity;
import com.spark.backend_payment.adaptor.out.mysql.mapper.OutboxEventEntityMapper;
import com.spark.backend_payment.adaptor.out.mysql.mapper.PaymentEntityMapper;
import com.spark.backend_payment.adaptor.out.mysql.repository.OutboxEventJpaRepository;
import com.spark.backend_payment.adaptor.out.mysql.repository.PaymentJpaRepository;
import com.spark.backend_payment.adaptor.out.mysql.repository.PaymentStatusLogJpaRepository;
import com.spark.backend_payment.application.service.PaymentEventOutboxRecorder;
import com.spark.backend_payment.domain.model.CurrencyCode;
import com.spark.backend_payment.domain.model.Money;
import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentChangeSource;
import com.spark.backend_payment.domain.model.PaymentMethod;
import com.spark.backend_payment.domain.model.PaymentProvider;
import com.spark.backend_payment.domain.model.PaymentRefund;
import com.spark.backend_payment.domain.model.PaymentStatus;
import com.spark.backend_payment.domain.model.PaymentStatusChange;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({
	PaymentPersistenceAdapter.class,
	PaymentEntityMapper.class,
	OutboxEventPersistenceAdapter.class,
	OutboxEventEntityMapper.class,
	PaymentEventOutboxRecorder.class
})
class PaymentOutboxAtomicityTest {

	private static final Instant APPROVED_AT = Instant.parse("2026-01-01T00:00:00Z");
	private static final Instant REFUNDED_AT = Instant.parse("2026-01-02T00:00:00Z");
	private static final Money AMOUNT = Money.of(new BigDecimal("25.00"), CurrencyCode.USD);

	@Autowired
	private PaymentPersistenceAdapter paymentPersistenceAdapter;

	@Autowired
	private PaymentEventOutboxRecorder paymentEventOutboxRecorder;

	@Autowired
	private PaymentJpaRepository paymentJpaRepository;

	@Autowired
	private PaymentStatusLogJpaRepository paymentStatusLogJpaRepository;

	@Autowired
	private OutboxEventJpaRepository outboxEventJpaRepository;

	@Autowired
	private PlatformTransactionManager transactionManager;

	@Test
	@DisplayName("결제 승인과 상태 이력, Outbox 저장은 같은 트랜잭션에서 함께 커밋된다")
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	void commitsPaymentAndOutboxTogether() {
		Payment processing = persistProcessingPayment();
		UUID paymentUuid = processing.getPaymentUuid();
		TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);

		try {
			transactionTemplate.executeWithoutResult(status -> approveAndRecordSucceeded(paymentUuid));

			Payment stored = paymentPersistenceAdapter.findByPaymentUuid(paymentUuid).orElseThrow();
			assertThat(stored.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
			assertThat(stored.getApprovedAt()).isEqualTo(APPROVED_AT);
			assertThat(statusLogs(paymentUuid))
					.extracting(PaymentStatusLogEntity::getCurrentStatus)
					.containsExactly(PaymentStatus.READY, PaymentStatus.PROCESSING, PaymentStatus.SUCCEEDED);
			assertThat(outboxEventJpaRepository.findAll())
					.filteredOn(event -> paymentUuid.toString().equals(event.getAggregateUuid()))
					.singleElement()
					.satisfies(event -> {
						assertThat(event.getEventType()).isEqualTo("PAYMENT_SUCCEEDED");
						assertThat(event.getDedupeKey()).isEqualTo("PAYMENT_SUCCEEDED:" + paymentUuid);
					});
		} finally {
			cleanup(paymentUuid);
		}
	}

	@Test
	@DisplayName("Outbox 저장 실패 시 같은 트랜잭션의 결제 승인과 상태 이력도 롤백된다")
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	void rollsBackPaymentWhenOutboxInsertFails() {
		Payment processing = persistProcessingPayment();
		UUID paymentUuid = processing.getPaymentUuid();
		TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);

		try {
			assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
						approveAndRecordSucceeded(paymentUuid);
						Payment approved = paymentPersistenceAdapter.findByPaymentUuid(paymentUuid).orElseThrow();
						paymentEventOutboxRecorder.recordPaymentSucceeded(approved);
					}))
					.isInstanceOf(DataIntegrityViolationException.class);

			Payment stored = paymentPersistenceAdapter.findByPaymentUuid(paymentUuid).orElseThrow();
			assertThat(stored.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
			assertThat(stored.getApprovedAt()).isNull();
			assertThat(statusLogs(paymentUuid))
					.extracting(PaymentStatusLogEntity::getCurrentStatus)
					.containsExactly(PaymentStatus.READY, PaymentStatus.PROCESSING);
			assertThat(outboxEventJpaRepository.findAll())
					.noneMatch(event -> paymentUuid.toString().equals(event.getAggregateUuid()));
		} finally {
			cleanup(paymentUuid);
		}
	}

	@Test
	@DisplayName("환불 확정과 상태 이력, Outbox 저장은 같은 트랜잭션에서 함께 커밋된다")
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	void commitsRefundAndOutboxTogether() {
		Payment succeeded = persistSucceededPayment();
		UUID paymentUuid = succeeded.getPaymentUuid();
		PaymentRefund refund = succeededRefund(succeeded);
		TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);

		try {
			transactionTemplate.executeWithoutResult(status -> refundAndRecord(paymentUuid, refund));

			Payment stored = paymentPersistenceAdapter.findByPaymentUuid(paymentUuid).orElseThrow();
			assertThat(stored.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
			assertThat(statusLogs(paymentUuid))
					.extracting(PaymentStatusLogEntity::getCurrentStatus)
					.containsExactly(
							PaymentStatus.READY,
							PaymentStatus.PROCESSING,
							PaymentStatus.SUCCEEDED,
							PaymentStatus.REFUNDED);
			assertThat(outboxEventJpaRepository.findAll())
					.filteredOn(event -> paymentUuid.toString().equals(event.getAggregateUuid()))
					.extracting(event -> event.getDedupeKey())
					.containsExactlyInAnyOrder(
							"PAYMENT_SUCCEEDED:" + paymentUuid, "PAYMENT_REFUNDED:" + refund.getRefundUuid());
		} finally {
			cleanup(paymentUuid);
		}
	}

	@Test
	@DisplayName("환불 Outbox 저장 실패 시 같은 트랜잭션의 결제 환불 상태와 이력도 롤백된다")
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	void rollsBackWhenRefundOutboxInsertFails() {
		Payment succeeded = persistSucceededPayment();
		UUID paymentUuid = succeeded.getPaymentUuid();
		PaymentRefund refund = succeededRefund(succeeded);
		TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);

		try {
			assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
						refundAndRecord(paymentUuid, refund);
						Payment refunded = paymentPersistenceAdapter.findByPaymentUuid(paymentUuid).orElseThrow();
						paymentEventOutboxRecorder.recordPaymentRefunded(refunded, refund);
					}))
					.isInstanceOf(DataIntegrityViolationException.class);

			Payment stored = paymentPersistenceAdapter.findByPaymentUuid(paymentUuid).orElseThrow();
			assertThat(stored.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
			assertThat(statusLogs(paymentUuid))
					.extracting(PaymentStatusLogEntity::getCurrentStatus)
					.containsExactly(PaymentStatus.READY, PaymentStatus.PROCESSING, PaymentStatus.SUCCEEDED);
			assertThat(outboxEventJpaRepository.findAll())
					.filteredOn(event -> paymentUuid.toString().equals(event.getAggregateUuid()))
					.extracting(event -> event.getEventType())
					.containsExactly("PAYMENT_SUCCEEDED");
		} finally {
			cleanup(paymentUuid);
		}
	}

	private void approveAndRecordSucceeded(UUID paymentUuid) {
		Payment current = paymentPersistenceAdapter.findByPaymentUuid(paymentUuid).orElseThrow();
		current.attachProviderIntentId("pi_" + paymentUuid);
		PaymentStatusChange change = current
				.succeed("ch_" + paymentUuid, AMOUNT.getAmount(), AMOUNT.getCurrency().name(), PaymentChangeSource.WEBHOOK, APPROVED_AT)
				.orElseThrow();
		paymentPersistenceAdapter.update(current, change);
		paymentEventOutboxRecorder.recordPaymentSucceeded(current);
	}

	private void refundAndRecord(UUID paymentUuid, PaymentRefund refund) {
		Payment current = paymentPersistenceAdapter.findByPaymentUuid(paymentUuid).orElseThrow();
		PaymentStatusChange change = current
				.refund(AMOUNT, "단순 변심", PaymentChangeSource.USER)
				.orElseThrow();
		paymentPersistenceAdapter.update(current, change);
		paymentEventOutboxRecorder.recordPaymentRefunded(current, refund);
	}

	private Payment persistProcessingPayment() {
		Payment.Creation creation = Payment.create(
				UUID.randomUUID(),
				UUID.randomUUID(),
				UUID.randomUUID(),
				UUID.randomUUID(),
				AMOUNT,
				PaymentMethod.CARD,
				PaymentProvider.STRIPE,
				"상품",
				"PURCHASE_TERMS",
				"v1",
				Instant.parse("2026-01-01T00:00:00Z"),
				"idem-outbox-" + UUID.randomUUID(),
				PaymentChangeSource.USER);
		paymentPersistenceAdapter.insert(creation.payment(), creation.statusChange());

		Payment ready = paymentPersistenceAdapter
				.findByPaymentUuid(creation.payment().getPaymentUuid())
				.orElseThrow();
		PaymentStatusChange processing = ready
				.attachCheckoutSession("cs_" + ready.getPaymentUuid(), PaymentChangeSource.SYSTEM)
				.orElseThrow();
		paymentPersistenceAdapter.update(ready, processing);
		return paymentPersistenceAdapter.findByPaymentUuid(ready.getPaymentUuid()).orElseThrow();
	}

	private Payment persistSucceededPayment() {
		Payment processing = persistProcessingPayment();
		TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);
		transactionTemplate.executeWithoutResult(status -> approveAndRecordSucceeded(processing.getPaymentUuid()));
		return paymentPersistenceAdapter.findByPaymentUuid(processing.getPaymentUuid()).orElseThrow();
	}

	private static PaymentRefund succeededRefund(Payment payment) {
		PaymentRefund refund = PaymentRefund.request(
				UUID.randomUUID(), payment, "단순 변심", "refund-atomicity-" + UUID.randomUUID());
		String providerRefundId = "re_" + refund.getRefundUuid();
		refund.markProcessing(providerRefundId);
		refund.succeed(providerRefundId, AMOUNT.getAmount(), AMOUNT.getCurrency().name(), REFUNDED_AT);
		return refund;
	}

	private List<PaymentStatusLogEntity> statusLogs(UUID paymentUuid) {
		return paymentStatusLogJpaRepository.findByPaymentUuidOrderByCreatedAtAsc(paymentUuid.toString());
	}

	private void cleanup(UUID paymentUuid) {
		TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);
		transactionTemplate.executeWithoutResult(status -> {
			outboxEventJpaRepository.findAll().stream()
					.filter(event -> event.getAggregateUuid().equals(paymentUuid.toString()))
					.forEach(outboxEventJpaRepository::delete);
			paymentStatusLogJpaRepository
					.findByPaymentUuidOrderByCreatedAtAsc(paymentUuid.toString())
					.forEach(paymentStatusLogJpaRepository::delete);
			paymentJpaRepository.findByPaymentUuid(paymentUuid.toString()).ifPresent(paymentJpaRepository::delete);
		});
	}
}
