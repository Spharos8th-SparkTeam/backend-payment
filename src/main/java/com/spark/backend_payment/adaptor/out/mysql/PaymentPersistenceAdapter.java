package com.spark.backend_payment.adaptor.out.mysql;

import com.spark.backend_payment.adaptor.out.mysql.entity.PaymentEntity;
import com.spark.backend_payment.adaptor.out.mysql.mapper.PaymentEntityMapper;
import com.spark.backend_payment.adaptor.out.mysql.repository.PaymentJpaRepository;
import com.spark.backend_payment.adaptor.out.mysql.repository.PaymentStatusLogJpaRepository;
import com.spark.backend_payment.application.port.out.PaymentRepositoryPort;
import com.spark.backend_payment.domain.exception.IdempotencyKeyConflictException;
import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentStatusChange;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
public class PaymentPersistenceAdapter implements PaymentRepositoryPort {

	// MySQL: UNIQUE(idempotency_key) 인덱스명. 추정으로 다른 UNIQUE를 멱등 충돌로 바꾸지 않는다.
	private static final String IDEMPOTENCY_KEY_INDEX = "idempotency_key";

	private final PaymentJpaRepository paymentJpaRepository;
	private final PaymentStatusLogJpaRepository paymentStatusLogJpaRepository;
	private final PaymentEntityMapper paymentEntityMapper;

	@Override
	@Transactional
	public void save(Payment payment) {
		persist(payment, null);
	}

	@Override
	@Transactional
	public void save(Payment payment, PaymentStatusChange statusChange) {
		persist(payment, statusChange);
	}

	@Override
	@Transactional(readOnly = true)
	public Optional<Payment> findByPaymentUuid(UUID paymentUuid) {
		return paymentJpaRepository
				.findByPaymentUuid(paymentUuid.toString())
				.map(paymentEntityMapper::toDomain);
	}

	@Override
	@Transactional
	public Optional<Payment> findByPaymentUuidForUpdate(UUID paymentUuid) {
		return paymentJpaRepository
				.findByPaymentUuidForUpdate(paymentUuid.toString())
				.map(paymentEntityMapper::toDomain);
	}

	@Override
	@Transactional(readOnly = true)
	public Optional<Payment> findByIdempotencyKey(String idempotencyKey) {
		return paymentJpaRepository
				.findByIdempotencyKey(idempotencyKey)
				.map(paymentEntityMapper::toDomain);
	}

	@Override
	@Transactional(readOnly = true)
	public List<Payment> findByTradeUuid(UUID tradeUuid) {
		return paymentJpaRepository.findByTradeUuid(tradeUuid.toString()).stream()
				.map(paymentEntityMapper::toDomain)
				.toList();
	}

	private void persist(Payment payment, PaymentStatusChange statusChange) {
		try {
			PaymentEntity entity = paymentJpaRepository
					.findByPaymentUuid(payment.getPaymentUuid().toString())
					.map(existing -> {
						paymentEntityMapper.updatePaymentResult(existing, payment);
						return existing;
					})
					.orElseGet(() -> paymentEntityMapper.toEntity(payment));
			paymentJpaRepository.saveAndFlush(entity);

			if (statusChange != null) {
				paymentStatusLogJpaRepository.saveAndFlush(
						paymentEntityMapper.toStatusLogEntity(payment.getPaymentUuid(), statusChange));
			}
		} catch (DataIntegrityViolationException exception) {
			if (isIdempotencyKeyConstraintViolation(exception)) {
				throw new IdempotencyKeyConflictException("결제 저장 중 멱등 키 유일성 제약을 위반했습니다.");
			}
			throw exception;
		}
	}

	private static boolean isIdempotencyKeyConstraintViolation(DataIntegrityViolationException exception) {
		Throwable cause = exception.getMostSpecificCause();
		String message = cause.getMessage();
		if (message == null) {
			return false;
		}
		// 예: Duplicate entry '...' for key 'payment.idempotency_key'
		return message.contains(IDEMPOTENCY_KEY_INDEX);
	}
}
