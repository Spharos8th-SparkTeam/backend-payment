package com.spark.backend_payment.application.port.in;

import java.math.BigDecimal;
import java.util.UUID;

public record CreatePaymentResult(
		UUID paymentUuid,
		UUID tradeUuid,
		BigDecimal amount,
		String currencyCode,
		String status,
		String checkoutUrl,
		boolean reused) {}
