package com.spark.backend_payment.adaptor.out.pg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.spark.backend_payment.application.port.out.StripeWebhookVerificationPort.VerifiedStripeWebhookEvent;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.config.StripeProperties;
import com.stripe.net.Webhook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class StripeWebhookVerificationAdaptorTest {

	private static final String WEBHOOK_SECRET = "whsec_test_secret_for_unit_tests_only";

	private StripeWebhookVerificationAdaptor adaptor;

	@BeforeEach
	void setUp() {
		StripeProperties properties = new StripeProperties();
		properties.setWebhookSecret(WEBHOOK_SECRET);
		adaptor = new StripeWebhookVerificationAdaptor(properties);
	}

	@Test
	@DisplayName("정상 서명과 payload 는 이벤트로 검증된다")
	void verifiesValidSignature() throws Exception {
		String payload = minimalEventPayload("evt_ok", "payment_intent.succeeded");
		String signature = Webhook.Signature.generateSignatureHeader(payload, WEBHOOK_SECRET);

		VerifiedStripeWebhookEvent event = adaptor.verify(payload, signature);

		assertThat(event.eventId()).isEqualTo("evt_ok");
		assertThat(event.eventType()).isEqualTo("payment_intent.succeeded");
		assertThat(event.checkoutSession()).isEmpty();
		assertThat(event.refund()).isEmpty();
	}

	@Test
	@DisplayName("잘못된 서명은 INVALID_STRIPE_WEBHOOK_SIGNATURE 로 매핑한다")
	void rejectsInvalidSignature() {
		String payload = minimalEventPayload("evt_bad", "payment_intent.succeeded");

		assertThatThrownBy(() -> adaptor.verify(payload, "t=1,v1=invalid"))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.INVALID_STRIPE_WEBHOOK_SIGNATURE);
	}

	@Test
	@DisplayName("변조된 Raw Body 는 서명 검증에 실패한다")
	void rejectsTamperedPayload() throws Exception {
		String original = minimalEventPayload("evt_tamper", "payment_intent.succeeded");
		String signature = Webhook.Signature.generateSignatureHeader(original, WEBHOOK_SECRET);
		String tampered = original.replace("evt_tamper", "evt_other");

		assertThatThrownBy(() -> adaptor.verify(tampered, signature))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.INVALID_STRIPE_WEBHOOK_SIGNATURE);
	}

	@Test
	@DisplayName("서명 헤더 누락은 INVALID_STRIPE_WEBHOOK_SIGNATURE 이다")
	void rejectsMissingSignatureHeader() {
		assertThatThrownBy(() -> adaptor.verify("{}", " "))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.INVALID_STRIPE_WEBHOOK_SIGNATURE);
	}

	@Test
	@DisplayName("checkout.session 역직렬화 실패 시 session payload 는 empty 다")
	void returnsEmptyCheckoutSessionWhenDeserializationFails() throws Exception {
		String payload =
				"""
				{
				  "id": "evt_session_bad",
				  "object": "event",
				  "api_version": "2024-06-20",
				  "created": 1710000000,
				  "type": "checkout.session.completed",
				  "livemode": false,
				  "pending_webhooks": 1,
				  "request": { "id": null, "idempotency_key": null },
				  "data": {
				    "object": {
				      "id": "ch_not_a_session",
				      "object": "charge",
				      "amount": 2500,
				      "currency": "usd"
				    }
				  }
				}
				""";
		String signature = Webhook.Signature.generateSignatureHeader(payload, WEBHOOK_SECRET);

		VerifiedStripeWebhookEvent event = adaptor.verify(payload, signature);

		assertThat(event.eventId()).isEqualTo("evt_session_bad");
		assertThat(event.eventType()).isEqualTo("checkout.session.completed");
		assertThat(event.checkoutSession()).isEmpty();
	}

	@Test
	@DisplayName("Webhook Secret 미설정은 설정 오류로 취급한다")
	void missingWebhookSecretIsConfigurationError() {
		StripeProperties properties = new StripeProperties();
		properties.setWebhookSecret(" ");
		StripeWebhookVerificationAdaptor broken = new StripeWebhookVerificationAdaptor(properties);

		assertThatThrownBy(() -> broken.verify("{}", "t=1,v1=x"))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("STRIPE_WEBHOOK_SECRET");
	}

	private static String minimalEventPayload(String eventId, String eventType) {
		return """
				{
				  "id": "%s",
				  "object": "event",
				  "api_version": "2024-06-20",
				  "created": 1710000000,
				  "type": "%s",
				  "livemode": false,
				  "pending_webhooks": 1,
				  "request": { "id": null, "idempotency_key": null },
				  "data": {
				    "object": {
				      "id": "pi_test",
				      "object": "payment_intent",
				      "amount": 2500,
				      "currency": "usd",
				      "status": "succeeded"
				    }
				  }
				}
				"""
				.formatted(eventId, eventType);
	}
}
