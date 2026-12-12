package com.spark.backend_payment.application.port.out.outbox;

import com.spark.backend_payment.domain.model.OutboxEvent;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface OutboxEventRepositoryPort {

	void insert(OutboxEvent event);

	Optional<ClaimedOutboxEvent> claimNext(String claimedBy, Instant now, Duration lease);

	boolean markPublished(UUID eventId, UUID claimToken, Instant now);

	boolean markPublishFailed(UUID eventId, UUID claimToken, Instant now, String errorMessage);

	int reopenFailed(UUID eventId);
}
