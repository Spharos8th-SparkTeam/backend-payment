package com.spark.backend_payment.adaptor.out.feign;

import java.util.UUID;

public record PurchaseTradePaymentBoundRequest(UUID paymentUuid, UUID previousPaymentUuid) {}
