package com.spark.backend_payment.adaptor.out.mysql.repository;

import com.spark.backend_payment.adaptor.out.mysql.entity.PaymentWebhookEntity;
import com.spark.backend_payment.domain.model.PaymentWebhookStatus;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentWebhookJpaRepository extends JpaRepository<PaymentWebhookEntity, String> {

	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select w from PaymentWebhookEntity w where w.providerEventId = :providerEventId")
	Optional<PaymentWebhookEntity> findByProviderEventIdForUpdate(
			@Param("providerEventId") String providerEventId);

	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query(
			"""
			update PaymentWebhookEntity w
			set w.status = :processedStatus,
				w.paymentUuid = coalesce(:paymentUuid, w.paymentUuid),
				w.processedAt = :processedAt,
				w.errorMessage = null
			where w.providerEventId = :providerEventId
				and w.status in :reprocessableStatuses
			""")
	int markProcessedIfReprocessable(
			@Param("providerEventId") String providerEventId,
			@Param("paymentUuid") String paymentUuid,
			@Param("processedAt") Instant processedAt,
			@Param("processedStatus") PaymentWebhookStatus processedStatus,
			@Param("reprocessableStatuses") java.util.Collection<PaymentWebhookStatus> reprocessableStatuses);

	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query(
			"""
			update PaymentWebhookEntity w
			set w.status = :failedStatus,
				w.paymentUuid = coalesce(:paymentUuid, w.paymentUuid),
				w.errorMessage = :errorMessage,
				w.processedAt = :processedAt
			where w.providerEventId = :providerEventId
				and w.status <> :processedStatus
			""")
	int markFailedUnlessProcessed(
			@Param("providerEventId") String providerEventId,
			@Param("paymentUuid") String paymentUuid,
			@Param("errorMessage") String errorMessage,
			@Param("processedAt") Instant processedAt,
			@Param("failedStatus") PaymentWebhookStatus failedStatus,
			@Param("processedStatus") PaymentWebhookStatus processedStatus);
}
