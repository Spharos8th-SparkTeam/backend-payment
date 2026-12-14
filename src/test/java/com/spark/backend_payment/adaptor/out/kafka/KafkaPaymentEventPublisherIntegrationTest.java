package com.spark.backend_payment.adaptor.out.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import com.spark.backend_payment.application.port.out.event.PaymentEventPublishResult;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

@Tag("kafka")
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(
		properties = {
			"GATEWAY_INTERNAL_TOKEN_SECRET=cGF5bWVudC10ZXN0LWludGVybmFsLXRva2VuLXNlY3JldC0wMQ==",
			"stripe.secret-key=sk_test_dummy_context_only",
			"stripe.success-url=http://localhost:3000/payments/success",
			"stripe.cancel-url=http://localhost:3000/payments/cancel",
			"eureka.client.enabled=false",
			"spring.cloud.config.enabled=false",
			"spring.cloud.config.import-check.enabled=false",
			"payment.events.outbox.scheduler-enabled=false",
			"payment.events.topic=" + KafkaPaymentEventPublisherIntegrationTest.TEST_TOPIC
		})
class KafkaPaymentEventPublisherIntegrationTest {

	static final String TEST_TOPIC = "payment.events.publisher-it";

	@Autowired
	private KafkaPaymentEventPublisher kafkaPaymentEventPublisher;

	@Autowired
	private KafkaTemplate<String, String> kafkaTemplate;

	@Value("${payment.events.topic}")
	private String paymentEventTopic;

	@Test
	@DisplayName("실제 Broker ACK 이후에 발행 성공으로 판단하고 tradeUuid key로 전달한다")
	void publishesAfterBrokerAck() throws Exception {
		String bootstrap = bootstrapServers(
				kafkaTemplate.getProducerFactory().getConfigurationProperties().get("bootstrap.servers"));
		ensureTopic(bootstrap, paymentEventTopic);

		String key = UUID.randomUUID().toString();
		String payload = "{\"eventId\":\"" + UUID.randomUUID() + "\",\"eventType\":\"PAYMENT_SUCCEEDED\"}";

		try (KafkaConsumer<String, String> consumer = consumer(bootstrap)) {
			consumer.subscribe(List.of(paymentEventTopic));
			long assignDeadline = System.currentTimeMillis() + 10_000;
			while (consumer.assignment().isEmpty() && System.currentTimeMillis() < assignDeadline) {
				consumer.poll(Duration.ofMillis(200));
			}

			PaymentEventPublishResult result = kafkaPaymentEventPublisher.publish(key, payload);
			assertThat(result.acknowledged()).isTrue();

			ConsumerRecord<String, String> matched = awaitRecord(consumer, key);
			assertThat(matched.key()).isEqualTo(key);
			assertThat(matched.value()).isEqualTo(payload);
			assertThat(paymentEventTopic).isEqualTo(TEST_TOPIC);
			assertThat(matched.topic()).isEqualTo(paymentEventTopic);
		}
	}

	static String bootstrapServers(Object configured) {
		if (configured instanceof Iterable<?> servers) {
			return joinBootstrapServers(servers);
		}
		if (configured instanceof Object[] servers) {
			return joinBootstrapServers(List.of(servers));
		}
		if (configured == null) {
			return "";
		}
		return configured.toString();
	}

	private static String joinBootstrapServers(Iterable<?> servers) {
		List<String> addresses = new ArrayList<>();
		for (Object server : servers) {
			if (server != null && !server.toString().isBlank()) {
				addresses.add(server.toString().trim());
			}
		}
		return String.join(",", addresses);
	}

	private static void ensureTopic(String bootstrap, String topic) throws Exception {
		Properties properties = new Properties();
		properties.put("bootstrap.servers", bootstrap);
		try (AdminClient admin = AdminClient.create(properties)) {
			try {
				admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1))).all().get();
			} catch (Exception ignored) {
				// 이미 존재하는 테스트 토픽은 재사용한다.
			}
		}
	}

	private static KafkaConsumer<String, String> consumer(String bootstrap) {
		Properties properties = new Properties();
		properties.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
		properties.put(ConsumerConfig.GROUP_ID_CONFIG, "payment-outbox-test-" + UUID.randomUUID());
		properties.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest");
		properties.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
		properties.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
		return new KafkaConsumer<>(properties);
	}

	private static ConsumerRecord<String, String> awaitRecord(KafkaConsumer<String, String> consumer, String key) {
		long deadline = System.currentTimeMillis() + 20_000;
		while (System.currentTimeMillis() < deadline) {
			ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
			for (ConsumerRecord<String, String> record : records) {
				if (key.equals(record.key())) {
					return record;
				}
			}
		}
		throw new AssertionError("Kafka record was not consumed for key " + key);
	}
}
