package com.spark.backend_payment.application.port.out.event;

public record PaymentEventPublishResult(boolean acknowledged, String failureMessage) {

	public static PaymentEventPublishResult success() {
		return new PaymentEventPublishResult(true, null);
	}

	public static PaymentEventPublishResult failure(String failureMessage) {
		return new PaymentEventPublishResult(false, failureMessage);
	}
}
