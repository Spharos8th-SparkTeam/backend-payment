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

@Component
@RequiredArgsConstructor
public class PaymentPersistenceAdapter implements PaymentRepositoryPort {

	private final PaymentJpaRepository paymentJpaRepository;
	private final PaymentStatusLogJpaRepository paymentStatusLogJpaRepository;
	private final PaymentEntityMapper paymentEntityMapper;

	@Override
	public void save(Payment payment) {
		persist(payment, null);
	}

	@Override
	public void save(Payment payment, PaymentStatusChange statusChange) {
		persist(payment, statusChange);
	}

	@Override
	public Optional<Payment> findByPaymentUuid(UUID paymentUuid) {
		return paymentJpaRepository
				.findByPaymentUuid(paymentUuid.toString())
				.map(paymentEntityMapper::toDomain);
	}

	@Override
	public Optional<Payment> findByPaymentUuidForUpdate(UUID paymentUuid) {
		return paymentJpaRepository
				.findByPaymentUuidForUpdate(paymentUuid.toString())
				.map(paymentEntityMapper::toDomain);
	}

	@Override
	public Optional<Payment> findByIdempotencyKey(String idempotencyKey) {
		return paymentJpaRepository
				.findByIdempotencyKey(idempotencyKey)
				.map(paymentEntityMapper::toDomain);
	}

	@Override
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
			throw new IdempotencyKeyConflictException("결제 저장 중 유일성 제약을 위반했습니다.");
		}
	}
}
