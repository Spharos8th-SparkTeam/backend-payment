package com.spark.backend_payment.application.port.in;

public interface HandleStripeWebhookUseCase {

	void handleWebhook(String payload, String stripeSignature);
}
