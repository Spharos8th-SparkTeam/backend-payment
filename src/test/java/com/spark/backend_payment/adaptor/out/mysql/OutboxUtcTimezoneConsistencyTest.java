package com.spark.backend_payment.adaptor.out.mysql;

import static org.assertj.core.api.Assertions.assertThat;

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
@TestPropertySource(properties = "spring.jpa.properties.hibernate.jdbc.time_zone=UTC")
class OutboxUtcTimezoneConsistencyTest {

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
		TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
		outboxEventJpaRepository.deleteAll();
		outboxEventJpaRepository.flush();
	}

	@AfterEach
	void restoreTimeZone() {
		TimeZone.setDefault(originalTimeZone);
	}

	@Test
	@DisplayName("UTC 환경에서 정상 발행 후 PUBLISHED로 전환하고 다시 선점하지 않는다")
	void marksPublishedAndDoesNotReclaimUnderUtc() {
		UUID eventId = UUID.randomUUID();
		UUID paymentUuid = UUID.randomUUID();
		OutboxEvent event = OutboxEvent.pendingPaymentEvent(
				eventId,
				paymentUuid,
				UUID.randomUUID(),
				"PAYMENT_SUCCEEDED",
				OutboxEvent.succeededDedupeKey(paymentUuid),
				"{\"eventId\":\"" + eventId + "\",\"eventType\":\"PAYMENT_SUCCEEDED\"}",
				NOW);
		outboxEventPersistenceAdapter.insert(event);
		ClaimedOutboxEvent claimed =
				outboxEventPersistenceAdapter.claimNext("worker-a", NOW, LEASE).orElseThrow();

		assertThat(outboxEventPersistenceAdapter.markPublished(claimed.eventId(), claimed.claimToken(), NOW))
				.isTrue();
		assertThat(outboxEventJpaRepository
						.findByEventId(eventId.toString())
						.orElseThrow()
						.getStatus())
				.isEqualTo(OutboxEventStatus.PUBLISHED);
		assertThat(outboxEventPersistenceAdapter.claimNext("worker-b", NOW.plusSeconds(1), LEASE))
				.isEmpty();
	}

	@Test
	@DisplayName("UTC 환경에서 발행 완료 대상이 아니면 갱신 건수는 0이다")
	void returnsZeroWhenPublishedUpdateDoesNotMatch() {
		UUID eventId = UUID.randomUUID();
		UUID paymentUuid = UUID.randomUUID();
		OutboxEvent event = OutboxEvent.pendingPaymentEvent(
				eventId,
				paymentUuid,
				UUID.randomUUID(),
				"PAYMENT_SUCCEEDED",
				OutboxEvent.succeededDedupeKey(paymentUuid),
				"{\"eventId\":\"" + eventId + "\",\"eventType\":\"PAYMENT_SUCCEEDED\"}",
				NOW);
		outboxEventPersistenceAdapter.insert(event);
		ClaimedOutboxEvent claimed =
				outboxEventPersistenceAdapter.claimNext("worker-a", NOW, LEASE).orElseThrow();

		assertThat(outboxEventPersistenceAdapter.markPublished(claimed.eventId(), UUID.randomUUID(), NOW))
				.isFalse();
		assertThat(outboxEventJpaRepository
						.findByEventId(eventId.toString())
						.orElseThrow()
						.getStatus())
				.isEqualTo(OutboxEventStatus.PUBLISHING);
	}
}
