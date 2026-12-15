package com.spark.backend_payment.adaptor.out.feign;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.spark.backend_payment.application.port.out.TradePaymentBoundPort;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import feign.FeignException;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
public class PurchaseTradePaymentBoundAdapter implements TradePaymentBoundPort {

	private static final int PURCHASE_BUYER_ADDRESS_REQUIRED_CODE = 4911;
	private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

	private final PurchaseTradeFeignClient purchaseTradeFeignClient;

	public PurchaseTradePaymentBoundAdapter(PurchaseTradeFeignClient purchaseTradeFeignClient) {
		this.purchaseTradeFeignClient = purchaseTradeFeignClient;
	}

	@Override
	public void bindPayment(
			UUID tradeUuid,
			UUID buyerUuid,
			String internalToken,
			UUID paymentUuid,
			UUID previousPaymentUuid) {
		try {
			purchaseTradeFeignClient.bindPayment(
					tradeUuid,
					buyerUuid,
					internalToken,
					new PurchaseTradePaymentBoundRequest(paymentUuid, previousPaymentUuid));
		} catch (FeignException.NotFound exception) {
			throw new BusinessException(ErrorCode.TRADE_NOT_FOUND);
		} catch (FeignException.Forbidden exception) {
			throw new BusinessException(ErrorCode.FORBIDDEN);
		} catch (FeignException.Unauthorized exception) {
			throw new BusinessException(ErrorCode.UNAUTHORIZED);
		} catch (FeignException.Conflict | FeignException.BadRequest exception) {
			if (isBuyerAddressRequired(exception)) {
				throw new BusinessException(ErrorCode.TRADE_BUYER_ADDRESS_REQUIRED);
			}
			throw new BusinessException(ErrorCode.TRADE_NOT_PAYABLE);
		} catch (FeignException exception) {
			throw new BusinessException(ErrorCode.PURCHASE_SERVICE_UNAVAILABLE);
		}
	}

	private static boolean isBuyerAddressRequired(FeignException exception) {
		String body = exception.contentUTF8();
		if (body == null || body.isBlank()) {
			return false;
		}
		try {
			JsonNode code = OBJECT_MAPPER.readTree(body).path("code");
			return code.isNumber() && code.asInt() == PURCHASE_BUYER_ADDRESS_REQUIRED_CODE;
		} catch (Exception parseFailed) {
			return false;
		}
	}
}
