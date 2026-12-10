package com.spark.backend_payment.application.port.out;

import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentStatusChange;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 결제 영속성 Port.
 *
 * <p>Application 트랜잭션 계약: 기존 결제 상태 전이 시 조회(필요 시 {@link #findByPaymentUuidForUpdate}) →
 * 도메인 전이 → {@link #update} 를 동일 트랜잭션에서 수행한다. {@link #update} 는
 * {@code statusChange.previousStatus()} 기준 상태 CAS로 저장 시점의 동시 덮어쓰기를 거부한다.
 */
public interface PaymentRepositoryPort {

	/** 신규 결제와 최초 상태 이력을 한 트랜잭션으로 저장한다. {@code previousStatus} 는 null 이어야 한다. */
	void insert(Payment payment, PaymentStatusChange statusChange);

	/**
	 * 기대 상태({@code statusChange.previousStatus()})와 DB status 가 일치할 때만 결제 결과와 이력을 반영한다.
	 * CAS 실패 시 결제 행과 이력 모두 변경되지 않는다.
	 */
	void update(Payment payment, PaymentStatusChange statusChange);

	Optional<Payment> findByPaymentUuid(UUID paymentUuid);

	/** 결제 도메인과 영속 createdAt 을 함께 조회한다. 상세 조회·보존 기간 검증용. */
	Optional<PaymentLoad> findPaymentLoadByPaymentUuid(UUID paymentUuid);

	Optional<Payment> findByPaymentUuidForUpdate(UUID paymentUuid);

	Optional<Payment> findByIdempotencyKey(String idempotencyKey);

	Optional<Payment> findByProviderSessionId(String providerSessionId);

	Optional<Payment> findByProviderSessionIdForUpdate(String providerSessionId);

	List<Payment> findByTradeUuid(UUID tradeUuid);
}
