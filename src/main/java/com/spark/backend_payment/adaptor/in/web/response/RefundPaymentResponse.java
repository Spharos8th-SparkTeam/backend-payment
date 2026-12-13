package com.spark.backend_payment.adaptor.in.web.response;

import com.spark.backend_payment.application.port.in.RefundPaymentResult;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record RefundPaymentResponse(
		UUID paymentUuid,
		UUID refundUuid,
		String paymentStatus,
		String refundStatus,
		BigDecimal amount,
		String currencyCode,
		Instant completedAt) {

	public static RefundPaymentResponse from(RefundPaymentResult result) {
		return new RefundPaymentResponse(
				result.paymentUuid(),
				result.refundUuid(),
				result.paymentStatus(),
				result.refundStatus(),
				result.amount(),
				result.currencyCode(),
				result.completedAt());
	}
}
