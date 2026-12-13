package com.spark.backend_payment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class StripeRefundIdempotencyKeysTest {

	@Test
	@DisplayName("Refund 멱등 키는 refund:{refundUuid} 포맷이다")
	void buildsRefundKey() {
		UUID refundUuid = UUID.fromString("eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee");

		assertThat(StripeRefundIdempotencyKeys.forRefund(refundUuid))
				.isEqualTo("refund:eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee");
	}

	@Test
	@DisplayName("서로 다른 refundUuid는 서로 다른 Stripe 멱등 키를 만든다")
	void separatesKeysByRefundUuid() {
		UUID first = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
		UUID second = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");

		assertThat(StripeRefundIdempotencyKeys.forRefund(first))
				.isNotEqualTo(StripeRefundIdempotencyKeys.forRefund(second));
	}

	@Test
	@DisplayName("refundUuid가 null이면 NPE다")
	void rejectsNullRefundUuid() {
		assertThatThrownBy(() -> StripeRefundIdempotencyKeys.forRefund(null))
				.isInstanceOf(NullPointerException.class);
	}
}
