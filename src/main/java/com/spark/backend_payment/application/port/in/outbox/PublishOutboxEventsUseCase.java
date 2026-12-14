package com.spark.backend_payment.application.port.in.outbox;

public interface PublishOutboxEventsUseCase {

	int publishAvailableEvents();
}
