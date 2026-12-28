package com.spark.backend_payment.application.port.out;

import java.util.UUID;

public interface TradePaymentBoundPort {

	void bindPayment(
			UUID tradeUuid,
			UUID buyerUuid,
			String internalToken,
			UUID paymentUuid,
			UUID previousPaymentUuid);
}
