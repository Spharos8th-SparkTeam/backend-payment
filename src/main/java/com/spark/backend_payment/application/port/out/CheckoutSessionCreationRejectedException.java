package com.spark.backend_payment.application.port.out;

/**
 * Stripe가 Checkout Session 생성을 거절하여 Session이 만들어지지 않았음이 확실한 경우.
 * Application은 READY → FAILED 로 슬롯을 해제한 뒤 오류를 전파한다.
 */
public class CheckoutSessionCreationRejectedException extends RuntimeException {

	private final String failureCode;

	public CheckoutSessionCreationRejectedException(String failureCode, String message) {
		super(message);
		this.failureCode = failureCode;
	}

	public String getFailureCode() {
		return failureCode;
	}
}
