package com.spark.backend_payment.application.port.out;

import com.spark.backend_payment.domain.model.PaymentRefund;
import com.spark.backend_payment.domain.model.RefundStatus;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 환불 영속성 Port.
 *
 * <p>Application 트랜잭션 계약: 기존 환불 상태 전이 시 조회(필요 시 {@link #findByRefundUuidForUpdate}) →
 * 도메인 전이 직전 상태를 기억 → 도메인 전이 → {@link #update} 를 동일 트랜잭션에서 수행한다. {@link #update} 는
 * {@code expectedPreviousStatus} 기준 상태 CAS로 저장 시점의 동시 덮어쓰기를 거부한다.
 */
public interface PaymentRefundRepositoryPort {

	/** 신규 환불을 저장한다. */
	void insert(PaymentRefund refund);

	/**
	 * 기대 상태와 DB status 가 일치할 때만 환불 결과를 반영한다. CAS 실패 시 환불 행은 변경되지 않는다.
	 *
	 * @param expectedPreviousStatus 도메인 상태 전이를 결정하기 직전의 상태
	 */
	void update(PaymentRefund refund, RefundStatus expectedPreviousStatus);

	Optional<PaymentRefund> findByRefundUuid(UUID refundUuid);

	Optional<PaymentRefund> findByRefundUuidForUpdate(UUID refundUuid);

	Optional<PaymentRefund> findByIdempotencyKey(String idempotencyKey);

	Optional<PaymentRefund> findByProviderRefundId(String providerRefundId);

	List<PaymentRefund> findByPaymentUuid(UUID paymentUuid);
}
