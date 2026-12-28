package com.spark.backend_payment.adaptor.out.feign;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import feign.FeignException;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class PurchaseTradePaymentBoundAdapterTest {

	private static final UUID TRADE = UUID.fromString("22222222-2222-2222-2222-222222222222");
	private static final UUID BUYER = UUID.fromString("11111111-1111-1111-1111-111111111111");
	private static final UUID PAYMENT = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");

	@Mock
	private PurchaseTradeFeignClient purchaseTradeFeignClient;

	@InjectMocks
	private PurchaseTradePaymentBoundAdapter adapter;

	@Test
	@DisplayName("구매 서비스 4911은 배송지 누락 오류로 구분한다")
	void mapsBuyerAddressRequiredSeparately() {
		FeignException.Conflict conflict = mock(FeignException.Conflict.class);
		when(conflict.contentUTF8())
				.thenReturn(
						"{\"status\":409,\"code\":4911,\"message\":\"결제 연결 전 구매자 배송지를 저장해야 합니다\"}");
		doThrow(conflict).when(purchaseTradeFeignClient).bindPayment(any(), any(), any(), any());

		assertThatThrownBy(() -> adapter.bindPayment(TRADE, BUYER, "internal-token", PAYMENT, null))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.TRADE_BUYER_ADDRESS_REQUIRED);
	}

	@Test
	@DisplayName("구매 서비스의 다른 409 응답은 TRADE_NOT_PAYABLE을 유지한다")
	void keepsTradeNotPayableForOtherConflict() {
		FeignException.Conflict conflict = mock(FeignException.Conflict.class);
		when(conflict.contentUTF8())
				.thenReturn("{\"status\":409,\"code\":4903,\"message\":\"결제할 수 없는 거래 상태입니다\"}");
		doThrow(conflict).when(purchaseTradeFeignClient).bindPayment(any(), any(), any(), any());

		assertThatThrownBy(() -> adapter.bindPayment(TRADE, BUYER, "internal-token", PAYMENT, null))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.TRADE_NOT_PAYABLE);
	}

	@Test
	@DisplayName("본문을 읽을 수 없는 409 응답은 TRADE_NOT_PAYABLE을 유지한다")
	void keepsTradeNotPayableWhenConflictBodyIsUnreadable() {
		FeignException.Conflict conflict = mock(FeignException.Conflict.class);
		when(conflict.contentUTF8()).thenReturn("not-json");
		doThrow(conflict).when(purchaseTradeFeignClient).bindPayment(any(), any(), any(), any());

		assertThatThrownBy(() -> adapter.bindPayment(TRADE, BUYER, "internal-token", PAYMENT, null))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.TRADE_NOT_PAYABLE);
	}

	@Test
	@DisplayName("구매 서비스 통신 장애는 PURCHASE_SERVICE_UNAVAILABLE을 유지한다")
	void keepsPurchaseServiceUnavailable() {
		FeignException unavailable = mock(FeignException.class);
		doThrow(unavailable).when(purchaseTradeFeignClient).bindPayment(any(), any(), any(), any());

		assertThatThrownBy(() -> adapter.bindPayment(TRADE, BUYER, "internal-token", PAYMENT, null))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.PURCHASE_SERVICE_UNAVAILABLE);
	}
}
