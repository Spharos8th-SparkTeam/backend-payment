package com.spark.backend_payment.adaptor.out.mysql;

import com.spark.backend_payment.adaptor.out.mysql.entity.OutboxEventEntity;
import com.spark.backend_payment.adaptor.out.mysql.mapper.OutboxEventEntityMapper;
import com.spark.backend_payment.adaptor.out.mysql.repository.OutboxEventJpaRepository;
import com.spark.backend_payment.application.port.out.outbox.ClaimedOutboxEvent;
import com.spark.backend_payment.application.port.out.outbox.OutboxEventRepositoryPort;
import com.spark.backend_payment.domain.model.OutboxEvent;
import com.spark.backend_payment.domain.model.OutboxEventStatus;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@Transactional
public class OutboxEventPersistenceAdapter implements OutboxEventRepositoryPort {

	private static final String CLAIM_SQL =
			"""
			SELECT e.id
			FROM outbox_event e
			WHERE (
			    (e.status = 'PENDING' AND (e.next_retry_at IS NULL OR e.next_retry_at <= :now))
			    OR (e.status = 'PUBLISHING' AND e.claimed_until < :now)
			)
			AND NOT EXISTS (
			    SELECT 1
			    FROM outbox_event earlier
			    WHERE earlier.partition_key = e.partition_key
			      AND earlier.id < e.id
			      AND earlier.status <> 'PUBLISHED'
			)
			AND e.event_id NOT IN (:excludedEventIds)
			ORDER BY e.id
			LIMIT 1
			FOR UPDATE SKIP LOCKED
			""";

	private static final String EMPTY_EXCLUDE_EVENT_ID = "00000000-0000-0000-0000-000000000000";

	private final OutboxEventJpaRepository outboxEventJpaRepository;
	private final OutboxEventEntityMapper outboxEventEntityMapper;
	private final EntityManager entityManager;

	public OutboxEventPersistenceAdapter(
			OutboxEventJpaRepository outboxEventJpaRepository,
			OutboxEventEntityMapper outboxEventEntityMapper,
			EntityManager entityManager) {
		this.outboxEventJpaRepository = outboxEventJpaRepository;
		this.outboxEventEntityMapper = outboxEventEntityMapper;
		this.entityManager = entityManager;
	}

	@Override
	public void insert(OutboxEvent event) {
		outboxEventJpaRepository.saveAndFlush(outboxEventEntityMapper.toEntity(event));
	}

	@Override
	public Optional<ClaimedOutboxEvent> claimNext(String claimedBy, Instant now, Duration lease) {
		return claimNext(claimedBy, now, lease, List.of());
	}

	@Override
	public Optional<ClaimedOutboxEvent> claimNext(
			String claimedBy, Instant now, Duration lease, Collection<UUID> excludedEventIds) {
		@SuppressWarnings("unchecked")
		List<Number> ids = entityManager
				.createNativeQuery(CLAIM_SQL)
				.setParameter("now", utcDateTime(now))
				.setParameter("excludedEventIds", excludedEventIdValues(excludedEventIds))
				.getResultList();
		if (ids.isEmpty()) {
			return Optional.empty();
		}

		Long id = ids.get(0).longValue();
		OutboxEventEntity entity = entityManager.find(OutboxEventEntity.class, id, LockModeType.PESSIMISTIC_WRITE);
		if (entity == null) {
			return Optional.empty();
		}

		// Native 비교가 어긋나도 Entity Lease가 남아 있으면 다시 선점하지 않는다.
		if (entity.getStatus() == OutboxEventStatus.PUBLISHING
				&& entity.getClaimedUntil() != null
				&& !entity.getClaimedUntil().isBefore(now)) {
			return Optional.empty();
		}

		boolean expiredClaim = entity.getStatus() == OutboxEventStatus.PUBLISHING
				&& entity.getClaimedUntil() != null
				&& entity.getClaimedUntil().isBefore(now);
		int nextRetryCount = expiredClaim ? entity.getRetryCount() + 1 : entity.getRetryCount();
		UUID claimToken = UUID.randomUUID();

		if (expiredClaim && nextRetryCount >= OutboxEvent.MAX_RETRY_COUNT) {
			entity.markFailed(nextRetryCount, "lease expired");
			entityManager.flush();
			return Optional.of(new ClaimedOutboxEvent(
					UUID.fromString(entity.getEventId()),
					claimToken,
					entity.getPartitionKey(),
					entity.getPayload(),
					nextRetryCount,
					false));
		}

		entity.claim(claimedBy, claimToken.toString(), now.plus(lease), nextRetryCount);
		entityManager.flush();
		return Optional.of(new ClaimedOutboxEvent(
				UUID.fromString(entity.getEventId()),
				claimToken,
				entity.getPartitionKey(),
				entity.getPayload(),
				nextRetryCount,
				true));
	}

