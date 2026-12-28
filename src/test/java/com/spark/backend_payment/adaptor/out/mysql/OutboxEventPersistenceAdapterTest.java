package com.spark.backend_payment.adaptor.out.mysql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.spark.backend_payment.adaptor.out.mysql.entity.OutboxEventEntity;
import com.spark.backend_payment.adaptor.out.mysql.mapper.OutboxEventEntityMapper;
import com.spark.backend_payment.adaptor.out.mysql.repository.OutboxEventJpaRepository;
import com.spark.backend_payment.application.port.out.outbox.ClaimedOutboxEvent;
import com.spark.backend_payment.domain.model.OutboxEvent;
import com.spark.backend_payment.domain.model.OutboxEventStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({OutboxEventPersistenceAdapter.class, OutboxEventEntityMapper.class})
class OutboxEventPersistenceAdapterTest {

	private static final Instant NOW = Instant.parse("2026-03-01T00:00:00Z");
	private static final Duration LEASE = Duration.ofSeconds(45);

	@Autowired
	private OutboxEventPersistenceAdapter outboxEventPersistenceAdapter;

	@Autowired
	private OutboxEventJpaRepository outboxEventJpaRepository;

	@Autowired
	private PlatformTransactionManager transactionManager;

	@BeforeEach
	void clearOutbox() {
		outboxEventJpaRepository.deleteAll();
		outboxEventJpaRepository.flush();
	}

