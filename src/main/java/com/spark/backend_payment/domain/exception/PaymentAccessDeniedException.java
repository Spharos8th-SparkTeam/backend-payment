package com.spark.backend_payment.domain.exception;

public class PaymentAccessDeniedException extends PaymentDomainException {

	public PaymentAccessDeniedException(String message) {
		super(message);
	}
}
