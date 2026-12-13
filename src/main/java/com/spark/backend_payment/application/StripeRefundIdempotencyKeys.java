package com.spark.backend_payment.application;

import java.util.Objects;
import java.util.UUID;

/**
 * Stripe Refund 생성 멱등 키.
 *
 * <p>사용자 {@code Idempotency-Key}와 분리한다. 동일 {@code refundUuid}의 재시도·복구는 같은 키를
 * 써야 하고, 포맷을 바꾸면 진행 중 환불과의 멱등성이 깨질 수 있다.
 */
public final class StripeRefundIdempotencyKeys {

	private StripeRefundIdempotencyKeys() {}

	/** {@code refund:{refundUuid}} */
	public static String forRefund(UUID refundUuid) {
		Objects.requireNonNull(refundUuid, "refundUuid");
		return "refund:" + refundUuid;
	}
}
