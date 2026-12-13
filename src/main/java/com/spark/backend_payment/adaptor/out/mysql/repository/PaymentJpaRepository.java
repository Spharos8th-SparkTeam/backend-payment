package com.spark.backend_payment.adaptor.out.mysql.repository;

import com.spark.backend_payment.adaptor.out.mysql.entity.PaymentEntity;
import com.spark.backend_payment.domain.model.PaymentStatus;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentJpaRepository extends JpaRepository<PaymentEntity, Long> {

	Optional<PaymentEntity> findByPaymentUuid(String paymentUuid);

	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select p from PaymentEntity p where p.paymentUuid = :paymentUuid")
	Optional<PaymentEntity> findByPaymentUuidForUpdate(@Param("paymentUuid") String paymentUuid);

	Optional<PaymentEntity> findByIdempotencyKey(String idempotencyKey);

	Optional<PaymentEntity> findByProviderSessionId(String providerSessionId);

	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select p from PaymentEntity p where p.providerSessionId = :providerSessionId")
	Optional<PaymentEntity> findByProviderSessionIdForUpdate(
			@Param("providerSessionId") String providerSessionId);

	List<PaymentEntity> findByTradeUuid(String tradeUuid);

	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query(
			"""
			update PaymentEntity p
			set p.status = :status,
				p.providerSessionId = :providerSessionId,
				p.providerIntentId = :providerIntentId,
				p.providerChargeId = :providerChargeId,
				p.approvedAt = :approvedAt,
				p.failedAt = :failedAt,
				p.canceledAt = :canceledAt,
				p.failureCode = :failureCode,
				p.failureReason = :failureReason,
				p.version = p.version + 1,
				p.updatedAt = :updatedAt
			where p.paymentUuid = :paymentUuid
				and p.status = :expectedStatus
			""")
	int updateResultIfStatusMatches(
			@Param("paymentUuid") String paymentUuid,
			@Param("expectedStatus") PaymentStatus expectedStatus,
			@Param("status") PaymentStatus status,
			@Param("providerSessionId") String providerSessionId,
			@Param("providerIntentId") String providerIntentId,
			@Param("providerChargeId") String providerChargeId,
			@Param("approvedAt") Instant approvedAt,
			@Param("failedAt") Instant failedAt,
			@Param("canceledAt") Instant canceledAt,
			@Param("failureCode") String failureCode,
			@Param("failureReason") String failureReason,
			@Param("updatedAt") Instant updatedAt);
}
