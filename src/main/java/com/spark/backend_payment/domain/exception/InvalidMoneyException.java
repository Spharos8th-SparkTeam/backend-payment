package com.spark.backend_payment.domain.exception;

public class InvalidMoneyException extends PaymentDomainException {

	public InvalidMoneyException(String message) {
		super(message);
	}
}
