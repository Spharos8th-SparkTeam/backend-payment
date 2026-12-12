package com.spark.backend_payment.adaptor.in.scheduler;

import com.spark.backend_payment.application.port.in.outbox.PublishOutboxEventsUseCase;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(
		name = "payment.events.outbox.scheduler-enabled",
		havingValue = "true",
		matchIfMissing = true)
public class OutboxEventScheduler {

	private final PublishOutboxEventsUseCase publishOutboxEventsUseCase;
	private final AtomicBoolean running = new AtomicBoolean(false);

	public OutboxEventScheduler(PublishOutboxEventsUseCase publishOutboxEventsUseCase) {
		this.publishOutboxEventsUseCase = publishOutboxEventsUseCase;
	}

	@Scheduled(fixedDelay = 2000)
	public void publishOutboxEvents() {
		if (!running.compareAndSet(false, true)) {
			return;
		}
		try {
			publishOutboxEventsUseCase.publishAvailableEvents();
		} finally {
			running.set(false);
		}
	}
}
