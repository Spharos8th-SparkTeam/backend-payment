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

@Component
@RequiredArgsConstructor
public class PaymentRefundPersistenceAdapter implements PaymentRefundRepositoryPort {

	private final PaymentRefundJpaRepository paymentRefundJpaRepository;
	private final PaymentRefundEntityMapper paymentRefundEntityMapper;

	@Override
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
			throw new IdempotencyKeyConflictException("환불 저장 중 유일성 제약을 위반했습니다.");
		}
	}

	@Override
	public Optional<PaymentRefund> findByRefundUuid(UUID refundUuid) {
		return paymentRefundJpaRepository
				.findByRefundUuid(refundUuid.toString())
				.map(paymentRefundEntityMapper::toDomain);
	}

	@Override
	public Optional<PaymentRefund> findByIdempotencyKey(String idempotencyKey) {
		return paymentRefundJpaRepository
				.findByIdempotencyKey(idempotencyKey)
				.map(paymentRefundEntityMapper::toDomain);
	}

	@Override
	public List<PaymentRefund> findByPaymentUuid(UUID paymentUuid) {
		return paymentRefundJpaRepository.findByPaymentUuid(paymentUuid.toString()).stream()
				.map(paymentRefundEntityMapper::toDomain)
				.toList();
	}
}
