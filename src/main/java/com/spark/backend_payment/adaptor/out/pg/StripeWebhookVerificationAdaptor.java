package com.spark.backend_payment.adaptor.out.pg;

import com.spark.backend_payment.application.port.out.StripeWebhookVerificationPort;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.config.StripeProperties;
import com.stripe.exception.SignatureVerificationException;
import com.stripe.model.Event;
import com.stripe.model.Refund;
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
			Optional<RefundEvent> refundEvent = Optional.empty();
			String type = event.getType();
			if (type != null && type.startsWith("checkout.session.")) {
				sessionEvent = deserializeCheckoutSession(event);
			} else if (type != null && type.startsWith("refund.")) {
				refundEvent = deserializeRefund(event);
			}
			return new VerifiedStripeWebhookEvent(
					event.getId(), event.getType(), sessionEvent, refundEvent);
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

	private static Optional<RefundEvent> deserializeRefund(Event event) {
		StripeObject stripeObject = event.getDataObjectDeserializer().getObject().orElse(null);
		if (!(stripeObject instanceof Refund refund)) {
			log.warn(
					"Refund 웹훅 역직렬화 실패. eventId={}, eventType={}",
					event.getId(),
					event.getType());
			return Optional.empty();
		}

		Map<String, String> metadata = refund.getMetadata();
		String paymentUuid = metadata == null ? null : metadata.get("paymentUuid");
		String refundUuid = metadata == null ? null : metadata.get("refundUuid");
		String environment = metadata == null ? null : metadata.get("environment");
		String paymentIntentId = refund.getPaymentIntent();
		if (paymentIntentId != null && paymentIntentId.isBlank()) {
			paymentIntentId = null;
		}
		String chargeId = refund.getCharge();
		if (chargeId != null && chargeId.isBlank()) {
			chargeId = null;
		}
		String failureReason = refund.getFailureReason();
		if (failureReason != null && failureReason.isBlank()) {
			failureReason = null;
		}

		return Optional.of(
				new RefundEvent(
						refund.getId(),
						refund.getStatus(),
						refund.getAmount(),
						refund.getCurrency(),
						failureReason,
						paymentIntentId,
						chargeId,
						paymentUuid,
						refundUuid,
						environment));
	}
}
