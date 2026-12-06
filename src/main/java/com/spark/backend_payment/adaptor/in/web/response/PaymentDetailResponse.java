package com.spark.backend_payment.adaptor.in.web.response;

import com.spark.backend_payment.application.port.in.PaymentDetailResult;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record PaymentDetailResponse(
		UUID paymentUuid,
		UUID tradeUuid,
		UUID productUuid,
		String productName,
		BigDecimal amount,
		String currencyCode,
		String methodCode,
		String status,
		Instant createdAt,
		Instant approvedAt,
		Instant canceledAt,
		Instant refundedAt) {

	public static PaymentDetailResponse from(PaymentDetailResult result) {
		return new PaymentDetailResponse(
				result.paymentUuid(),
				result.tradeUuid(),
				result.productUuid(),
				result.productName(),
				result.amount(),
				result.currencyCode(),
				result.methodCode(),
				result.status(),
				result.createdAt(),
				result.approvedAt(),
				result.canceledAt(),
				result.refundedAt());
	}
}
