package com.spark.backend_payment.adaptor.out.mysql;

import com.spark.backend_payment.adaptor.out.mysql.entity.PaymentRefundEntity;
import com.spark.backend_payment.adaptor.out.mysql.mapper.PaymentRefundEntityMapper;
import com.spark.backend_payment.adaptor.out.mysql.repository.PaymentRefundJpaRepository;
import com.spark.backend_payment.application.port.out.PaymentRefundRepositoryPort;
import com.spark.backend_payment.domain.exception.IdempotencyKeyConflictException;
import com.spark.backend_payment.domain.model.PaymentRefund;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
public class PaymentRefundPersistenceAdapter implements PaymentRefundRepositoryPort {

	// MySQL: UNIQUE(idempotency_key) 인덱스명. provider_refund_id 등과 구분한다.
	private static final String IDEMPOTENCY_KEY_INDEX = "idempotency_key";

	private final PaymentRefundJpaRepository paymentRefundJpaRepository;
	private final PaymentRefundEntityMapper paymentRefundEntityMapper;

	@Override
	@Transactional
	public void save(PaymentRefund refund) {
		try {
			PaymentRefundEntity entity = paymentRefundJpaRepository
					.findByRefundUuid(refund.getRefundUuid().toString())
					.map(existing -> {
						paymentRefundEntityMapper.updateRefundResult(existing, refund);
						return existing;
					})
					.orElseGet(() -> paymentRefundEntityMapper.toEntity(refund));
			paymentRefundJpaRepository.saveAndFlush(entity);
		} catch (DataIntegrityViolationException exception) {
			if (isIdempotencyKeyConstraintViolation(exception)) {
				throw new IdempotencyKeyConflictException("환불 저장 중 멱등 키 유일성 제약을 위반했습니다.");
			}
			throw exception;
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
	@Transactional(readOnly = true)
	public Optional<PaymentRefund> findByIdempotencyKey(String idempotencyKey) {
		return paymentRefundJpaRepository
				.findByIdempotencyKey(idempotencyKey)
				.map(paymentRefundEntityMapper::toDomain);
	}

	@Override
	@Transactional(readOnly = true)
	public List<PaymentRefund> findByPaymentUuid(UUID paymentUuid) {
		return paymentRefundJpaRepository.findByPaymentUuid(paymentUuid.toString()).stream()
				.map(paymentRefundEntityMapper::toDomain)
				.toList();
	}

	private static boolean isIdempotencyKeyConstraintViolation(DataIntegrityViolationException exception) {
		Throwable cause = exception.getMostSpecificCause();
		String message = cause.getMessage();
		if (message == null) {
			return false;
		}
		return message.contains(IDEMPOTENCY_KEY_INDEX);
	}
}
