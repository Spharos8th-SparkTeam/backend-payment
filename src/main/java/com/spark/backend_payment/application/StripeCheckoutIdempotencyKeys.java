package com.spark.backend_payment.application;

import java.util.Objects;
import java.util.UUID;

/**
 * Stripe Checkout Session 생성 멱등 키.
 *
 * <p>결제 생성과 Session 미연결 취소 복구가 동일 키를 써야 기존 Session을 재사용할 수 있다. 포맷을
 * 바꾸면 진행 중·미저장 Session과의 멱등성이 깨진다.
 */
public final class StripeCheckoutIdempotencyKeys {

	private StripeCheckoutIdempotencyKeys() {}

	/** {@code checkout-session:{paymentUuid}} */
	public static String forCheckoutSession(UUID paymentUuid) {
		Objects.requireNonNull(paymentUuid, "paymentUuid");
		return "checkout-session:" + paymentUuid;
	}
}
