package com.spark.backend_payment.application.port.in;

import java.time.Instant;
import java.util.UUID;

public interface GetPaymentDetailUseCase {

	PaymentDetailResult getPaymentDetail(UUID paymentUuid, UUID buyerUuid, Instant inquiredAt);
}
