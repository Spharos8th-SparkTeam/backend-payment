package com.spark.backend_payment.application.port.out;

import com.spark.backend_payment.domain.model.PaymentWebhookStatus;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface PaymentWebhookRepositoryPort {

	enum ClaimResult {
		CLAIMED,
		ALREADY_PROCESSED,
		EXISTS_RECEIVED,
		EXISTS_FAILED
	}

	ClaimResult tryInsertReceived(String providerEventId, UUID paymentUuid, String eventType);

	Optional<WebhookRecord> findByProviderEventIdForUpdate(String providerEventId);

	/** RECEIVED 또는 FAILED 만 PROCESSED 로 바꾼다. PROCESSED 덮어쓰기는 거부(0행). */
	boolean markProcessed(String providerEventId, UUID paymentUuid, Instant processedAt);

	/** PROCESSED 가 아닐 때만 FAILED 로 바꾼다. PROCESSED 덮어쓰기는 거부(0행). */
	boolean markFailed(String providerEventId, UUID paymentUuid, String errorMessage, Instant processedAt);

	record WebhookRecord(
			String providerEventId,
			UUID paymentUuid,
			String eventType,
			PaymentWebhookStatus status,
			String errorMessage,
			Instant receivedAt,
			Instant processedAt) {}
}
