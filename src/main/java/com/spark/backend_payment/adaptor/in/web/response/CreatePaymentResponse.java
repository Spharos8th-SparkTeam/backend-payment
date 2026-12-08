package com.spark.backend_payment.adaptor.in.web.response;

import com.spark.backend_payment.application.port.in.CreatePaymentResult;
import java.math.BigDecimal;
import java.util.UUID;

public record CreatePaymentResponse(
		UUID paymentUuid,
		UUID tradeUuid,
		BigDecimal amount,
		String currencyCode,
		String status,
		String checkoutUrl) {

	public static CreatePaymentResponse from(CreatePaymentResult result) {
		return new CreatePaymentResponse(
				result.paymentUuid(),
				result.tradeUuid(),
				result.amount(),
				result.currencyCode(),
				result.status(),
				result.checkoutUrl());
	}
}
