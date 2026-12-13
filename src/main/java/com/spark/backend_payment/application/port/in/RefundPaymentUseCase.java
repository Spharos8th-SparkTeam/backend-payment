package com.spark.backend_payment.application.port.in;

import java.util.UUID;

public interface RefundPaymentUseCase {

	RefundPaymentResult refundPayment(
			UUID paymentUuid, UUID buyerUuid, String reason, String idempotencyKey);
}
