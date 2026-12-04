package com.spark.backend_payment.domain.exception;

public class PaymentAmountMismatchException extends PaymentDomainException {

	public PaymentAmountMismatchException(String message) {
		super(message);
	}
}
