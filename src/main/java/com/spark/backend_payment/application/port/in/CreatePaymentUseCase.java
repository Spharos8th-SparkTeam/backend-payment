package com.spark.backend_payment.application.port.in;

import com.spark.backend_payment.domain.model.PaymentMethod;
import java.util.UUID;

public interface CreatePaymentUseCase {

	CreatePaymentResult createPayment(CreatePaymentCommand command);

	record CreatePaymentCommand(
			UUID buyerUuid,
			String internalToken,
			String idempotencyKey,
			UUID tradeUuid,
			PaymentMethod method,
			String termsCode,
			String termsVersion,
			boolean termsAgreed) {}
}
