package com.spark.backend_payment.domain.model;

public enum OutboxEventStatus {
	PENDING,
	PUBLISHING,
	PUBLISHED,
	FAILED
}
