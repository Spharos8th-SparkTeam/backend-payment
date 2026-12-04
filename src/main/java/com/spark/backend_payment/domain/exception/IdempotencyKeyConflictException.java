package com.spark.backend_payment.domain.exception;

// 멱등 키 충돌 예외
public class IdempotencyKeyConflictException extends PaymentDomainException {

	public IdempotencyKeyConflictException(String message) {
		super(message);
	}
}
