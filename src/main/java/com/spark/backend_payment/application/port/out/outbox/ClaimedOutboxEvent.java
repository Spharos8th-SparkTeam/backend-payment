package com.spark.backend_payment.application.port.out.outbox;

import java.util.UUID;

public record ClaimedOutboxEvent(
		UUID eventId,
		UUID claimToken,
		String partitionKey,
		String payload,
		int retryCount,
		boolean publishRequired) {}
