package com.spark.backend_payment.adaptor.out.kafka;

import com.spark.backend_payment.application.port.out.event.PaymentEventPublishResult;
import com.spark.backend_payment.application.port.out.event.PaymentEventPublisherPort;
import com.spark.backend_payment.config.PaymentEventProperties;
import java.util.concurrent.TimeUnit;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;

@Component
public class KafkaPaymentEventPublisher implements PaymentEventPublisherPort {

	private final KafkaTemplate<String, String> kafkaTemplate;
	private final PaymentEventProperties paymentEventProperties;

	public KafkaPaymentEventPublisher(
			KafkaTemplate<String, String> kafkaTemplate, PaymentEventProperties paymentEventProperties) {
		this.kafkaTemplate = kafkaTemplate;
		this.paymentEventProperties = paymentEventProperties;
	}

	@Override
	public PaymentEventPublishResult publish(String messageKey, String payload) {
		try {
			SendResult<String, String> result = kafkaTemplate
					.send(paymentEventProperties.getTopic(), messageKey, payload)
					.get(paymentEventProperties.getAckTimeoutSeconds(), TimeUnit.SECONDS);
			if (result == null || result.getRecordMetadata() == null) {
				return PaymentEventPublishResult.failure("Kafka ACK metadata missing");
			}
			return PaymentEventPublishResult.success();
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			return PaymentEventPublishResult.failure("Kafka publish interrupted");
		} catch (Exception exception) {
			String message = exception.getMessage();
			if (message == null || message.isBlank()) {
				message = exception.getClass().getSimpleName();
			}
			return PaymentEventPublishResult.failure(message);
		}
	}
}
