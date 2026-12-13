package com.spark.backend_payment.adaptor.out.mysql.repository;

import com.spark.backend_payment.adaptor.out.mysql.entity.PaymentRefundEntity;
import com.spark.backend_payment.domain.model.RefundStatus;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentRefundJpaRepository extends JpaRepository<PaymentRefundEntity, Long> {

	Optional<PaymentRefundEntity> findByRefundUuid(String refundUuid);

	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select r from PaymentRefundEntity r where r.refundUuid = :refundUuid")
	Optional<PaymentRefundEntity> findByRefundUuidForUpdate(@Param("refundUuid") String refundUuid);

	Optional<PaymentRefundEntity> findByIdempotencyKey(String idempotencyKey);

	Optional<PaymentRefundEntity> findByProviderRefundId(String providerRefundId);

	List<PaymentRefundEntity> findByPaymentUuid(String paymentUuid);

	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query(
			"""
			update PaymentRefundEntity r
			set r.status = :status,
				r.providerRefundId = :providerRefundId,
				r.failureReason = :failureReason,
				r.completedAt = :completedAt,
				r.updatedAt = :updatedAt
			where r.refundUuid = :refundUuid
				and r.status = :expectedStatus
			""")
	int updateResultIfStatusMatches(
			@Param("refundUuid") String refundUuid,
			@Param("expectedStatus") RefundStatus expectedStatus,
			@Param("status") RefundStatus status,
			@Param("providerRefundId") String providerRefundId,
			@Param("failureReason") String failureReason,
			@Param("completedAt") Instant completedAt,
			@Param("updatedAt") Instant updatedAt);
}
