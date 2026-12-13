package com.spark.backend_payment.adaptor.in.web.response;

import com.spark.backend_payment.application.port.in.CancelPaymentResult;
import java.time.Instant;
import java.util.UUID;

public record CancelPaymentResponse(UUID paymentUuid, String status, Instant canceledAt) {

	public static CancelPaymentResponse from(CancelPaymentResult result) {
		return new CancelPaymentResponse(result.paymentUuid(), result.status(), result.canceledAt());
	}
}
