package com.spark.backend_payment.domain.exception;

public class InvalidRefundStateTransitionException extends PaymentDomainException {

	public InvalidRefundStateTransitionException(String message) {
		super(message);
	}
}
