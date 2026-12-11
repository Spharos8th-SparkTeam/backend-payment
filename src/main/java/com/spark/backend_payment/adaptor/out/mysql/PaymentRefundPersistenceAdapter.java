package com.spark.backend_payment.adaptor.out.mysql;

import com.spark.backend_payment.adaptor.out.mysql.mapper.PaymentRefundEntityMapper;
import com.spark.backend_payment.adaptor.out.mysql.repository.PaymentRefundJpaRepository;
import com.spark.backend_payment.application.port.out.PaymentRefundRepositoryPort;
import com.spark.backend_payment.domain.exception.ConcurrentRefundUpdateException;
import com.spark.backend_payment.domain.exception.IdempotencyKeyConflictException;
import com.spark.backend_payment.domain.model.PaymentRefund;
import com.spark.backend_payment.domain.model.RefundStatus;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class PaymentRefundPersistenceAdapter implements PaymentRefundRepositoryPort {

	// MySQL: UNIQUE(idempotency_key) 인덱스명. provider_refund_id 등과 구분한다.
	private static final String IDEMPOTENCY_KEY_INDEX = "idempotency_key";

	private final PaymentRefundJpaRepository paymentRefundJpaRepository;
	private final PaymentRefundEntityMapper paymentRefundEntityMapper;

	public PaymentRefundPersistenceAdapter(
			PaymentRefundJpaRepository paymentRefundJpaRepository,
			PaymentRefundEntityMapper paymentRefundEntityMapper) {
		this.paymentRefundJpaRepository = paymentRefundJpaRepository;
		this.paymentRefundEntityMapper = paymentRefundEntityMapper;
	}

	@Override
	@Transactional
	public void insert(PaymentRefund refund) {
		try {
			paymentRefundJpaRepository.saveAndFlush(paymentRefundEntityMapper.toEntity(refund));
		} catch (DataIntegrityViolationException exception) {
			throw translateIntegrityViolation(exception);
		}
	}

	@Override
	@Transactional
	public void update(PaymentRefund refund, RefundStatus expectedPreviousStatus) {
		Objects.requireNonNull(expectedPreviousStatus, "expectedPreviousStatus");
		try {
			int updated = paymentRefundJpaRepository.updateResultIfStatusMatches(
					refund.getRefundUuid().toString(),
					expectedPreviousStatus,
					refund.getStatus(),
					refund.getProviderRefundId(),
					refund.getFailureReason(),
					refund.getCompletedAt(),
					Instant.now());
			if (updated == 0) {
				throw new ConcurrentRefundUpdateException(
						"환불 상태가 변경되어 저장할 수 없습니다. expected="
								+ expectedPreviousStatus
								+ ", requested="
								+ refund.getStatus());
			}
		} catch (DataIntegrityViolationException exception) {
			throw translateIntegrityViolation(exception);
		}
	}

	@Override
	@Transactional(readOnly = true)
	public Optional<PaymentRefund> findByRefundUuid(UUID refundUuid) {
		return paymentRefundJpaRepository
				.findByRefundUuid(refundUuid.toString())
				.map(paymentRefundEntityMapper::toDomain);
	}

	@Override
	@Transactional
	public Optional<PaymentRefund> findByRefundUuidForUpdate(UUID refundUuid) {
		return paymentRefundJpaRepository
				.findByRefundUuidForUpdate(refundUuid.toString())
				.map(paymentRefundEntityMapper::toDomain);
	}

	@Override
	@Transactional(readOnly = true)
	public Optional<PaymentRefund> findByIdempotencyKey(String idempotencyKey) {
		return paymentRefundJpaRepository
				.findByIdempotencyKey(idempotencyKey)
				.map(paymentRefundEntityMapper::toDomain);
	}

	@Override
	@Transactional(readOnly = true)
	public Optional<PaymentRefund> findByProviderRefundId(String providerRefundId) {
		return paymentRefundJpaRepository
				.findByProviderRefundId(providerRefundId)
				.map(paymentRefundEntityMapper::toDomain);
	}

	@Override
	@Transactional(readOnly = true)
	public List<PaymentRefund> findByPaymentUuid(UUID paymentUuid) {
		return paymentRefundJpaRepository.findByPaymentUuid(paymentUuid.toString()).stream()
				.map(paymentRefundEntityMapper::toDomain)
				.toList();
	}

	private static RuntimeException translateIntegrityViolation(
			DataIntegrityViolationException exception) {
		if (MysqlDuplicateKeySupport.isViolationOf(exception, IDEMPOTENCY_KEY_INDEX)) {
			return new IdempotencyKeyConflictException("환불 저장 중 멱등 키 유일성 제약을 위반했습니다.");
		}
		return exception;
	}
}
