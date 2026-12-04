package com.spark.backend_payment.domain.exception;

public class InvalidPaymentStateTransitionException extends PaymentDomainException {

	public InvalidPaymentStateTransitionException(String message) {
		super(message);
	}
}