	@Test
	@DisplayName("같은 dedupe key는 두 번 저장되지 않는다")
	void rejectsDuplicateDedupeKey() {
		UUID paymentUuid = UUID.randomUUID();
		outboxEventPersistenceAdapter.insert(pending(paymentUuid, UUID.randomUUID(), "PAYMENT_SUCCEEDED"));

		assertThatThrownBy(() -> outboxEventPersistenceAdapter.insert(
						pending(paymentUuid, UUID.randomUUID(), "PAYMENT_SUCCEEDED")))
				.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	@DisplayName("선점한 이벤트는 현재 claim token으로만 발행 완료 처리할 수 있다")
	void ignoresStaleClaimToken() {
		OutboxEvent event = pending(UUID.randomUUID(), UUID.randomUUID(), "PAYMENT_SUCCEEDED");
		outboxEventPersistenceAdapter.insert(event);

		ClaimedOutboxEvent claimed =
				outboxEventPersistenceAdapter.claimNext("worker-a", NOW, LEASE).orElseThrow();

		assertThat(outboxEventPersistenceAdapter.markPublished(claimed.eventId(), UUID.randomUUID(), NOW))
				.isFalse();
		assertThat(statusOf(event.getEventId())).isEqualTo(OutboxEventStatus.PUBLISHING);
		assertThat(outboxEventPersistenceAdapter.markPublished(claimed.eventId(), claimed.claimToken(), NOW))
				.isTrue();
		assertThat(statusOf(event.getEventId())).isEqualTo(OutboxEventStatus.PUBLISHED);
	}

	@Test
	@DisplayName("재선점 이후 이전 작업자의 늦은 성공 결과는 반영되지 않는다")
	void rejectsStaleSuccessAfterReclaim() {
		OutboxEvent event = pending(UUID.randomUUID(), UUID.randomUUID(), "PAYMENT_SUCCEEDED");
		outboxEventPersistenceAdapter.insert(event);
		ClaimedOutboxEvent first =
				outboxEventPersistenceAdapter.claimNext("worker-a", NOW, LEASE).orElseThrow();

		Instant afterLease = NOW.plusSeconds(46);
		ClaimedOutboxEvent second =
				outboxEventPersistenceAdapter.claimNext("worker-b", afterLease, LEASE).orElseThrow();

		assertThat(outboxEventPersistenceAdapter.markPublished(
						first.eventId(), first.claimToken(), afterLease))
				.isFalse();

		OutboxEventEntity stored =
				outboxEventJpaRepository.findByEventId(event.getEventId().toString()).orElseThrow();
		assertThat(stored.getStatus()).isEqualTo(OutboxEventStatus.PUBLISHING);
		assertThat(stored.getClaimToken()).isEqualTo(second.claimToken().toString());
		assertThat(stored.getRetryCount()).isEqualTo(second.retryCount());
		assertThat(stored.getPublishedAt()).isNull();
		assertThat(outboxEventPersistenceAdapter.markPublished(
						second.eventId(), second.claimToken(), afterLease))
				.isTrue();
		assertThat(statusOf(event.getEventId())).isEqualTo(OutboxEventStatus.PUBLISHED);
	}

	@Test
	@DisplayName("재선점 이후 이전 작업자의 늦은 실패 결과는 반영되지 않는다")
	void rejectsStaleFailureAfterReclaim() {
		OutboxEvent event = pending(UUID.randomUUID(), UUID.randomUUID(), "PAYMENT_SUCCEEDED");
		outboxEventPersistenceAdapter.insert(event);
		ClaimedOutboxEvent first =
				outboxEventPersistenceAdapter.claimNext("worker-a", NOW, LEASE).orElseThrow();

		Instant afterLease = NOW.plusSeconds(46);
		ClaimedOutboxEvent second =
				outboxEventPersistenceAdapter.claimNext("worker-b", afterLease, LEASE).orElseThrow();

		assertThat(outboxEventPersistenceAdapter.markPublishFailed(
						first.eventId(), first.claimToken(), afterLease, "stale failure"))
				.isFalse();

		OutboxEventEntity stored =
				outboxEventJpaRepository.findByEventId(event.getEventId().toString()).orElseThrow();
		assertThat(stored.getStatus()).isEqualTo(OutboxEventStatus.PUBLISHING);
		assertThat(stored.getClaimToken()).isEqualTo(second.claimToken().toString());
		assertThat(stored.getRetryCount()).isEqualTo(second.retryCount());
		assertThat(stored.getLastError()).isNull();
		assertThat(outboxEventPersistenceAdapter.markPublished(
						second.eventId(), second.claimToken(), afterLease))
				.isTrue();
		assertThat(statusOf(event.getEventId())).isEqualTo(OutboxEventStatus.PUBLISHED);
	}

	@Test
	@DisplayName("Lease가 만료된 늦은 결과는 새 claim 상태를 바꾸지 않는다")
	void rejectsResultAfterLeaseExpiryAndNewClaim() {
		OutboxEvent event = pending(UUID.randomUUID(), UUID.randomUUID(), "PAYMENT_SUCCEEDED");
		outboxEventPersistenceAdapter.insert(event);
		ClaimedOutboxEvent first =
				outboxEventPersistenceAdapter.claimNext("worker-a", NOW, LEASE).orElseThrow();

		Instant afterLease = NOW.plusSeconds(46);
		assertThat(outboxEventPersistenceAdapter.markPublished(
						first.eventId(), first.claimToken(), afterLease))
				.isFalse();

		ClaimedOutboxEvent second =
				outboxEventPersistenceAdapter.claimNext("worker-b", afterLease, LEASE).orElseThrow();
		assertThat(second.claimToken()).isNotEqualTo(first.claimToken());
		assertThat(second.retryCount()).isEqualTo(1);
		assertThat(second.eventId()).isEqualTo(first.eventId());
		assertThat(second.payload()).isEqualTo(first.payload());

		assertThat(outboxEventPersistenceAdapter.markPublished(
						first.eventId(), first.claimToken(), afterLease))
				.isFalse();
		assertThat(statusOf(event.getEventId())).isEqualTo(OutboxEventStatus.PUBLISHING);
		assertThat(outboxEventPersistenceAdapter.markPublished(
						second.eventId(), second.claimToken(), afterLease))
				.isTrue();
	}

	@Test
	@DisplayName("동일 거래의 후속 이벤트는 선행 이벤트가 발행되기 전에 선점되지 않는다")
	void blocksLaterEventOfSameTrade() {
		UUID tradeUuid = UUID.randomUUID();
		OutboxEvent first = pending(UUID.randomUUID(), tradeUuid, "PAYMENT_SUCCEEDED");
		OutboxEvent second = pendingRefund(UUID.randomUUID(), tradeUuid);
		outboxEventPersistenceAdapter.insert(first);
		outboxEventPersistenceAdapter.insert(second);

		ClaimedOutboxEvent claimed =
				outboxEventPersistenceAdapter.claimNext("worker-a", NOW, LEASE).orElseThrow();
		assertThat(claimed.eventId()).isEqualTo(first.getEventId());
		assertThat(outboxEventPersistenceAdapter.claimNext("worker-b", NOW, LEASE)).isEmpty();

		outboxEventPersistenceAdapter.markPublished(claimed.eventId(), claimed.claimToken(), NOW);
		ClaimedOutboxEvent later =
				outboxEventPersistenceAdapter.claimNext("worker-b", NOW, LEASE).orElseThrow();
		assertThat(later.eventId()).isEqualTo(second.getEventId());
	}

	@Test
	@DisplayName("FAILED 선행 이벤트는 동일 거래의 후속 발행을 막는다")
	void blocksLaterEventWhenEarlierEventFailed() {
		UUID tradeUuid = UUID.randomUUID();
		OutboxEvent first = pending(UUID.randomUUID(), tradeUuid, "PAYMENT_SUCCEEDED");
		OutboxEvent second = pendingRefund(UUID.randomUUID(), tradeUuid);
		outboxEventPersistenceAdapter.insert(first);
		outboxEventPersistenceAdapter.insert(second);

		Instant cursor = NOW;
		for (int attempt = 0; attempt < 10; attempt++) {
			ClaimedOutboxEvent claimed =
					outboxEventPersistenceAdapter.claimNext("worker-a", cursor, LEASE).orElseThrow();
			assertThat(claimed.eventId()).isEqualTo(first.getEventId());
			outboxEventPersistenceAdapter.markPublishFailed(
					claimed.eventId(), claimed.claimToken(), cursor, "broker unavailable");
			cursor = cursor.plusSeconds(301);
		}

		assertThat(statusOf(first.getEventId())).isEqualTo(OutboxEventStatus.FAILED);
		assertThat(outboxEventPersistenceAdapter.claimNext("worker-b", cursor, LEASE)).isEmpty();
		assertThat(statusOf(second.getEventId())).isEqualTo(OutboxEventStatus.PENDING);
	}

	@Test
	@DisplayName("발행 실패가 10회에 도달하면 FAILED로 둔다")
	void marksFailedAfterTenPublishFailures() {
		OutboxEvent event = pending(UUID.randomUUID(), UUID.randomUUID(), "PAYMENT_SUCCEEDED");
		outboxEventPersistenceAdapter.insert(event);

		Instant cursor = NOW;
		for (int attempt = 0; attempt < 9; attempt++) {
			ClaimedOutboxEvent claimed =
					outboxEventPersistenceAdapter.claimNext("worker-a", cursor, LEASE).orElseThrow();
			outboxEventPersistenceAdapter.markPublishFailed(
					claimed.eventId(), claimed.claimToken(), cursor, "temporary");
			assertThat(statusOf(event.getEventId())).isEqualTo(OutboxEventStatus.PENDING);
			cursor = cursor.plusSeconds(301);
		}
		ClaimedOutboxEvent last =
				outboxEventPersistenceAdapter.claimNext("worker-a", cursor, LEASE).orElseThrow();
		outboxEventPersistenceAdapter.markPublishFailed(
				last.eventId(), last.claimToken(), cursor, "temporary");

		OutboxEventEntity stored = outboxEventJpaRepository.findByEventId(event.getEventId().toString()).orElseThrow();
		assertThat(stored.getStatus()).isEqualTo(OutboxEventStatus.FAILED);
		assertThat(stored.getRetryCount()).isEqualTo(10);
	}

	@Test
	@DisplayName("Lease 만료 복구로 retry가 10회가 되면 추가 발행 없이 FAILED 처리한다")
	void marksFailedWhenLeaseRecoveryReachesLimit() {
		OutboxEvent event = pending(UUID.randomUUID(), UUID.randomUUID(), "PAYMENT_SUCCEEDED");
		outboxEventPersistenceAdapter.insert(event);

		Instant cursor = NOW;
		for (int attempt = 0; attempt < 9; attempt++) {
			ClaimedOutboxEvent claimed =
					outboxEventPersistenceAdapter.claimNext("worker-a", cursor, LEASE).orElseThrow();
			outboxEventPersistenceAdapter.markPublishFailed(
					claimed.eventId(), claimed.claimToken(), cursor, "temporary");
			cursor = cursor.plusSeconds(301);
		}
		assertThat(outboxEventJpaRepository
						.findByEventId(event.getEventId().toString())
						.orElseThrow()
						.getRetryCount())
				.isEqualTo(9);

		outboxEventPersistenceAdapter.claimNext("worker-a", cursor, LEASE).orElseThrow();
		ClaimedOutboxEvent recovered = outboxEventPersistenceAdapter
				.claimNext("worker-b", cursor.plusSeconds(46), LEASE)
				.orElseThrow();

		assertThat(recovered.publishRequired()).isFalse();
		assertThat(recovered.retryCount()).isEqualTo(10);
		assertThat(statusOf(event.getEventId())).isEqualTo(OutboxEventStatus.FAILED);
	}

	@Test
	@DisplayName("운영 재처리는 FAILED 이벤트를 같은 eventId와 payload로 다시 PENDING에 둔다")
	void reopensFailedEventWithSameIdentity() {
		OutboxEvent event = pending(UUID.randomUUID(), UUID.randomUUID(), "PAYMENT_SUCCEEDED");
		outboxEventPersistenceAdapter.insert(event);
		Instant cursor = NOW;
		for (int attempt = 0; attempt < 10; attempt++) {
			ClaimedOutboxEvent claimed =
					outboxEventPersistenceAdapter.claimNext("worker-a", cursor, LEASE).orElseThrow();
			outboxEventPersistenceAdapter.markPublishFailed(
					claimed.eventId(), claimed.claimToken(), cursor, "temporary");
			cursor = cursor.plusSeconds(301);
		}

		assertThat(outboxEventPersistenceAdapter.reopenFailed(event.getEventId())).isEqualTo(1);
		ClaimedOutboxEvent reopened =
				outboxEventPersistenceAdapter.claimNext("worker-a", cursor, LEASE).orElseThrow();
		assertThat(reopened.eventId()).isEqualTo(event.getEventId());
		assertThat(reopened.payload()).isEqualTo(event.getPayload());
		assertThat(reopened.retryCount()).isZero();
	}

	@Test
	@DisplayName("Lease 만료 전에는 다른 작업자가 같은 이벤트를 선점하지 못한다")
	void doesNotReclaimBeforeLeaseExpires() {
		OutboxEvent event = pending(UUID.randomUUID(), UUID.randomUUID(), "PAYMENT_SUCCEEDED");
		outboxEventPersistenceAdapter.insert(event);
		ClaimedOutboxEvent claimed =
				outboxEventPersistenceAdapter.claimNext("worker-a", NOW, LEASE).orElseThrow();

		assertThat(outboxEventPersistenceAdapter.claimNext("worker-b", NOW.plusSeconds(44), LEASE))
				.isEmpty();
		assertThat(outboxEventPersistenceAdapter.claimNext("worker-b", NOW.plus(LEASE), LEASE))
				.isEmpty();
		assertThat(statusOf(event.getEventId())).isEqualTo(OutboxEventStatus.PUBLISHING);
		assertThat(outboxEventJpaRepository
						.findByEventId(event.getEventId().toString())
						.orElseThrow()
						.getClaimToken())
				.isEqualTo(claimed.claimToken().toString());
	}

	@Test
	@DisplayName("Lease 만료 후에는 같은 eventId와 payload로 재선점한다")
	void reclaimsAfterLeaseExpires() {
		OutboxEvent event = pending(UUID.randomUUID(), UUID.randomUUID(), "PAYMENT_SUCCEEDED");
		outboxEventPersistenceAdapter.insert(event);
		ClaimedOutboxEvent first =
				outboxEventPersistenceAdapter.claimNext("worker-a", NOW, LEASE).orElseThrow();

		ClaimedOutboxEvent second = outboxEventPersistenceAdapter
				.claimNext("worker-b", NOW.plusSeconds(46), LEASE)
				.orElseThrow();

		assertThat(second.eventId()).isEqualTo(first.eventId());
		assertThat(second.payload()).isEqualTo(first.payload());
		assertThat(second.claimToken()).isNotEqualTo(first.claimToken());
		assertThat(second.retryCount()).isEqualTo(1);
		assertThat(second.publishRequired()).isTrue();
	}

	@Test
	@DisplayName("재시도 예정 시각 이전에는 발행 대상으로 선점하지 않는다")
	void doesNotClaimBeforeNextRetryAt() {
		OutboxEvent event = pending(UUID.randomUUID(), UUID.randomUUID(), "PAYMENT_SUCCEEDED");
		outboxEventPersistenceAdapter.insert(event);
		ClaimedOutboxEvent claimed =
				outboxEventPersistenceAdapter.claimNext("worker-a", NOW, LEASE).orElseThrow();
		outboxEventPersistenceAdapter.markPublishFailed(
				claimed.eventId(), claimed.claimToken(), NOW, "temporary");

		OutboxEventEntity stored =
				outboxEventJpaRepository.findByEventId(event.getEventId().toString()).orElseThrow();
		assertThat(stored.getStatus()).isEqualTo(OutboxEventStatus.PENDING);
		assertThat(stored.getRetryCount()).isEqualTo(1);
		assertThat(stored.getNextRetryAt()).isEqualTo(NOW.plusSeconds(2));

		assertThat(outboxEventPersistenceAdapter.claimNext("worker-b", NOW.plusSeconds(1), LEASE))
				.isEmpty();
		assertThat(statusOf(event.getEventId())).isEqualTo(OutboxEventStatus.PENDING);
	}

	@Test
	@DisplayName("재시도 예정 시각 이후에는 같은 이벤트를 다시 선점한다")
	void claimsAfterNextRetryAt() {
		OutboxEvent event = pending(UUID.randomUUID(), UUID.randomUUID(), "PAYMENT_SUCCEEDED");
		outboxEventPersistenceAdapter.insert(event);
		ClaimedOutboxEvent claimed =
				outboxEventPersistenceAdapter.claimNext("worker-a", NOW, LEASE).orElseThrow();
		outboxEventPersistenceAdapter.markPublishFailed(
				claimed.eventId(), claimed.claimToken(), NOW, "temporary");

		ClaimedOutboxEvent retried = outboxEventPersistenceAdapter
				.claimNext("worker-b", NOW.plusSeconds(2), LEASE)
				.orElseThrow();
		assertThat(retried.eventId()).isEqualTo(event.getEventId());
		assertThat(retried.payload()).isEqualTo(event.getPayload());
		assertThat(retried.retryCount()).isEqualTo(1);
	}

	@Test
	@DisplayName("Instant 저장값과 Native Query 비교 기준이 같은 시각을 가리킨다")
	void keepsStoredInstantAlignedWithClaimComparison() {
		OutboxEvent event = pending(UUID.randomUUID(), UUID.randomUUID(), "PAYMENT_SUCCEEDED");
		outboxEventPersistenceAdapter.insert(event);

		OutboxEventEntity inserted =
				outboxEventJpaRepository.findByEventId(event.getEventId().toString()).orElseThrow();
		assertThat(inserted.getOccurredAt()).isEqualTo(NOW);

		outboxEventPersistenceAdapter.claimNext("worker-a", NOW, LEASE).orElseThrow();
		OutboxEventEntity claimed =
				outboxEventJpaRepository.findByEventId(event.getEventId().toString()).orElseThrow();
		assertThat(claimed.getClaimedUntil()).isEqualTo(NOW.plus(LEASE));
		assertThat(outboxEventPersistenceAdapter.claimNext("worker-b", NOW.plusSeconds(30), LEASE))
				.isEmpty();
	}

	@Test
	@DisplayName("같은 실행에서 이미 처리한 이벤트는 재시도 시각이 지나도 다시 선점하지 않는다")
	void doesNotReclaimAlreadyProcessedEventInSameRun() {
		OutboxEvent first = pending(UUID.randomUUID(), UUID.randomUUID(), "PAYMENT_SUCCEEDED");
		OutboxEvent second = pending(UUID.randomUUID(), UUID.randomUUID(), "PAYMENT_SUCCEEDED");
		outboxEventPersistenceAdapter.insert(first);
		outboxEventPersistenceAdapter.insert(second);

		ClaimedOutboxEvent claimedFirst =
				outboxEventPersistenceAdapter.claimNext("worker-a", NOW, LEASE).orElseThrow();
		assertThat(claimedFirst.eventId()).isEqualTo(first.getEventId());
		assertThat(outboxEventPersistenceAdapter.markPublishFailed(
						claimedFirst.eventId(), claimedFirst.claimToken(), NOW, "broker unavailable"))
				.isTrue();

		ClaimedOutboxEvent claimedSecond =
				outboxEventPersistenceAdapter.claimNext("worker-a", NOW.plusSeconds(1), LEASE).orElseThrow();
		assertThat(claimedSecond.eventId()).isEqualTo(second.getEventId());
		assertThat(outboxEventPersistenceAdapter.markPublished(
						claimedSecond.eventId(), claimedSecond.claimToken(), NOW.plusSeconds(1)))
				.isTrue();

		Instant afterRetry = NOW.plusSeconds(3);
		assertThat(outboxEventPersistenceAdapter.claimNext(
						"worker-a", afterRetry, LEASE, Set.of(first.getEventId())))
				.isEmpty();

		OutboxEventEntity storedFirst =
				outboxEventJpaRepository.findByEventId(first.getEventId().toString()).orElseThrow();
		assertThat(storedFirst.getStatus()).isEqualTo(OutboxEventStatus.PENDING);
		assertThat(storedFirst.getRetryCount()).isEqualTo(1);
		assertThat(storedFirst.getClaimToken()).isNull();
		assertThat(storedFirst.getClaimedBy()).isNull();
		assertThat(storedFirst.getClaimedUntil()).isNull();
		assertThat(storedFirst.getNextRetryAt()).isEqualTo(NOW.plusSeconds(2));

		ClaimedOutboxEvent retried = outboxEventPersistenceAdapter
				.claimNext("worker-b", afterRetry, LEASE)
				.orElseThrow();
		assertThat(retried.eventId()).isEqualTo(first.getEventId());
		assertThat(retried.retryCount()).isEqualTo(1);
		assertThat(retried.publishRequired()).isTrue();
	}

	@Test
	@DisplayName("같은 실행에서 제외된 이벤트가 있어도 다른 거래 이벤트는 선점한다")
	void claimsOtherTradeEventWhenProcessedEventIsExcluded() {
		OutboxEvent first = pending(UUID.randomUUID(), UUID.randomUUID(), "PAYMENT_SUCCEEDED");
		OutboxEvent second = pending(UUID.randomUUID(), UUID.randomUUID(), "PAYMENT_SUCCEEDED");
		outboxEventPersistenceAdapter.insert(first);
		outboxEventPersistenceAdapter.insert(second);

		ClaimedOutboxEvent claimedFirst =
				outboxEventPersistenceAdapter.claimNext("worker-a", NOW, LEASE, List.of()).orElseThrow();
		outboxEventPersistenceAdapter.markPublishFailed(
				claimedFirst.eventId(), claimedFirst.claimToken(), NOW, "broker unavailable");

		ClaimedOutboxEvent claimedOther = outboxEventPersistenceAdapter
				.claimNext("worker-a", NOW.plusSeconds(3), LEASE, Set.of(first.getEventId()))
				.orElseThrow();
		assertThat(claimedOther.eventId()).isEqualTo(second.getEventId());

		OutboxEventEntity storedFirst =
				outboxEventJpaRepository.findByEventId(first.getEventId().toString()).orElseThrow();
		assertThat(storedFirst.getStatus()).isEqualTo(OutboxEventStatus.PENDING);
		assertThat(storedFirst.getRetryCount()).isEqualTo(1);
		assertThat(storedFirst.getClaimToken()).isNull();
	}

	@Test
	@DisplayName("동시에 선점하면 한 이벤트는 한 작업자만 가져간다")
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	void claimsEventOnceUnderConcurrency() throws Exception {
		TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);
		OutboxEvent event = pending(UUID.randomUUID(), UUID.randomUUID(), "PAYMENT_SUCCEEDED");
		transactionTemplate.executeWithoutResult(status -> {
			outboxEventJpaRepository.deleteAll();
			outboxEventPersistenceAdapter.insert(event);
		});

		CountDownLatch start = new CountDownLatch(1);
		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			Future<Optional<ClaimedOutboxEvent>> first = executor.submit(() -> claimAfter(start, "worker-a"));
			Future<Optional<ClaimedOutboxEvent>> second = executor.submit(() -> claimAfter(start, "worker-b"));
			start.countDown();

			Optional<ClaimedOutboxEvent> left = first.get(10, TimeUnit.SECONDS);
			Optional<ClaimedOutboxEvent> right = second.get(10, TimeUnit.SECONDS);
			assertThat(left.isPresent() ^ right.isPresent()).isTrue();
		} finally {
			executor.shutdownNow();
			transactionTemplate.executeWithoutResult(status -> outboxEventJpaRepository.deleteAll());
		}
	}

	private Optional<ClaimedOutboxEvent> claimAfter(CountDownLatch start, String worker) throws InterruptedException {
		start.await(5, TimeUnit.SECONDS);
		return outboxEventPersistenceAdapter.claimNext(worker, Instant.now(), LEASE);
	}

	private OutboxEventStatus statusOf(UUID eventId) {
		return outboxEventJpaRepository.findByEventId(eventId.toString()).orElseThrow().getStatus();
	}

	private static OutboxEvent pending(UUID paymentUuid, UUID tradeUuid, String eventType) {
		UUID eventId = UUID.randomUUID();
		return OutboxEvent.pendingPaymentEvent(
				eventId,
				paymentUuid,
				tradeUuid,
				eventType,
				OutboxEvent.succeededDedupeKey(paymentUuid),
				"{\"eventId\":\"" + eventId + "\",\"eventType\":\"" + eventType + "\"}",
				NOW);
	}

	private static OutboxEvent pendingRefund(UUID refundUuid, UUID tradeUuid) {
		UUID eventId = UUID.randomUUID();
		return OutboxEvent.pendingPaymentEvent(
				eventId,
				UUID.randomUUID(),
				tradeUuid,
				OutboxEvent.EVENT_PAYMENT_REFUNDED,
				OutboxEvent.refundedDedupeKey(refundUuid),
				"{\"eventId\":\"" + eventId + "\",\"eventType\":\"PAYMENT_REFUNDED\"}",
				NOW);
	}
}
