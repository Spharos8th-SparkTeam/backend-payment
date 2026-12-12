package com.spark.backend_payment.adaptor.out.mysql.entity;

import com.spark.backend_payment.domain.model.OutboxEventStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Getter
@Entity
@Table(name = "outbox_event")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class OutboxEventEntity {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@Column(name = "event_id", nullable = false, unique = true, length = 36, columnDefinition = "char(36)")
	private String eventId;

	@Column(name = "aggregate_type", nullable = false, length = 40)
	private String aggregateType;

	@Column(name = "aggregate_uuid", nullable = false, length = 36, columnDefinition = "char(36)")
	private String aggregateUuid;

	@Column(name = "partition_key", nullable = false, length = 36, columnDefinition = "char(36)")
	private String partitionKey;

	@Column(name = "event_type", nullable = false, length = 80)
	private String eventType;

	@Column(name = "dedupe_key", nullable = false, unique = true, length = 120)
	private String dedupeKey;

	@JdbcTypeCode(SqlTypes.JSON)
	@Column(name = "payload", nullable = false, columnDefinition = "json")
	private String payload;

	@Column(name = "occurred_at", nullable = false)
	private Instant occurredAt;

	@Column(name = "published_at")
	private Instant publishedAt;

	@Enumerated(EnumType.STRING)
	@Column(name = "status", nullable = false, length = 20)
	private OutboxEventStatus status;

	@Column(name = "retry_count", nullable = false)
	private int retryCount;

	@Column(name = "next_retry_at")
	private Instant nextRetryAt;

	@Column(name = "last_error", length = 500)
	private String lastError;

	@Column(name = "claimed_by", length = 64)
	private String claimedBy;

	@Column(name = "claim_token", length = 36, columnDefinition = "char(36)")
	private String claimToken;

	@Column(name = "claimed_until")
	private Instant claimedUntil;

	public OutboxEventEntity(
			String eventId,
			String aggregateType,
			String aggregateUuid,
			String partitionKey,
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

	public void claim(String claimedBy, String claimToken, Instant claimedUntil, int retryCount) {
		this.status = OutboxEventStatus.PUBLISHING;
		this.claimedBy = claimedBy;
		this.claimToken = claimToken;
		this.claimedUntil = claimedUntil;
		this.retryCount = retryCount;
		this.nextRetryAt = null;
		this.publishedAt = null;
	}

	public void markPublished(Instant publishedAt) {
		this.status = OutboxEventStatus.PUBLISHED;
		this.publishedAt = publishedAt;
		clearClaim();
	}

	public void markRetry(int retryCount, Instant nextRetryAt, String lastError) {
		this.status = OutboxEventStatus.PENDING;
		this.retryCount = retryCount;
		this.nextRetryAt = nextRetryAt;
		this.lastError = lastError;
		this.publishedAt = null;
		clearClaim();
	}

	public void markFailed(int retryCount, String lastError) {
		this.status = OutboxEventStatus.FAILED;
		this.retryCount = retryCount;
		this.nextRetryAt = null;
		this.lastError = lastError;
		this.publishedAt = null;
		clearClaim();
	}

	public void reopen() {
		this.status = OutboxEventStatus.PENDING;
		this.retryCount = 0;
		this.nextRetryAt = null;
		this.lastError = null;
		this.publishedAt = null;
		clearClaim();
	}

	private void clearClaim() {
		this.claimedBy = null;
		this.claimToken = null;
		this.claimedUntil = null;
	}
}
