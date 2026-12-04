package com.spark.backend_payment.domain.exception;

public class InvalidPaymentValueException extends PaymentDomainException {

	public InvalidPaymentValueException(String message) {
		super(message);
	}
}
