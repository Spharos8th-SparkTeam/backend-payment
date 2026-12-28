package com.spark.backend_payment.adaptor.out.feign;

import java.util.UUID;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;

@FeignClient(name = "backend-purchase-delivery", contextId = "purchaseTradeFeignClient")
public interface PurchaseTradeFeignClient {

	@GetMapping("/api/v1/orders/{tradeId}")
	PurchaseTradeDetailResponse getTradeDetail(
			@PathVariable("tradeId") UUID tradeId,
			@RequestHeader("X-Member-UUID") UUID memberUuid,
			@RequestHeader("X-Internal-Token") String internalToken);

	@PostMapping("/api/v1/internal/orders/{tradeId}/payment-bound")
	void bindPayment(
			@PathVariable("tradeId") UUID tradeId,
			@RequestHeader("X-Member-UUID") UUID memberUuid,
			@RequestHeader("X-Internal-Token") String internalToken,
			@RequestBody PurchaseTradePaymentBoundRequest request);
}
