package com.spark.backend_payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.spark.backend_payment.application.port.in.PaymentDetailResult;
import com.spark.backend_payment.application.port.out.PaymentLoad;
import com.spark.backend_payment.application.port.out.PaymentRefundRepositoryPort;
import com.spark.backend_payment.application.port.out.PaymentRepositoryPort;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.domain.exception.PaymentAccessDeniedException;
import com.spark.backend_payment.domain.model.CurrencyCode;
import com.spark.backend_payment.domain.model.Money;
import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentMethod;
import com.spark.backend_payment.domain.model.PaymentProvider;
import com.spark.backend_payment.domain.model.PaymentRefund;
import com.spark.backend_payment.domain.model.PaymentStatus;
import com.spark.backend_payment.domain.model.RefundStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class GetPaymentDetailServiceTest {

	private static final UUID PAYMENT_UUID = UUID.fromString("11111111-1111-1111-1111-111111111111");
	private static final UUID TRADE_UUID = UUID.fromString("22222222-2222-2222-2222-222222222222");
	private static final UUID BUYER_UUID = UUID.fromString("33333333-3333-3333-3333-333333333333");
	private static final UUID OTHER_BUYER_UUID = UUID.fromString("99999999-9999-9999-9999-999999999999");
	private static final UUID PRODUCT_UUID = UUID.fromString("44444444-4444-4444-4444-444444444444");
	private static final Instant INQUIRED_AT = Instant.parse("2026-12-05T10:00:00Z");
	private static final Instant CREATED_AT = Instant.parse("2026-01-01T00:00:00Z");
	private static final Instant APPROVED_AT = Instant.parse("2026-01-01T00:01:00Z");
	private static final Instant REFUNDED_AT = Instant.parse("2026-01-02T00:00:00Z");

	@Mock
	private PaymentRepositoryPort paymentRepositoryPort;

	@Mock
	private PaymentRefundRepositoryPort paymentRefundRepositoryPort;

	private GetPaymentDetailService service;

	@BeforeEach
	void setUp() {
		service = new GetPaymentDetailService(paymentRepositoryPort, paymentRefundRepositoryPort);
	}

	@Test
	@DisplayName("본인 결제를 조회하면 상세 결과를 반환한다")
	void returnsPaymentDetailForOwner() {
		Payment payment = restoredPayment(PaymentStatus.SUCCEEDED, APPROVED_AT, null);
		when(paymentRepositoryPort.findPaymentLoadByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(new PaymentLoad(payment, CREATED_AT)));
		when(paymentRefundRepositoryPort.findByPaymentUuid(PAYMENT_UUID)).thenReturn(List.of());

		PaymentDetailResult result = service.getPaymentDetail(PAYMENT_UUID, BUYER_UUID, INQUIRED_AT);

		assertThat(result.paymentUuid()).isEqualTo(PAYMENT_UUID);
		assertThat(result.tradeUuid()).isEqualTo(TRADE_UUID);
		assertThat(result.productUuid()).isEqualTo(PRODUCT_UUID);
		assertThat(result.productName()).isEqualTo("상품");
		assertThat(result.amount()).isEqualByComparingTo("25.00");
		assertThat(result.currencyCode()).isEqualTo("USD");
		assertThat(result.methodCode()).isEqualTo("CARD");
		assertThat(result.status()).isEqualTo("SUCCEEDED");
		assertThat(result.createdAt()).isEqualTo(CREATED_AT);
		assertThat(result.approvedAt()).isEqualTo(APPROVED_AT);
		assertThat(result.canceledAt()).isNull();
		assertThat(result.refundedAt()).isNull();
	}

	@Test
	@DisplayName("성공 환불이 있으면 completedAt을 refundedAt으로 반환한다")
	void mapsSucceededRefundCompletedAt() {
		Payment payment = restoredPayment(PaymentStatus.REFUNDED, APPROVED_AT, null);
		when(paymentRepositoryPort.findPaymentLoadByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(new PaymentLoad(payment, CREATED_AT)));
		when(paymentRefundRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(List.of(succeededRefund(REFUNDED_AT)));

		PaymentDetailResult result = service.getPaymentDetail(PAYMENT_UUID, BUYER_UUID, INQUIRED_AT);

		assertThat(result.refundedAt()).isEqualTo(REFUNDED_AT);
	}

	@Test
	@DisplayName("존재하지 않는 결제는 NOT_FOUND다")
	void missingPaymentReturnsNotFound() {
		when(paymentRepositoryPort.findPaymentLoadByPaymentUuid(PAYMENT_UUID)).thenReturn(Optional.empty());

		assertThatThrownBy(() -> service.getPaymentDetail(PAYMENT_UUID, BUYER_UUID, INQUIRED_AT))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.NOT_FOUND);
		verifyNoInteractions(paymentRefundRepositoryPort);
	}

	@Test
	@DisplayName("다른 회원의 결제 조회는 접근을 거부한다")
	void otherBuyerIsDenied() {
		Payment payment = restoredPayment(PaymentStatus.SUCCEEDED, APPROVED_AT, null);
		when(paymentRepositoryPort.findPaymentLoadByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(new PaymentLoad(payment, CREATED_AT)));

		assertThatThrownBy(() -> service.getPaymentDetail(PAYMENT_UUID, OTHER_BUYER_UUID, INQUIRED_AT))
				.isInstanceOf(PaymentAccessDeniedException.class);
		verifyNoInteractions(paymentRefundRepositoryPort);
	}

	@Test
	@DisplayName("createdAt이 조회 시점 기준 5년 초과면 NOT_FOUND다")
	void olderThanFiveYearsReturnsNotFound() {
		Instant createdAt = Instant.parse("2021-12-05T09:59:59Z");
		Payment payment = restoredPayment(PaymentStatus.SUCCEEDED, APPROVED_AT, null);
		when(paymentRepositoryPort.findPaymentLoadByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(new PaymentLoad(payment, createdAt)));

		assertThatThrownBy(() -> service.getPaymentDetail(PAYMENT_UUID, BUYER_UUID, INQUIRED_AT))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.NOT_FOUND);
		verifyNoInteractions(paymentRefundRepositoryPort);
	}

	@Test
	@DisplayName("createdAt이 조회 시점 기준 정확히 5년이면 조회된다")
	void exactlyFiveYearsIsAllowed() {
		Instant createdAt = Instant.parse("2021-12-05T10:00:00Z");
		Payment payment = restoredPayment(PaymentStatus.SUCCEEDED, APPROVED_AT, null);
		when(paymentRepositoryPort.findPaymentLoadByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(new PaymentLoad(payment, createdAt)));
		when(paymentRefundRepositoryPort.findByPaymentUuid(PAYMENT_UUID)).thenReturn(List.of());

		PaymentDetailResult result = service.getPaymentDetail(PAYMENT_UUID, BUYER_UUID, INQUIRED_AT);

		assertThat(result.createdAt()).isEqualTo(createdAt);
	}

	private static Payment restoredPayment(
			PaymentStatus status, Instant approvedAt, Instant canceledAt) {
		return Payment.restore(
				PAYMENT_UUID,
				TRADE_UUID,
				BUYER_UUID,
				PRODUCT_UUID,
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				PaymentMethod.CARD,
				PaymentProvider.STRIPE,
				"상품",
				"TERMS",
				"v1",
				CREATED_AT,
				"idem-1",
				status,
				null,
				"pi_1",
				"ch_1",
				approvedAt,
				null,
				canceledAt,
				null,
				null);
	}

	private static PaymentRefund succeededRefund(Instant completedAt) {
		return PaymentRefund.restore(
				UUID.fromString("55555555-5555-5555-5555-555555555555"),
				PAYMENT_UUID,
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				"환불",
				"refund-idem-1",
				RefundStatus.SUCCEEDED,
				"re_1",
				null,
				completedAt,
				null);
	}
}
