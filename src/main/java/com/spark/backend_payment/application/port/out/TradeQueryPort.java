package com.spark.backend_payment.application.port.out;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

public interface TradeQueryPort {

	Optional<TradeSnapshot> findPayableTrade(UUID tradeUuid, UUID buyerUuid, String internalToken);

	record TradeSnapshot(
			UUID tradeUuid,
			UUID buyerUuid,
			UUID productUuid,
			String productTitle,
			BigDecimal productPriceAmount,
			BigDecimal deliveryFeeAmount,
			String phase,
			String paymentStatus,
			LocalDateTime paidAt,
			UUID paymentUuid) {}
}
