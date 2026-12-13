package com.spark.backend_payment.adaptor.in.web.exception;

import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.common.error.ErrorResponseDTO;
import com.spark.backend_payment.domain.exception.ActivePaymentExistsException;
import com.spark.backend_payment.domain.exception.ConcurrentPaymentUpdateException;
import com.spark.backend_payment.domain.exception.ConcurrentRefundUpdateException;
import com.spark.backend_payment.domain.exception.IdempotencyKeyConflictException;
import com.spark.backend_payment.domain.exception.InvalidPaymentStateTransitionException;
import com.spark.backend_payment.domain.exception.PaymentAccessDeniedException;
import com.spark.backend_payment.domain.exception.PaymentAmountMismatchException;
import com.spark.backend_payment.domain.exception.PaymentDomainException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@Slf4j
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice
public class PaymentDomainExceptionHandler {

	@ExceptionHandler(PaymentAccessDeniedException.class)
	public ResponseEntity<ErrorResponseDTO> handleAccessDenied(PaymentAccessDeniedException exception) {
		log.warn("결제 접근 거부");
		return buildErrorResponse(ErrorCode.PAYMENT_ACCESS_DENIED);
	}

	@ExceptionHandler(PaymentAmountMismatchException.class)
	public ResponseEntity<ErrorResponseDTO> handleAmountMismatch(PaymentAmountMismatchException exception) {
		log.warn("결제 금액 불일치");
		return buildErrorResponse(ErrorCode.PAYMENT_AMOUNT_MISMATCH);
	}

	@ExceptionHandler(InvalidPaymentStateTransitionException.class)
	public ResponseEntity<ErrorResponseDTO> handleInvalidTransition(
			InvalidPaymentStateTransitionException exception) {
		log.warn("결제 상태 전이 거절");
		return buildErrorResponse(ErrorCode.INVALID_PAYMENT_STATE);
	}

	@ExceptionHandler(IdempotencyKeyConflictException.class)
	public ResponseEntity<ErrorResponseDTO> handleIdempotencyConflict(
			IdempotencyKeyConflictException exception) {
		log.warn("결제 멱등 키 충돌");
		return buildErrorResponse(ErrorCode.IDEMPOTENCY_KEY_CONFLICT);
	}

	@ExceptionHandler(ActivePaymentExistsException.class)
	public ResponseEntity<ErrorResponseDTO> handleActivePaymentExists(
			ActivePaymentExistsException exception) {
		log.warn("활성 결제 중복");
		return buildErrorResponse(ErrorCode.ACTIVE_PAYMENT_EXISTS);
	}

	@ExceptionHandler({ConcurrentPaymentUpdateException.class, ConcurrentRefundUpdateException.class})
	public ResponseEntity<ErrorResponseDTO> handleConcurrentUpdate(PaymentDomainException exception) {
		log.warn("결제/환불 동시 갱신 충돌. type={}", exception.getClass().getSimpleName());
		return buildErrorResponse(ErrorCode.INVALID_PAYMENT_STATE);
	}

	@ExceptionHandler(PaymentDomainException.class)
	public ResponseEntity<ErrorResponseDTO> handleDomain(PaymentDomainException exception) {
		log.warn("결제 도메인 거절. type={}", exception.getClass().getSimpleName());
		return buildErrorResponse(ErrorCode.INVALID_PAYMENT_REQUEST);
	}

	private ResponseEntity<ErrorResponseDTO> buildErrorResponse(ErrorCode errorCode) {
		return ResponseEntity.status(errorCode.getHttpStatus()).body(new ErrorResponseDTO(errorCode));
	}
}
