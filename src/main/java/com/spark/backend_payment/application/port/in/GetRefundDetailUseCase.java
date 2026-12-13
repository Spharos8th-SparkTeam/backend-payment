package com.spark.backend_payment.application.port.in;

import java.util.UUID;

public interface GetRefundDetailUseCase {

	RefundDetailResult getRefundDetail(UUID paymentUuid, UUID buyerUuid);
}
