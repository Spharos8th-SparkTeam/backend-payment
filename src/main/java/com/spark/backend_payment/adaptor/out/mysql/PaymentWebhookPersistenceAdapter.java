package com.spark.backend_payment.adaptor.out.mysql;

import com.spark.backend_payment.adaptor.out.mysql.entity.PaymentWebhookEntity;
import com.spark.backend_payment.adaptor.out.mysql.repository.PaymentWebhookJpaRepository;
import com.spark.backend_payment.application.port.out.PaymentWebhookRepositoryPort;
import com.spark.backend_payment.domain.model.PaymentWebhookStatus;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class PaymentWebhookPersistenceAdapter implements PaymentWebhookRepositoryPort {

	private static final EnumSet<PaymentWebhookStatus> REPROCESSABLE =
			EnumSet.of(PaymentWebhookStatus.RECEIVED, PaymentWebhookStatus.FAILED);

	private final PaymentWebhookJpaRepository paymentWebhookJpaRepository;

	public PaymentWebhookPersistenceAdapter(PaymentWebhookJpaRepository paymentWebhookJpaRepository) {
		this.paymentWebhookJpaRepository = paymentWebhookJpaRepository;
	}

	@Override
	@Transactional
	public ClaimResult tryInsertReceived(String providerEventId, UUID paymentUuid, String eventType) {
		try {
			paymentWebhookJpaRepository.saveAndFlush(
					new PaymentWebhookEntity(
							providerEventId,
							paymentUuid == null ? null : paymentUuid.toString(),
							eventType,
							PaymentWebhookStatus.RECEIVED,
							null,
							Instant.now(),
							null));
			return ClaimResult.CLAIMED;
		} catch (DataIntegrityViolationException duplicate) {
			PaymentWebhookEntity existing = paymentWebhookJpaRepository
					.findById(providerEventId)
					.orElseThrow(() -> duplicate);
			return switch (existing.getStatus()) {
				case PROCESSED -> ClaimResult.ALREADY_PROCESSED;
				case FAILED -> ClaimResult.EXISTS_FAILED;
				case RECEIVED -> ClaimResult.EXISTS_RECEIVED;
			};
		}
	}

	@Override
	@Transactional
	public Optional<WebhookRecord> findByProviderEventIdForUpdate(String providerEventId) {
		return paymentWebhookJpaRepository
				.findByProviderEventIdForUpdate(providerEventId)
				.map(this::toRecord);
	}

	@Override
	@Transactional
	public boolean markProcessed(String providerEventId, UUID paymentUuid, Instant processedAt) {
		int updated = paymentWebhookJpaRepository.markProcessedIfReprocessable(
				providerEventId,
				paymentUuid == null ? null : paymentUuid.toString(),
				processedAt,
				PaymentWebhookStatus.PROCESSED,
				REPROCESSABLE);
		return updated > 0;
	}

	@Override
	@Transactional
	public boolean markFailed(
			String providerEventId, UUID paymentUuid, String errorMessage, Instant processedAt) {
		String truncated = truncate(errorMessage, 500);
		int updated = paymentWebhookJpaRepository.markFailedUnlessProcessed(
				providerEventId,
				paymentUuid == null ? null : paymentUuid.toString(),
				truncated,
				processedAt,
				PaymentWebhookStatus.FAILED,
				PaymentWebhookStatus.PROCESSED);
		return updated > 0;
	}

	private WebhookRecord toRecord(PaymentWebhookEntity entity) {
		UUID paymentUuid = null;
		if (entity.getPaymentUuid() != null && !entity.getPaymentUuid().isBlank()) {
			paymentUuid = UUID.fromString(entity.getPaymentUuid());
		}
		return new WebhookRecord(
				entity.getProviderEventId(),
				paymentUuid,
				entity.getEventType(),
				entity.getStatus(),
				entity.getErrorMessage(),
				entity.getReceivedAt(),
				entity.getProcessedAt());
	}

	private static String truncate(String value, int maxLength) {
		if (value == null) {
			return null;
		}
		if (value.codePointCount(0, value.length()) <= maxLength) {
			return value;
		}
		return value.substring(0, value.offsetByCodePoints(0, maxLength));
	}
}
