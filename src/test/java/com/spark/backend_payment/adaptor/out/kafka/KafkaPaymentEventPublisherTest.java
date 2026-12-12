package com.spark.backend_payment.adaptor.out.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.spark.backend_payment.application.port.out.event.PaymentEventPublishResult;
import com.spark.backend_payment.config.PaymentEventProperties;
import java.util.concurrent.CompletableFuture;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

@ExtendWith(MockitoExtension.class)
class KafkaPaymentEventPublisherTest {

	@Mock
	private KafkaTemplate<String, String> kafkaTemplate;

	private KafkaPaymentEventPublisher publisher;

	@BeforeEach
	void setUp() {
		publisher = new KafkaPaymentEventPublisher(kafkaTemplate, new PaymentEventProperties());
	}

	@Test
	@DisplayName("RecordMetadata가 있는 ACK만 성공으로 본다")
	void succeedsOnlyWhenAckMetadataExists() {
		SendResult<String, String> sendResult = mock(SendResult.class);
		when(sendResult.getRecordMetadata()).thenReturn(mock(RecordMetadata.class));
		when(kafkaTemplate.send("payment.events", "trade-key", "payload"))
				.thenReturn(CompletableFuture.completedFuture(sendResult));

		PaymentEventPublishResult result = publisher.publish("trade-key", "payload");

		assertThat(result.acknowledged()).isTrue();
	}

	@Test
	@DisplayName("ACK metadata가 없으면 실패로 처리한다")
	void failsWhenAckMetadataIsMissing() {
		SendResult<String, String> sendResult = mock(SendResult.class);
		when(sendResult.getRecordMetadata()).thenReturn(null);
		when(kafkaTemplate.send("payment.events", "trade-key", "payload"))
				.thenReturn(CompletableFuture.completedFuture(sendResult));

		PaymentEventPublishResult result = publisher.publish("trade-key", "payload");

		assertThat(result.acknowledged()).isFalse();
	}

	@Test
	@DisplayName("Broker 오류는 발행 실패로 반환한다")
	void failsWhenBrokerRejectsSend() {
		CompletableFuture<SendResult<String, String>> failed = new CompletableFuture<>();
		failed.completeExceptionally(new IllegalStateException("broker down"));
		when(kafkaTemplate.send("payment.events", "trade-key", "payload")).thenReturn(failed);

		PaymentEventPublishResult result = publisher.publish("trade-key", "payload");

		assertThat(result.acknowledged()).isFalse();
		assertThat(result.failureMessage()).contains("broker down");
	}
}
