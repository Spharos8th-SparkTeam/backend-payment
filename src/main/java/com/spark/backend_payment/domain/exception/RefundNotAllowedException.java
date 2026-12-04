package com.spark.backend_payment.domain.exception;

public class RefundNotAllowedException extends PaymentDomainException {

	public RefundNotAllowedException(String message) {
		super(message);
	}
}
