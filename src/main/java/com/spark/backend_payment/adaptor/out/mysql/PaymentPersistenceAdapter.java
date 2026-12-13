package com.spark.backend_payment.adaptor.out.mysql;

import com.spark.backend_payment.adaptor.out.mysql.mapper.PaymentEntityMapper;
import com.spark.backend_payment.adaptor.out.mysql.repository.PaymentJpaRepository;
import com.spark.backend_payment.adaptor.out.mysql.repository.PaymentStatusLogJpaRepository;
import com.spark.backend_payment.application.port.out.PaymentLoad;
import com.spark.backend_payment.application.port.out.PaymentRepositoryPort;
import com.spark.backend_payment.domain.exception.ActivePaymentExistsException;
import com.spark.backend_payment.domain.exception.ConcurrentPaymentUpdateException;
import com.spark.backend_payment.domain.exception.IdempotencyKeyConflictException;
import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentStatus;
import com.spark.backend_payment.domain.model.PaymentStatusChange;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class PaymentPersistenceAdapter implements PaymentRepositoryPort {

	// MySQL: UNIQUE(idempotency_key) 인덱스명. 다른 UNIQUE와 구분한다.
	private static final String IDEMPOTENCY_KEY_INDEX = "idempotency_key";
	private static final String ACTIVE_TRADE_INDEX = "uk_payment_active_trade";

	private final PaymentJpaRepository paymentJpaRepository;
	private final PaymentStatusLogJpaRepository paymentStatusLogJpaRepository;
	private final PaymentEntityMapper paymentEntityMapper;

	public PaymentPersistenceAdapter(
			PaymentJpaRepository paymentJpaRepository,
			PaymentStatusLogJpaRepository paymentStatusLogJpaRepository,
			PaymentEntityMapper paymentEntityMapper) {
		this.paymentJpaRepository = paymentJpaRepository;
		this.paymentStatusLogJpaRepository = paymentStatusLogJpaRepository;
		this.paymentEntityMapper = paymentEntityMapper;
	}

	@Override
	@Transactional
	public void insert(Payment payment, PaymentStatusChange statusChange) {
		if (statusChange.previousStatus() != null) {
			throw new IllegalArgumentException("신규 결제 저장은 previousStatus가 null이어야 합니다.");
		}
		if (payment.getStatus() != statusChange.currentStatus()) {
			throw new IllegalArgumentException("결제 상태와 이력의 currentStatus가 일치해야 합니다.");
		}
		try {
			paymentJpaRepository.saveAndFlush(paymentEntityMapper.toEntity(payment));
			paymentStatusLogJpaRepository.saveAndFlush(
					paymentEntityMapper.toStatusLogEntity(payment.getPaymentUuid(), statusChange));
		} catch (DataIntegrityViolationException exception) {
			throw translateIntegrityViolation(exception);
		}
	}

	@Override
	@Transactional
	public void update(Payment payment, PaymentStatusChange statusChange) {
		PaymentStatus expectedStatus = Objects.requireNonNull(
				statusChange.previousStatus(), "상태 갱신은 previousStatus가 필요합니다.");
		if (payment.getStatus() != statusChange.currentStatus()) {
			throw new IllegalArgumentException("결제 상태와 이력의 currentStatus가 일치해야 합니다.");
		}

		try {
			int updated = paymentJpaRepository.updateResultIfStatusMatches(
					payment.getPaymentUuid().toString(),
					expectedStatus,
					payment.getStatus(),
					payment.getProviderSessionId(),
					payment.getProviderIntentId(),
					payment.getProviderChargeId(),
					payment.getApprovedAt(),
					payment.getFailedAt(),
					payment.getCanceledAt(),
					payment.getFailureCode(),
					payment.getFailureReason(),
					Instant.now());
			if (updated == 0) {
				throw new ConcurrentPaymentUpdateException(
						"결제 상태가 변경되어 저장할 수 없습니다. expected="
								+ expectedStatus
								+ ", requested="
								+ payment.getStatus());
			}
			paymentStatusLogJpaRepository.saveAndFlush(
					paymentEntityMapper.toStatusLogEntity(payment.getPaymentUuid(), statusChange));
		} catch (DataIntegrityViolationException exception) {
			throw translateIntegrityViolation(exception);
		}
	}

	@Override
	@Transactional(readOnly = true)
	public Optional<Payment> findByPaymentUuid(UUID paymentUuid) {
		return paymentJpaRepository
				.findByPaymentUuid(paymentUuid.toString())
				.map(paymentEntityMapper::toDomain);
	}

	@Override
	@Transactional(readOnly = true)
	public Optional<PaymentLoad> findPaymentLoadByPaymentUuid(UUID paymentUuid) {
		return paymentJpaRepository
				.findByPaymentUuid(paymentUuid.toString())
				.map(entity -> new PaymentLoad(paymentEntityMapper.toDomain(entity), entity.getCreatedAt()));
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
	public Optional<Payment> findByProviderSessionId(String providerSessionId) {
		return paymentJpaRepository
				.findByProviderSessionId(providerSessionId)
				.map(paymentEntityMapper::toDomain);
	}

	@Override
	@Transactional
	public Optional<Payment> findByProviderSessionIdForUpdate(String providerSessionId) {
		return paymentJpaRepository
				.findByProviderSessionIdForUpdate(providerSessionId)
				.map(paymentEntityMapper::toDomain);
	}

	@Override
	@Transactional(readOnly = true)
	public List<Payment> findByTradeUuid(UUID tradeUuid) {
		return paymentJpaRepository.findByTradeUuid(tradeUuid.toString()).stream()
				.map(paymentEntityMapper::toDomain)
				.toList();
	}

	private static RuntimeException translateIntegrityViolation(
			DataIntegrityViolationException exception) {
		if (MysqlDuplicateKeySupport.isViolationOf(exception, IDEMPOTENCY_KEY_INDEX)) {
			return new IdempotencyKeyConflictException("결제 저장 중 멱등 키 유일성 제약을 위반했습니다.");
		}
		if (MysqlDuplicateKeySupport.isViolationOf(exception, ACTIVE_TRADE_INDEX)) {
			return new ActivePaymentExistsException("이미 진행 중이거나 완료된 결제가 있습니다.");
		}
		return exception;
	}
}
