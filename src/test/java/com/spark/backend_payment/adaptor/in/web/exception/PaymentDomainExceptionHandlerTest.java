package com.spark.backend_payment.adaptor.in.web.exception;

import static org.assertj.core.api.Assertions.assertThat;

import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.common.error.ErrorResponseDTO;
import com.spark.backend_payment.domain.exception.ActivePaymentExistsException;
import com.spark.backend_payment.domain.exception.ConcurrentPaymentUpdateException;
import com.spark.backend_payment.domain.exception.IdempotencyKeyConflictException;
import com.spark.backend_payment.domain.exception.InvalidMoneyException;
import com.spark.backend_payment.domain.exception.InvalidPaymentStateTransitionException;
import com.spark.backend_payment.domain.exception.PaymentAccessDeniedException;
import com.spark.backend_payment.domain.exception.PaymentAmountMismatchException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

class PaymentDomainExceptionHandlerTest {

	private PaymentDomainExceptionHandler handler;

	@BeforeEach
	void setUp() {
		handler = new PaymentDomainExceptionHandler();
	}

	@Test
	@DisplayName("결제 접근 거부는 PAYMENT_ACCESS_DENIED로 매핑한다")
	void paymentAccessDeniedMapsToForbidden() {
		ResponseEntity<ErrorResponseDTO> response =
				handler.handleAccessDenied(new PaymentAccessDeniedException("denied"));

		assertErrorResponse(response, ErrorCode.PAYMENT_ACCESS_DENIED, 403);
	}

	@Test
	@DisplayName("결제 금액 불일치는 PAYMENT_AMOUNT_MISMATCH로 매핑한다")
	void paymentAmountMismatchMapsToDedicatedErrorCode() {
		ResponseEntity<ErrorResponseDTO> response = handler.handleAmountMismatch(
				new PaymentAmountMismatchException("amount mismatch"));

		assertErrorResponse(response, ErrorCode.PAYMENT_AMOUNT_MISMATCH, 400);
	}

	@Test
	@DisplayName("결제 상태 전이 거절은 INVALID_PAYMENT_STATE로 매핑한다")
	void invalidPaymentStateMapsToDedicatedErrorCode() {
		ResponseEntity<ErrorResponseDTO> response = handler.handleInvalidTransition(
				new InvalidPaymentStateTransitionException("invalid transition"));

		assertErrorResponse(response, ErrorCode.INVALID_PAYMENT_STATE, 409);
	}

	@Test
	@DisplayName("동시 상태 갱신 충돌은 INVALID_PAYMENT_STATE로 매핑한다")
	void concurrentPaymentUpdateMapsToInvalidPaymentState() {
		ResponseEntity<ErrorResponseDTO> response = handler.handleConcurrentUpdate(
				new ConcurrentPaymentUpdateException("concurrent update"));

		assertErrorResponse(response, ErrorCode.INVALID_PAYMENT_STATE, 409);
	}

	@Test
	@DisplayName("멱등 키 충돌은 IDEMPOTENCY_KEY_CONFLICT로 매핑한다")
	void idempotencyKeyConflictMapsToDedicatedErrorCode() {
		ResponseEntity<ErrorResponseDTO> response = handler.handleIdempotencyConflict(
				new IdempotencyKeyConflictException("idempotency conflict"));

		assertErrorResponse(response, ErrorCode.IDEMPOTENCY_KEY_CONFLICT, 409);
	}

	@Test
	@DisplayName("활성 결제 중복은 ACTIVE_PAYMENT_EXISTS로 매핑한다")
	void activePaymentExistsMapsToDedicatedErrorCode() {
		ResponseEntity<ErrorResponseDTO> response = handler.handleActivePaymentExists(
				new ActivePaymentExistsException("active payment exists"));

		assertErrorResponse(response, ErrorCode.ACTIVE_PAYMENT_EXISTS, 409);
	}

	@Test
	@DisplayName("그 외 결제 도메인 예외는 INVALID_PAYMENT_REQUEST로 매핑한다")
	void otherPaymentDomainExceptionMapsToInvalidPaymentRequest() {
		ResponseEntity<ErrorResponseDTO> response =
				handler.handleDomain(new InvalidMoneyException("invalid money"));

		assertErrorResponse(response, ErrorCode.INVALID_PAYMENT_REQUEST, 400);
	}

	private void assertErrorResponse(
			ResponseEntity<ErrorResponseDTO> response, ErrorCode errorCode, int httpStatus) {
		assertThat(response.getStatusCode().value()).isEqualTo(httpStatus);
		assertThat(response.getBody()).isNotNull();
		assertThat(response.getBody().getStatus()).isEqualTo(httpStatus);
		assertThat(response.getBody().getCode()).isEqualTo(errorCode.getCode());
		assertThat(response.getBody().getMessage()).isEqualTo(errorCode.getMessage());
		assertThat(response.getBody().getTimestamp()).isNotNull();
	}
}
