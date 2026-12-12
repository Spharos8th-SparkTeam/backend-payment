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
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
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
			ORDER BY e.id
			LIMIT 1
			FOR UPDATE SKIP LOCKED
			""";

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
		@SuppressWarnings("unchecked")
		List<Number> ids = entityManager
				.createNativeQuery(CLAIM_SQL)
				.setParameter("now", Timestamp.from(now))
				.getResultList();
		if (ids.isEmpty()) {
			return Optional.empty();
		}

		Long id = ids.get(0).longValue();
		OutboxEventEntity entity = entityManager.find(OutboxEventEntity.class, id, LockModeType.PESSIMISTIC_WRITE);
		if (entity == null) {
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
		Optional<OutboxEventEntity> found = outboxEventJpaRepository.findByEventId(eventId.toString());
		if (found.isEmpty()) {
			return false;
		}
		OutboxEventEntity entity = found.get();
		if (!ownsActiveClaim(entity, claimToken, now)) {
			return false;
		}
		entity.markPublished(now);
		outboxEventJpaRepository.saveAndFlush(entity);
		return true;
	}

	@Override
	public boolean markPublishFailed(UUID eventId, UUID claimToken, Instant now, String errorMessage) {
		Optional<OutboxEventEntity> found = outboxEventJpaRepository.findByEventId(eventId.toString());
		if (found.isEmpty()) {
			return false;
		}
		OutboxEventEntity entity = found.get();
		if (!ownsActiveClaim(entity, claimToken, now)) {
			return false;
		}
		int retryCount = entity.getRetryCount() + 1;
		String error = truncate(errorMessage);
		if (retryCount >= OutboxEvent.MAX_RETRY_COUNT) {
			entity.markFailed(retryCount, error);
		} else {
			long delaySeconds = Math.min(1L << retryCount, 300L);
			entity.markRetry(retryCount, now.plusSeconds(delaySeconds), error);
		}
		outboxEventJpaRepository.saveAndFlush(entity);
		return true;
	}

	@Override
	public int reopenFailed(UUID eventId) {
		Optional<OutboxEventEntity> found = outboxEventJpaRepository.findByEventId(eventId.toString());
		if (found.isEmpty()) {
			return 0;
		}
		OutboxEventEntity entity = found.get();
		if (entity.getStatus() != OutboxEventStatus.FAILED || entity.getPublishedAt() != null) {
			return 0;
		}
		entity.reopen();
		outboxEventJpaRepository.saveAndFlush(entity);
		return 1;
	}

	private static boolean ownsActiveClaim(OutboxEventEntity entity, UUID claimToken, Instant now) {
		return entity.getStatus() == OutboxEventStatus.PUBLISHING
				&& entity.getClaimToken() != null
				&& entity.getClaimToken().equals(claimToken.toString())
				&& entity.getClaimedUntil() != null
				&& !entity.getClaimedUntil().isBefore(now);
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
