package com.spark.backend_payment.application.port.in;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record RefundPaymentResult(
		UUID paymentUuid,
		UUID refundUuid,
		String paymentStatus,
		String refundStatus,
		BigDecimal amount,
		String currencyCode,
		Instant completedAt) {}
