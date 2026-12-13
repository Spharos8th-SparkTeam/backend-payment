package com.spark.backend_payment.domain.exception;

public class ActivePaymentExistsException extends PaymentDomainException {

	public ActivePaymentExistsException(String message) {
		super(message);
	}
}
