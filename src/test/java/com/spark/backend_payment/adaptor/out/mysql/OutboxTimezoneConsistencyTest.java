package com.spark.backend_payment.adaptor.out.mysql;

import static org.assertj.core.api.Assertions.assertThat;

import com.spark.backend_payment.adaptor.out.mysql.entity.OutboxEventEntity;
import com.spark.backend_payment.adaptor.out.mysql.mapper.OutboxEventEntityMapper;
import com.spark.backend_payment.adaptor.out.mysql.repository.OutboxEventJpaRepository;
import com.spark.backend_payment.application.port.out.outbox.ClaimedOutboxEvent;
import com.spark.backend_payment.domain.model.OutboxEvent;
import com.spark.backend_payment.domain.model.OutboxEventStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.TimeZone;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({OutboxEventPersistenceAdapter.class, OutboxEventEntityMapper.class})
@TestPropertySource(properties = "spring.jpa.properties.hibernate.jdbc.time_zone=Asia/Seoul")
class OutboxTimezoneConsistencyTest {

	private static final Instant NOW = Instant.parse("2026-03-01T00:00:00Z");
	private static final Duration LEASE = Duration.ofSeconds(45);

	@Autowired
	private OutboxEventPersistenceAdapter outboxEventPersistenceAdapter;

	@Autowired
	private OutboxEventJpaRepository outboxEventJpaRepository;

	private TimeZone originalTimeZone;

	@BeforeEach
	void setUp() {
		originalTimeZone = TimeZone.getDefault();
		TimeZone.setDefault(TimeZone.getTimeZone("Asia/Seoul"));
		outboxEventJpaRepository.deleteAll();
		outboxEventJpaRepository.flush();
	}

	@AfterEach
	void restoreTimeZone() {
		TimeZone.setDefault(originalTimeZone);
	}

	@Test
	@DisplayName("Asia/Seoul JDBC 시간대에서도 발행 성공 후 PUBLISHED로 전환한다")
	void marksPublishedUnderSeoulJdbcTimeZone() {
		OutboxEvent event = pending();
		outboxEventPersistenceAdapter.insert(event);
		ClaimedOutboxEvent claimed =
				outboxEventPersistenceAdapter.claimNext("worker-a", NOW, LEASE).orElseThrow();

		boolean published =
				outboxEventPersistenceAdapter.markPublished(claimed.eventId(), claimed.claimToken(), NOW);

		OutboxEventEntity stored =
				outboxEventJpaRepository.findByEventId(event.getEventId().toString()).orElseThrow();
		assertThat(published).isTrue();
		assertThat(stored.getStatus()).isEqualTo(OutboxEventStatus.PUBLISHED);
		assertThat(outboxEventPersistenceAdapter.claimNext("worker-b", NOW.plusSeconds(1), LEASE))
				.isEmpty();
	}

	@Test
	@DisplayName("Asia/Seoul JDBC 시간대에서도 Lease 만료 이후에는 같은 eventId로 복구한다")
	void reclaimsAfterLeaseExpiresUnderSeoulJdbcTimeZone() {
		OutboxEvent event = pending();
		outboxEventPersistenceAdapter.insert(event);
		ClaimedOutboxEvent first =
				outboxEventPersistenceAdapter.claimNext("worker-a", NOW, LEASE).orElseThrow();

		ClaimedOutboxEvent recovered = outboxEventPersistenceAdapter
				.claimNext("worker-b", NOW.plusSeconds(46), LEASE)
				.orElseThrow();

		assertThat(recovered.eventId()).isEqualTo(first.eventId());
		assertThat(recovered.claimToken()).isNotEqualTo(first.claimToken());
		assertThat(recovered.retryCount()).isEqualTo(1);
		assertThat(outboxEventPersistenceAdapter.markPublished(
						recovered.eventId(), recovered.claimToken(), NOW.plusSeconds(46)))
				.isTrue();
		assertThat(outboxEventJpaRepository
						.findByEventId(event.getEventId().toString())
						.orElseThrow()
						.getStatus())
				.isEqualTo(OutboxEventStatus.PUBLISHED);
	}

	@Test
	@DisplayName("Asia/Seoul JDBC 시간대에서도 Lease 만료 전에는 같은 이벤트를 다시 선점하지 않는다")
	void doesNotReclaimBeforeLeaseExpiresUnderSeoulJdbcTimeZone() {
		OutboxEvent pending = pending();
		outboxEventPersistenceAdapter.insert(pending);
		outboxEventPersistenceAdapter.claimNext("worker-a", NOW, LEASE).orElseThrow();

		assertThat(outboxEventPersistenceAdapter.claimNext("worker-b", NOW.plusSeconds(1), LEASE))
				.isEmpty();
		assertThat(outboxEventJpaRepository
						.findByEventId(pending.getEventId().toString())
						.orElseThrow()
						.getStatus())
				.isEqualTo(OutboxEventStatus.PUBLISHING);
	}

	private static OutboxEvent pending() {
		UUID eventId = UUID.randomUUID();
		UUID paymentUuid = UUID.randomUUID();
		return OutboxEvent.pendingPaymentEvent(
				eventId,
				paymentUuid,
				UUID.randomUUID(),
				"PAYMENT_SUCCEEDED",
				OutboxEvent.succeededDedupeKey(paymentUuid),
				"{\"eventId\":\"" + eventId + "\",\"eventType\":\"PAYMENT_SUCCEEDED\"}",
				NOW);
	}
}