	@Override
	public boolean markPublished(UUID eventId, UUID claimToken, Instant now) {
		entityManager.flush();
		Optional<OutboxEventEntity> managed = outboxEventJpaRepository.findByEventId(eventId.toString());
		int updated = entityManager
				.createNativeQuery(
						"""
						UPDATE outbox_event
						SET status = 'PUBLISHED',
						    published_at = :now,
						    claimed_by = NULL,
						    claim_token = NULL,
						    claimed_until = NULL
						WHERE event_id = :eventId
						  AND status = 'PUBLISHING'
						  AND claim_token = :claimToken
						  AND claimed_until IS NOT NULL
						  AND claimed_until >= :now
						""")
				.setParameter("now", utcDateTime(now))
				.setParameter("eventId", eventId.toString())
				.setParameter("claimToken", claimToken.toString())
				.executeUpdate();
		if (updated == 1) {
			managed.ifPresent(entity -> entity.markPublished(now));
			entityManager.flush();
		}
		return updated == 1;
	}

	@Override
	public boolean markPublishFailed(UUID eventId, UUID claimToken, Instant now, String errorMessage) {
		entityManager.flush();
		Optional<OutboxEventEntity> managed = outboxEventJpaRepository.findByEventId(eventId.toString());
		int updated = entityManager
				.createNativeQuery(
						"""
						UPDATE outbox_event
						SET status = CASE
						        WHEN retry_count + 1 >= :maxRetry THEN 'FAILED'
						        ELSE 'PENDING'
						    END,
						    next_retry_at = CASE
						        WHEN retry_count + 1 >= :maxRetry THEN NULL
						        ELSE TIMESTAMPADD(
						            SECOND,
						            LEAST(CAST(POWER(2, retry_count + 1) AS SIGNED), 300),
						            :now)
						    END,
						    last_error = :errorMessage,
						    published_at = NULL,
						    claimed_by = NULL,
						    claim_token = NULL,
						    claimed_until = NULL,
						    retry_count = retry_count + 1
						WHERE event_id = :eventId
						  AND status = 'PUBLISHING'
						  AND claim_token = :claimToken
						  AND claimed_until IS NOT NULL
						  AND claimed_until >= :now
						""")
				.setParameter("maxRetry", OutboxEvent.MAX_RETRY_COUNT)
				.setParameter("now", utcDateTime(now))
				.setParameter("errorMessage", truncate(errorMessage))
				.setParameter("eventId", eventId.toString())
				.setParameter("claimToken", claimToken.toString())
				.executeUpdate();
		if (updated == 1) {
			managed.ifPresent(entity -> applyPublishFailure(entity, now, errorMessage));
			entityManager.flush();
		}
		return updated == 1;
	}

	private void applyPublishFailure(OutboxEventEntity entity, Instant now, String errorMessage) {
		int retryCount = entity.getRetryCount() + 1;
		if (retryCount >= OutboxEvent.MAX_RETRY_COUNT) {
			entity.markFailed(retryCount, truncate(errorMessage));
			return;
		}
		long delaySeconds = Math.min(1L << retryCount, 300);
		entity.markRetry(retryCount, now.plusSeconds(delaySeconds), truncate(errorMessage));
	}

	@Override
	public int reopenFailed(UUID eventId) {
		entityManager.flush();
		Optional<OutboxEventEntity> found = outboxEventJpaRepository.findByEventId(eventId.toString());
		if (found.isEmpty()) {
			return 0;
		}
		OutboxEventEntity entity = found.get();
		Number reopenable = (Number) entityManager
				.createNativeQuery(
						"""
						SELECT COUNT(*)
						FROM outbox_event
						WHERE event_id = :eventId
						  AND status = 'FAILED'
						  AND published_at IS NULL
						""")
				.setParameter("eventId", eventId.toString())
				.getSingleResult();
		if (reopenable.intValue() != 1) {
			return 0;
		}
		entity.reopen();
		outboxEventJpaRepository.saveAndFlush(entity);
		return 1;
	}

	private static final DateTimeFormatter UTC_DATE_TIME =
			DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS");

	// Instant는 UTC DATETIME으로 저장된다. 문자열로 비교해 JDBC 시간대 변환을 피한다.
	private static String utcDateTime(Instant instant) {
		return LocalDateTime.ofInstant(instant, ZoneOffset.UTC).format(UTC_DATE_TIME);
	}

	private static List<String> excludedEventIdValues(Collection<UUID> excludedEventIds) {
		List<String> values = new ArrayList<>();
		values.add(EMPTY_EXCLUDE_EVENT_ID);
		if (excludedEventIds == null) {
			return values;
		}
		for (UUID eventId : excludedEventIds) {
			if (eventId != null) {
				values.add(eventId.toString());
			}
		}
		return values;
	}

	private static String truncate(String value) {
		if (value == null) {
			return null;
		}
		if (value.length() <= 500) {
			return value;
		}
		return value.substring(0, 500);
	}
}
