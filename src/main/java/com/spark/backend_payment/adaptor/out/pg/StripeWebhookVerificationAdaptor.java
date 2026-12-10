package com.spark.backend_payment.adaptor.out.pg;

import com.spark.backend_payment.application.port.out.StripeWebhookVerificationPort;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.config.StripeProperties;
import com.stripe.exception.SignatureVerificationException;
import com.stripe.model.Event;
import com.stripe.model.StripeObject;
import com.stripe.model.checkout.Session;
import com.stripe.net.Webhook;
import java.util.Map;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class StripeWebhookVerificationAdaptor implements StripeWebhookVerificationPort {

	private final StripeProperties stripeProperties;

	public StripeWebhookVerificationAdaptor(StripeProperties stripeProperties) {
		this.stripeProperties = stripeProperties;
	}

	@Override
	public VerifiedStripeWebhookEvent verify(String payload, String stripeSignature) {
		String secret = stripeProperties.getWebhookSecret();
		if (secret == null || secret.isBlank()) {
			// 기동 검증과 별개로 요청 시점에 누락되면 설정 오류로 취급한다(400으로 숨기지 않음).
			throw new IllegalStateException("STRIPE_WEBHOOK_SECRET 가 없습니다.");
		}
		if (stripeSignature == null || stripeSignature.isBlank()) {
			throw new BusinessException(ErrorCode.INVALID_STRIPE_WEBHOOK_SIGNATURE);
		}
		if (payload == null || payload.isBlank()) {
			throw new BusinessException(ErrorCode.INVALID_STRIPE_WEBHOOK_SIGNATURE);
		}

		try {
			Event event = Webhook.constructEvent(payload, stripeSignature, secret.trim());
			Optional<CheckoutSessionEvent> sessionEvent = Optional.empty();
			if (event.getType() != null && event.getType().startsWith("checkout.session.")) {
				sessionEvent = deserializeCheckoutSession(event);
			}
			return new VerifiedStripeWebhookEvent(event.getId(), event.getType(), sessionEvent);
		} catch (SignatureVerificationException exception) {
			log.warn("Stripe 웹훅 서명 검증 실패. type={}", exception.getClass().getSimpleName());
			throw new BusinessException(ErrorCode.INVALID_STRIPE_WEBHOOK_SIGNATURE);
		} catch (BusinessException exception) {
			throw exception;
		} catch (RuntimeException exception) {
			log.warn("Stripe 웹훅 이벤트 파싱 실패. type={}", exception.getClass().getSimpleName());
			throw new BusinessException(ErrorCode.INVALID_STRIPE_WEBHOOK_SIGNATURE);
		}
	}

	private static Optional<CheckoutSessionEvent> deserializeCheckoutSession(Event event) {
		StripeObject stripeObject = event.getDataObjectDeserializer().getObject().orElse(null);
		if (!(stripeObject instanceof Session session)) {
			log.warn(
					"Checkout Session 웹훅 역직렬화 실패. eventId={}, eventType={}",
					event.getId(),
					event.getType());
			return Optional.empty();
		}

		Map<String, String> metadata = session.getMetadata();
		String paymentUuid = metadata == null ? null : metadata.get("paymentUuid");
		String tradeUuid = metadata == null ? null : metadata.get("tradeUuid");
		String environment = metadata == null ? null : metadata.get("environment");
		String paymentIntentId = session.getPaymentIntent();
		if (paymentIntentId != null && paymentIntentId.isBlank()) {
			paymentIntentId = null;
		}

		return Optional.of(
				new CheckoutSessionEvent(
						session.getId(),
						session.getPaymentStatus(),
						paymentIntentId,
						session.getAmountTotal(),
						session.getCurrency(),
						session.getClientReferenceId(),
						paymentUuid,
						tradeUuid,
						environment));
	}
}
