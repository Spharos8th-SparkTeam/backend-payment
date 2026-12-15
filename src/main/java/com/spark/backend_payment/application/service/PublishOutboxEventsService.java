package com.spark.backend_payment.application.service;

import com.spark.backend_payment.application.port.in.outbox.PublishOutboxEventsUseCase;
import com.spark.backend_payment.application.port.out.event.PaymentEventPublishResult;
import com.spark.backend_payment.application.port.out.event.PaymentEventPublisherPort;
import com.spark.backend_payment.application.port.out.outbox.ClaimedOutboxEvent;
import com.spark.backend_payment.application.port.out.outbox.OutboxEventRepositoryPort;
import com.spark.backend_payment.config.PaymentEventProperties;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class PublishOutboxEventsService implements PublishOutboxEventsUseCase {

	static final int MAX_EVENTS_PER_RUN = 50;

	private final OutboxEventRepositoryPort outboxEventRepositoryPort;
	private final PaymentEventPublisherPort paymentEventPublisherPort;
	private final PaymentEventProperties paymentEventProperties;
	private final String claimedBy;

	public PublishOutboxEventsService(
			OutboxEventRepositoryPort outboxEventRepositoryPort,
			PaymentEventPublisherPort paymentEventPublisherPort,
			PaymentEventProperties paymentEventProperties) {
		this.outboxEventRepositoryPort = outboxEventRepositoryPort;
		this.paymentEventPublisherPort = paymentEventPublisherPort;
		this.paymentEventProperties = paymentEventProperties;
		this.claimedBy = UUID.randomUUID().toString();
	}

	@Override
	public int publishAvailableEvents() {
		int processed = 0;
		Set<UUID> processedEventIds = new HashSet<>();
		while (processed < MAX_EVENTS_PER_RUN) {
			Optional<ClaimedOutboxEvent> claimed = outboxEventRepositoryPort.claimNext(
					claimedBy,
					Instant.now(),
					Duration.ofSeconds(paymentEventProperties.getLeaseSeconds()));
			if (claimed.isEmpty()) {
				break;
			}
			ClaimedOutboxEvent event = claimed.get();
			if (!processedEventIds.add(event.eventId())) {
				break;
			}
			processed++;
			if (!event.publishRequired()) {
				continue;
			}
			PaymentEventPublishResult result =
					paymentEventPublisherPort.publish(event.partitionKey(), event.payload());
			Instant finishedAt = Instant.now();
			if (result.acknowledged()) {
				outboxEventRepositoryPort.markPublished(event.eventId(), event.claimToken(), finishedAt);
			} else {
				outboxEventRepositoryPort.markPublishFailed(
						event.eventId(), event.claimToken(), finishedAt, result.failureMessage());
			}
		}
		return processed;
	}
}
