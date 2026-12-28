package com.spark.backend_payment.adaptor.out.feign;

import com.spark.backend_payment.application.port.out.TradeQueryPort;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import feign.FeignException;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
public class PurchaseTradeQueryAdapter implements TradeQueryPort {

	private final PurchaseTradeFeignClient purchaseTradeFeignClient;

	public PurchaseTradeQueryAdapter(PurchaseTradeFeignClient purchaseTradeFeignClient) {
		this.purchaseTradeFeignClient = purchaseTradeFeignClient;
	}

	@Override
	public Optional<TradeSnapshot> findPayableTrade(
			UUID tradeUuid, UUID buyerUuid, String internalToken) {
		try {
			PurchaseTradeDetailResponse response =
					purchaseTradeFeignClient.getTradeDetail(tradeUuid, buyerUuid, internalToken);
			if (response == null || response.tradeId() == null) {
				return Optional.empty();
			}
			return Optional.of(toSnapshot(response));
		} catch (FeignException.NotFound exception) {
			return Optional.empty();
		} catch (FeignException.Forbidden exception) {
			throw new BusinessException(ErrorCode.FORBIDDEN);
		} catch (FeignException.Unauthorized exception) {
			throw new BusinessException(ErrorCode.UNAUTHORIZED);
		} catch (FeignException exception) {
			throw new BusinessException(ErrorCode.PURCHASE_SERVICE_UNAVAILABLE);
		}
	}

	private static TradeSnapshot toSnapshot(PurchaseTradeDetailResponse response) {
		return new TradeSnapshot(
				response.tradeId(),
				response.buyerId(),
				response.productId(),
				response.productTitle(),
				response.productPriceAmount(),
				response.deliveryFeeAmount(),
				response.phase(),
				response.paymentStatus(),
				response.paidAt(),
				response.paymentUuid());
	}
}
