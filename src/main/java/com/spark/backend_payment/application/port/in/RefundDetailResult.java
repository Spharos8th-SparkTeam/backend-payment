package com.spark.backend_payment.application.port.in;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record RefundDetailResult(
		UUID refundUuid,
		UUID paymentUuid,
		BigDecimal refundAmount,
		String currencyCode,
		String refundStatus,
		String reason,
		Instant requestedAt,
		Instant refundedAt) {}
