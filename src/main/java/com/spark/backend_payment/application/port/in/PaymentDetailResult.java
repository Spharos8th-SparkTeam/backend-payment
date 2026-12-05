package com.spark.backend_payment.application.port.in;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record PaymentDetailResult(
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
		Instant refundedAt) {}
