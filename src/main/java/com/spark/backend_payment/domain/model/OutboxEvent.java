package com.spark.backend_payment.domain.model;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

public final class OutboxEvent {

	public static final String AGGREGATE_TYPE_PAYMENT = "PAYMENT";
	public static final String EVENT_PAYMENT_SUCCEEDED = "PAYMENT_SUCCEEDED";
	public static final String EVENT_PAYMENT_REFUNDED = "PAYMENT_REFUNDED";
	public static final int MAX_RETRY_COUNT = 10;

	private final UUID eventId;
	private final String aggregateType;
	private final UUID aggregateUuid;
	private final UUID partitionKey;
	private final String eventType;
	private final String dedupeKey;
	private final String payload;
	private final Instant occurredAt;
	private final OutboxEventStatus status;
	private final int retryCount;

	private OutboxEvent(
			UUID eventId,
			String aggregateType,
			UUID aggregateUuid,
			UUID partitionKey,
			String eventType,
			String dedupeKey,
			String payload,
			Instant occurredAt,
			OutboxEventStatus status,
			int retryCount) {
		this.eventId = eventId;
		this.aggregateType = aggregateType;
		this.aggregateUuid = aggregateUuid;
		this.partitionKey = partitionKey;
		this.eventType = eventType;
		this.dedupeKey = dedupeKey;
		this.payload = payload;
		this.occurredAt = occurredAt;
		this.status = status;
		this.retryCount = retryCount;
	}

	public static OutboxEvent pendingPaymentEvent(
			UUID eventId,
			UUID paymentUuid,
			UUID tradeUuid,
			String eventType,
			String dedupeKey,
			String payload,
			Instant occurredAt) {
		Objects.requireNonNull(eventId, "eventId");
		Objects.requireNonNull(paymentUuid, "paymentUuid");
		Objects.requireNonNull(tradeUuid, "tradeUuid");
		Objects.requireNonNull(eventType, "eventType");
		Objects.requireNonNull(dedupeKey, "dedupeKey");
		Objects.requireNonNull(payload, "payload");
		Objects.requireNonNull(occurredAt, "occurredAt");
		return new OutboxEvent(
				eventId,
				AGGREGATE_TYPE_PAYMENT,
				paymentUuid,
				tradeUuid,
				eventType,
				dedupeKey,
				payload,
				occurredAt,
				OutboxEventStatus.PENDING,
				0);
	}

	public static String succeededDedupeKey(UUID paymentUuid) {
		return EVENT_PAYMENT_SUCCEEDED + ":" + paymentUuid;
	}

	public static String refundedDedupeKey(UUID refundUuid) {
		return EVENT_PAYMENT_REFUNDED + ":" + refundUuid;
	}

	public UUID getEventId() {
		return eventId;
	}

	public String getAggregateType() {
		return aggregateType;
	}

	public UUID getAggregateUuid() {
		return aggregateUuid;
	}

	public UUID getPartitionKey() {
		return partitionKey;
	}

	public String getEventType() {
		return eventType;
	}

	public String getDedupeKey() {
		return dedupeKey;
	}

	public String getPayload() {
		return payload;
	}

	public Instant getOccurredAt() {
		return occurredAt;
	}

	public OutboxEventStatus getStatus() {
		return status;
	}

	public int getRetryCount() {
		return retryCount;
	}
}
