package com.spark.backend_payment.adaptor.in.web.response;

import com.spark.backend_payment.application.port.in.RefundDetailResult;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record RefundDetailResponse(
		UUID refundUuid,
		UUID paymentUuid,
		BigDecimal refundAmount,
		String currencyCode,
		String refundStatus,
		String reason,
		Instant requestedAt,
		Instant refundedAt) {

	public static RefundDetailResponse from(RefundDetailResult result) {
		return new RefundDetailResponse(
				result.refundUuid(),
				result.paymentUuid(),
				result.refundAmount(),
				result.currencyCode(),
				result.refundStatus(),
				result.reason(),
				result.requestedAt(),
				result.refundedAt());
	}
}
