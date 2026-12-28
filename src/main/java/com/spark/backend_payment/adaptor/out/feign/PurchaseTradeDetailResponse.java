package com.spark.backend_payment.adaptor.out.feign;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

public record PurchaseTradeDetailResponse(
		UUID tradeId,
		UUID productId,
		UUID sellerId,
		UUID buyerId,
		String phase,
		String paymentStatus,
		UUID paymentUuid,
		String productTitle,
		BigDecimal productPriceAmount,
		BigDecimal deliveryFeeAmount,
		LocalDateTime paidAt) {}
