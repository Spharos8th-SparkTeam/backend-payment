package com.spark.backend_payment.domain.exception;

// 결제 상태 CAS 실패. 다른 트랜잭션이 이미 상태를 바꿨을 때 발생한다.
public class ConcurrentPaymentUpdateException extends PaymentDomainException {

	public ConcurrentPaymentUpdateException(String message) {
		super(message);
	}
}
