package com.spark.backend_payment.application.port.out;

/**
 * Stripe Checkout Session 생성이 동일 멱등 키로 이미 진행 중일 때 Adapter가 던진다.
 * Application은 결제 원장에 Session이 연결될 때까지 제한적으로 재조회한다.
 */
public class CheckoutSessionCreationInProgressException extends RuntimeException {

	public CheckoutSessionCreationInProgressException(String message) {
		super(message);
	}
}
