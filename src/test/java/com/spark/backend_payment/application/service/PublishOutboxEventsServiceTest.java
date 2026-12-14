package com.spark.backend_payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.spark.backend_payment.application.port.out.event.PaymentEventPublishResult;
import com.spark.backend_payment.application.port.out.event.PaymentEventPublisherPort;
import com.spark.backend_payment.application.port.out.outbox.ClaimedOutboxEvent;
import com.spark.backend_payment.application.port.out.outbox.OutboxEventRepositoryPort;
import com.spark.backend_payment.config.PaymentEventProperties;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class PublishOutboxEventsServiceTest {

	private static final UUID EVENT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
	private static final UUID CLAIM_TOKEN = UUID.fromString("22222222-2222-2222-2222-222222222222");

	@Mock
	private OutboxEventRepositoryPort outboxEventRepositoryPort;

	@Mock
	private PaymentEventPublisherPort paymentEventPublisherPort;

	private PublishOutboxEventsService service;

	@BeforeEach
	void setUp() {
		service = new PublishOutboxEventsService(
				outboxEventRepositoryPort, paymentEventPublisherPort, new PaymentEventProperties());
	}

	@Test
	@DisplayName("Broker ACK 이후에만 PUBLISHED로 반영한다")
	void marksPublishedOnlyAfterAck() {
		ClaimedOutboxEvent claimed = claimed(true);
		when(outboxEventRepositoryPort.claimNext(any(), any(), any()))
				.thenReturn(Optional.of(claimed), Optional.empty());
		when(paymentEventPublisherPort.publish("trade-key", "{\"eventId\":\"1\"}"))
				.thenReturn(PaymentEventPublishResult.success());

		assertThat(service.publishAvailableEvents()).isEqualTo(1);

		verify(paymentEventPublisherPort).publish("trade-key", "{\"eventId\":\"1\"}");
		verify(outboxEventRepositoryPort).markPublished(eq(EVENT_ID), eq(CLAIM_TOKEN), any());
		verify(outboxEventRepositoryPort, never()).markPublishFailed(any(), any(), any(), any());
	}

	@Test
	@DisplayName("Kafka 발행 실패는 PUBLISHED로 바꾸지 않는다")
	void marksFailureWhenPublishIsNotAcknowledged() {
		ClaimedOutboxEvent claimed = claimed(true);
		when(outboxEventRepositoryPort.claimNext(any(), any(), any()))
				.thenReturn(Optional.of(claimed), Optional.empty());
		when(paymentEventPublisherPort.publish("trade-key", "{\"eventId\":\"1\"}"))
				.thenReturn(PaymentEventPublishResult.failure("broker unavailable"));

		service.publishAvailableEvents();

		verify(outboxEventRepositoryPort, never()).markPublished(any(), any(), any());
		verify(outboxEventRepositoryPort)
				.markPublishFailed(eq(EVENT_ID), eq(CLAIM_TOKEN), any(), eq("broker unavailable"));
	}

	@Test
	@DisplayName("Lease 만료로 재시도 한도에 도달한 이벤트는 Kafka에 발행하지 않는다")
	void skipsPublishWhenLeaseRecoveryReachedLimit() {
		when(outboxEventRepositoryPort.claimNext(any(), any(), any()))
				.thenReturn(Optional.of(claimed(false)), Optional.empty());

		assertThat(service.publishAvailableEvents()).isEqualTo(1);

		verify(paymentEventPublisherPort, never()).publish(any(), any());
		verify(outboxEventRepositoryPort, never()).markPublished(any(), any(), any());
		verify(outboxEventRepositoryPort, never()).markPublishFailed(any(), any(), any(), any());
	}

	@Test
	@DisplayName("한 번의 스케줄에서 최대 50건만 처리한다")
	void stopsAfterFiftyEvents() {
		when(outboxEventRepositoryPort.claimNext(any(), any(), any())).thenReturn(Optional.of(claimed(true)));
		when(paymentEventPublisherPort.publish(any(), any())).thenReturn(PaymentEventPublishResult.success());

		assertThat(service.publishAvailableEvents()).isEqualTo(50);

		verify(outboxEventRepositoryPort, times(50)).claimNext(any(), any(), any());
		verify(paymentEventPublisherPort, times(50)).publish(any(), any());
	}

	@Test
	@DisplayName("발행할 이벤트가 없으면 즉시 종료한다")
	void stopsWhenNoEventIsAvailable() {
		when(outboxEventRepositoryPort.claimNext(any(), any(), any())).thenReturn(Optional.empty());

		assertThat(service.publishAvailableEvents()).isZero();

		verify(paymentEventPublisherPort, never()).publish(any(), any());
	}

	private static ClaimedOutboxEvent claimed(boolean publishRequired) {
		return new ClaimedOutboxEvent(
				EVENT_ID, CLAIM_TOKEN, "trade-key", "{\"eventId\":\"1\"}", 0, publishRequired);
	}
}
