package com.spark.backend_payment.adaptor.out.mysql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import com.spark.backend_payment.domain.model.PaymentStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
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
	@DisplayName("결제 저장과 Outbox 저장은 같은 트랜잭션에서 함께 커밋된다")
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	void commitsPaymentAndOutboxTogether() {
		Payment payment = succeededPayment();
		TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);
		transactionTemplate.executeWithoutResult(status -> {
			paymentPersistenceAdapter.insert(
					payment,
					new com.spark.backend_payment.domain.model.PaymentStatusChange(
							null, PaymentStatus.READY, PaymentChangeSource.USER, null));
			paymentEventOutboxRecorder.recordPaymentSucceeded(payment);
		});

		try {
			assertThat(paymentPersistenceAdapter.findByPaymentUuid(payment.getPaymentUuid())).isPresent();
			assertThat(outboxEventJpaRepository.findAll())
					.anyMatch(event -> event.getDedupeKey().equals("PAYMENT_SUCCEEDED:" + payment.getPaymentUuid()));
		} finally {
			cleanup(payment.getPaymentUuid());
		}
	}

	@Test
	@DisplayName("Outbox 저장 실패 시 같은 트랜잭션의 결제 저장도 롤백된다")
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	void rollsBackPaymentWhenOutboxInsertFails() {
		Payment payment = succeededPayment();
		TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);

		assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
					paymentPersistenceAdapter.insert(
							payment,
							new com.spark.backend_payment.domain.model.PaymentStatusChange(
									null, PaymentStatus.READY, PaymentChangeSource.USER, null));
					paymentEventOutboxRecorder.recordPaymentSucceeded(payment);
					paymentEventOutboxRecorder.recordPaymentSucceeded(payment);
				}))
				.isInstanceOf(RuntimeException.class);

		assertThat(paymentPersistenceAdapter.findByPaymentUuid(payment.getPaymentUuid())).isEmpty();
		assertThat(outboxEventJpaRepository.findAll())
				.noneMatch(event -> event.getAggregateUuid().equals(payment.getPaymentUuid().toString()));
		assertThat(paymentStatusLogJpaRepository.findByPaymentUuidOrderByCreatedAtAsc(
						payment.getPaymentUuid().toString()))
				.isEmpty();
	}

	@Test
	@DisplayName("환불 이벤트도 결제 변경과 같은 트랜잭션에 저장된다")
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	void rollsBackWhenRefundOutboxInsertFails() {
		Payment payment = succeededPayment();
		com.spark.backend_payment.domain.model.PaymentRefund refund =
				com.spark.backend_payment.domain.model.PaymentRefund.restore(
						UUID.randomUUID(),
						payment.getPaymentUuid(),
						payment.getAmount(),
						"단순 변심",
						"refund-atomicity",
						com.spark.backend_payment.domain.model.RefundStatus.SUCCEEDED,
						"re_atomicity",
						null,
						Instant.parse("2026-01-02T00:00:00Z"),
						Instant.parse("2026-01-02T00:00:00Z"));
		TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);

		assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
					paymentPersistenceAdapter.insert(
							payment,
							new com.spark.backend_payment.domain.model.PaymentStatusChange(
									null, PaymentStatus.READY, PaymentChangeSource.USER, null));
					paymentEventOutboxRecorder.recordPaymentRefunded(payment, refund);
					paymentEventOutboxRecorder.recordPaymentRefunded(payment, refund);
				}))
				.isInstanceOf(RuntimeException.class);

		assertThat(paymentPersistenceAdapter.findByPaymentUuid(payment.getPaymentUuid())).isEmpty();
		assertThat(outboxEventJpaRepository.findAll())
				.noneMatch(event -> "PAYMENT_REFUNDED".equals(event.getEventType())
						&& event.getAggregateUuid().equals(payment.getPaymentUuid().toString()));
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

	private static Payment succeededPayment() {
		return Payment.restore(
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
				"idem-outbox-" + UUID.randomUUID(),
				PaymentStatus.SUCCEEDED,
				"cs_atomicity",
				"pi_atomicity",
				"ch_atomicity",
				Instant.parse("2026-01-01T00:00:00Z"),
				null,
				null,
				null,
				null);
	}
}
