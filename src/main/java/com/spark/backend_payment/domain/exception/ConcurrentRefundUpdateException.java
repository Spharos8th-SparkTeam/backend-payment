package com.spark.backend_payment.domain.exception;

// 환불 상태 CAS 실패. 다른 트랜잭션이 이미 상태를 바꿨을 때 발생한다.
public class ConcurrentRefundUpdateException extends PaymentDomainException {

	public ConcurrentRefundUpdateException(String message) {
		super(message);
	}
}
