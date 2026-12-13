package com.spark.backend_payment.application.port.in;

import java.util.UUID;

public interface CancelPaymentUseCase {

	CancelPaymentResult cancelPayment(UUID paymentUuid, UUID buyerUuid);
}
