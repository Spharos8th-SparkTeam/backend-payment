package com.spark.backend_payment.domain.exception;

// 도메인은 HTTP·ErrorCode를 모르므로 Adaptor에서 응답 코드로 변환
public class PaymentDomainException extends RuntimeException {

	public PaymentDomainException(String message) {
		super(message);
	}
}
