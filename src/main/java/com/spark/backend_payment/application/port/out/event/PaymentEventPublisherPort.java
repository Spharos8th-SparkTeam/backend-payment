package com.spark.backend_payment.application.port.out.event;

public interface PaymentEventPublisherPort {

	PaymentEventPublishResult publish(String messageKey, String payload);
}
