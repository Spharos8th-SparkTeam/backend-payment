package com.spark.backend_payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.spark.backend_payment.application.port.in.RefundDetailResult;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class GetRefundDetailServiceTest {

	private static final UUID PAYMENT_UUID = UUID.fromString("11111111-1111-1111-1111-111111111111");
	private static final UUID TRADE_UUID = UUID.fromString("22222222-2222-2222-2222-222222222222");
	private static final UUID BUYER_UUID = UUID.fromString("33333333-3333-3333-3333-333333333333");
	private static final UUID OTHER_BUYER_UUID = UUID.fromString("99999999-9999-9999-9999-999999999999");
	private static final UUID PRODUCT_UUID = UUID.fromString("44444444-4444-4444-4444-444444444444");
	private static final UUID REFUND_UUID = UUID.fromString("55555555-5555-5555-5555-555555555555");
	private static final UUID OLDER_REFUND_UUID = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
	private static final UUID SMALLER_REFUND_UUID = UUID.fromString("11111111-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
	private static final UUID LARGER_REFUND_UUID = UUID.fromString("ffffffff-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
	private static final Instant CREATED_AT = Instant.parse("2026-01-01T00:00:00Z");
	private static final Instant APPROVED_AT = Instant.parse("2026-01-01T00:01:00Z");
	private static final Instant REQUESTED_AT = Instant.parse("2026-01-02T00:00:00Z");
	private static final Instant LATER_REQUESTED_AT = Instant.parse("2026-01-03T00:00:00Z");
	private static final Instant COMPLETED_AT = Instant.parse("2026-01-02T00:01:00Z");
	private static final String BUYER_REASON = "구매자 환불 요청 사유";

	@Mock
	private PaymentRepositoryPort paymentRepositoryPort;

	@Mock
	private PaymentRefundRepositoryPort paymentRefundRepositoryPort;

	private GetRefundDetailService service;

	@BeforeEach
	void setUp() {
		service = new GetRefundDetailService(paymentRepositoryPort, paymentRefundRepositoryPort);
	}

	@Test
	@DisplayName("본인 결제의 최신 환불 상세를 반환한다")
	void returnsLatestRefundDetailForOwner() {
		stubOwnedPayment();
		when(paymentRefundRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(List.of(succeededRefund(REFUND_UUID, REQUESTED_AT, COMPLETED_AT, BUYER_REASON)));

		RefundDetailResult result = service.getRefundDetail(PAYMENT_UUID, BUYER_UUID);

		assertThat(result.refundUuid()).isEqualTo(REFUND_UUID);
		assertThat(result.paymentUuid()).isEqualTo(PAYMENT_UUID);
		assertThat(result.refundAmount()).isEqualByComparingTo("25.00");
		assertThat(result.currencyCode()).isEqualTo("USD");
		assertThat(result.refundStatus()).isEqualTo("SUCCEEDED");
		assertThat(result.reason()).isEqualTo(BUYER_REASON);
		assertThat(result.requestedAt()).isEqualTo(REQUESTED_AT);
		assertThat(result.refundedAt()).isEqualTo(COMPLETED_AT);
	}

	@Test
	@DisplayName("구매자가 입력한 환불 요청 사유를 반환한다")
	void returnsBuyerRefundReason() {
		stubOwnedPayment();
		when(paymentRefundRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(List.of(readyRefund(REFUND_UUID, REQUESTED_AT, "단순 변심")));

		RefundDetailResult result = service.getRefundDetail(PAYMENT_UUID, BUYER_UUID);

		assertThat(result.reason()).isEqualTo("단순 변심");
	}

	@ParameterizedTest
	@EnumSource(RefundStatus.class)
	@DisplayName("READY, PROCESSING, SUCCEEDED, FAILED 환불을 모두 조회한다")
	void returnsRefundForEveryStatus(RefundStatus status) {
		stubOwnedPayment();
		Instant completedAt = status == RefundStatus.SUCCEEDED ? COMPLETED_AT : null;
		when(paymentRefundRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(List.of(refund(REFUND_UUID, status, REQUESTED_AT, completedAt, BUYER_REASON, null)));

		RefundDetailResult result = service.getRefundDetail(PAYMENT_UUID, BUYER_UUID);

		assertThat(result.refundStatus()).isEqualTo(status.name());
		if (status == RefundStatus.SUCCEEDED) {
			assertThat(result.refundedAt()).isEqualTo(COMPLETED_AT);
		} else {
			assertThat(result.refundedAt()).isNull();
		}
	}

	@Test
	@DisplayName("여러 환불 시도가 있으면 createdAt이 가장 늦은 요청을 반환한다")
	void returnsMostRecentRefundAttempt() {
		stubOwnedPayment();
		PaymentRefund older = refund(
				OLDER_REFUND_UUID, RefundStatus.FAILED, REQUESTED_AT, null, "이전 실패", "provider failed");
		PaymentRefund latest = refund(
				REFUND_UUID, RefundStatus.PROCESSING, LATER_REQUESTED_AT, null, BUYER_REASON, null);
		when(paymentRefundRepositoryPort.findByPaymentUuid(PAYMENT_UUID)).thenReturn(List.of(older, latest));

		RefundDetailResult result = service.getRefundDetail(PAYMENT_UUID, BUYER_UUID);

		assertThat(result.refundUuid()).isEqualTo(REFUND_UUID);
		assertThat(result.refundStatus()).isEqualTo("PROCESSING");
		assertThat(result.requestedAt()).isEqualTo(LATER_REQUESTED_AT);
	}

	@Test
	@DisplayName("이전 SUCCEEDED보다 최신 FAILED 요청을 우선 반환한다")
	void prefersNewerFailedOverOlderSucceeded() {
		stubOwnedPayment();
		PaymentRefund olderSucceeded =
				succeededRefund(OLDER_REFUND_UUID, REQUESTED_AT, COMPLETED_AT, "이전 성공");
		PaymentRefund newerFailed = refund(
				REFUND_UUID, RefundStatus.FAILED, LATER_REQUESTED_AT, null, BUYER_REASON, "stripe failed");
		when(paymentRefundRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(List.of(olderSucceeded, newerFailed));

		RefundDetailResult result = service.getRefundDetail(PAYMENT_UUID, BUYER_UUID);

		assertThat(result.refundUuid()).isEqualTo(REFUND_UUID);
		assertThat(result.refundStatus()).isEqualTo("FAILED");
		assertThat(result.refundedAt()).isNull();
	}

	@Test
	@DisplayName("이전 SUCCEEDED보다 최신 PROCESSING 요청을 우선 반환한다")
	void prefersNewerProcessingOverOlderSucceeded() {
		stubOwnedPayment();
		PaymentRefund olderSucceeded =
				succeededRefund(OLDER_REFUND_UUID, REQUESTED_AT, COMPLETED_AT, "이전 성공");
		PaymentRefund newerProcessing =
				refund(REFUND_UUID, RefundStatus.PROCESSING, LATER_REQUESTED_AT, null, BUYER_REASON, null);
		when(paymentRefundRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(List.of(olderSucceeded, newerProcessing));

		RefundDetailResult result = service.getRefundDetail(PAYMENT_UUID, BUYER_UUID);

		assertThat(result.refundUuid()).isEqualTo(REFUND_UUID);
		assertThat(result.refundStatus()).isEqualTo("PROCESSING");
		assertThat(result.refundedAt()).isNull();
	}

	@Test
	@DisplayName("createdAt이 같으면 refundUuid 문자열 내림차순으로 결과를 고정한다")
	void tiesOnCreatedAtUseRefundUuidDescending() {
		stubOwnedPayment();
		PaymentRefund smaller = refund(
				SMALLER_REFUND_UUID, RefundStatus.FAILED, REQUESTED_AT, null, "작은 UUID", "failed");
		PaymentRefund larger = refund(
				LARGER_REFUND_UUID, RefundStatus.READY, REQUESTED_AT, null, BUYER_REASON, null);
		when(paymentRefundRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(List.of(smaller, larger));

		RefundDetailResult first = service.getRefundDetail(PAYMENT_UUID, BUYER_UUID);
		when(paymentRefundRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(List.of(larger, smaller));
		RefundDetailResult second = service.getRefundDetail(PAYMENT_UUID, BUYER_UUID);

		assertThat(first.refundUuid()).isEqualTo(LARGER_REFUND_UUID);
		assertThat(second.refundUuid()).isEqualTo(LARGER_REFUND_UUID);
		assertThat(first.reason()).isEqualTo(BUYER_REASON);
	}

	@Test
	@DisplayName("사후 실패로 복구된 환불은 refundedAt이 null이다")
	void recoveredFailedRefundHasNullRefundedAt() {
		stubOwnedPayment();
		PaymentRefund recovered = PaymentRefund.restore(
				REFUND_UUID,
				PAYMENT_UUID,
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				BUYER_REASON,
				"refund-idem-1",
				RefundStatus.SUCCEEDED,
				"re_1",
				null,
				COMPLETED_AT,
				REQUESTED_AT);
		recovered.failAfterSucceeded("stripe post-success failure", "re_1");
		when(paymentRefundRepositoryPort.findByPaymentUuid(PAYMENT_UUID)).thenReturn(List.of(recovered));

		RefundDetailResult result = service.getRefundDetail(PAYMENT_UUID, BUYER_UUID);

		assertThat(result.refundStatus()).isEqualTo("FAILED");
		assertThat(result.refundedAt()).isNull();
		assertThat(result.reason()).isEqualTo(BUYER_REASON);
	}

	@Test
	@DisplayName("다른 회원의 환불 조회는 접근을 거부하고 환불을 조회하지 않는다")
	void otherBuyerIsDeniedBeforeRefundLookup() {
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(restoredPayment(PaymentStatus.SUCCEEDED)));

		assertThatThrownBy(() -> service.getRefundDetail(PAYMENT_UUID, OTHER_BUYER_UUID))
				.isInstanceOf(PaymentAccessDeniedException.class);
		verifyNoInteractions(paymentRefundRepositoryPort);
	}

	@Test
	@DisplayName("존재하지 않는 결제는 NOT_FOUND다")
	void missingPaymentReturnsNotFound() {
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID)).thenReturn(Optional.empty());

		assertThatThrownBy(() -> service.getRefundDetail(PAYMENT_UUID, BUYER_UUID))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.NOT_FOUND);
		verifyNoInteractions(paymentRefundRepositoryPort);
	}

	@Test
	@DisplayName("환불 내역이 없으면 NOT_FOUND다")
	void missingRefundReturnsNotFound() {
		stubOwnedPayment();
		when(paymentRefundRepositoryPort.findByPaymentUuid(PAYMENT_UUID)).thenReturn(List.of());

		assertThatThrownBy(() -> service.getRefundDetail(PAYMENT_UUID, BUYER_UUID))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.NOT_FOUND);
	}

	@Test
	@DisplayName("환불 상세 조회는 결제 보존 기간 검증용 조회를 사용하지 않는다")
	void doesNotLoadPaymentForRetentionCheck() {
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(restoredPayment(PaymentStatus.REFUNDED)));
		when(paymentRefundRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(List.of(succeededRefund(REFUND_UUID, REQUESTED_AT, COMPLETED_AT, BUYER_REASON)));

		RefundDetailResult result = service.getRefundDetail(PAYMENT_UUID, BUYER_UUID);

		assertThat(result.refundUuid()).isEqualTo(REFUND_UUID);
		verify(paymentRepositoryPort, never()).findPaymentLoadByPaymentUuid(PAYMENT_UUID);
	}

	private void stubOwnedPayment() {
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(restoredPayment(PaymentStatus.SUCCEEDED)));
	}

	private static Payment restoredPayment(PaymentStatus status) {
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
				APPROVED_AT,
				null,
				null,
				null,
				null);
	}

	private static PaymentRefund succeededRefund(
			UUID refundUuid, Instant createdAt, Instant completedAt, String reason) {
		return refund(refundUuid, RefundStatus.SUCCEEDED, createdAt, completedAt, reason, null);
	}

	private static PaymentRefund readyRefund(UUID refundUuid, Instant createdAt, String reason) {
		return refund(refundUuid, RefundStatus.READY, createdAt, null, reason, null);
	}

	private static PaymentRefund refund(
			UUID refundUuid,
			RefundStatus status,
			Instant createdAt,
			Instant completedAt,
			String reason,
			String failureReason) {
		return PaymentRefund.restore(
				refundUuid,
				PAYMENT_UUID,
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				reason,
				"refund-idem-" + refundUuid,
				status,
				status == RefundStatus.READY ? null : "re_" + refundUuid,
				failureReason,
				completedAt,
				createdAt);
	}
}
