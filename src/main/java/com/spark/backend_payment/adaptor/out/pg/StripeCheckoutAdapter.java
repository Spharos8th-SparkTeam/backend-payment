package com.spark.backend_payment.adaptor.out.pg;

import com.spark.backend_payment.application.port.out.StripeCheckoutPort;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.config.StripeProperties;
import com.stripe.StripeClient;
import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.StripeException;
import com.stripe.model.checkout.Session;
import com.stripe.param.checkout.SessionCreateParams;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
public class StripeCheckoutAdapter implements StripeCheckoutPort {

	private final StripeClient stripeClient;
	private final StripeProperties stripeProperties;

	public StripeCheckoutAdapter(StripeProperties stripeProperties) {
		this.stripeProperties = stripeProperties;
		String secretKey = stripeProperties.getSecretKey();
		if (secretKey == null || secretKey.isBlank()) {
			throw new IllegalStateException("STRIPE_SECRET_KEY 가 없습니다.");
		}
		this.stripeClient = new StripeClient(secretKey);
	}

	@Override
	public CheckoutSessionResult createCheckoutSession(CreateCheckoutSessionCommand command) {
		try {
			SessionCreateParams params = SessionCreateParams.builder()
					.setMode(SessionCreateParams.Mode.PAYMENT)
					.addAllowedPaymentMethodType(SessionCreateParams.AllowedPaymentMethodType.CARD)
					.setSuccessUrl(buildSuccessUrl(command.paymentUuid()))
					.setCancelUrl(buildCancelUrl(command.paymentUuid()))
					.setClientReferenceId(command.paymentUuid().toString())
					.putMetadata("paymentUuid", command.paymentUuid().toString())
					.putMetadata("tradeUuid", command.tradeUuid().toString())
					.setPaymentIntentData(SessionCreateParams.PaymentIntentData.builder()
							.putMetadata("paymentUuid", command.paymentUuid().toString())
							.putMetadata("tradeUuid", command.tradeUuid().toString())
							.build())
					.setAdaptivePricing(SessionCreateParams.AdaptivePricing.builder()
							.setEnabled(false)
							.build())
					.setAllowPromotionCodes(false)
					.setAutomaticTax(SessionCreateParams.AutomaticTax.builder()
							.setEnabled(false)
							.build())
					.addLineItem(SessionCreateParams.LineItem.builder()
							.setQuantity(1L)
							.setPriceData(SessionCreateParams.LineItem.PriceData.builder()
									.setCurrency(command.amount().getCurrency().name().toLowerCase())
									.setUnitAmount(command.amount().toMinorUnits())
									.setProductData(SessionCreateParams.LineItem.PriceData.ProductData.builder()
											.setName(command.productName())
											.build())
									.build())
							.build())
					.build();

			Session session = stripeClient.v1()
					.checkout()
					.sessions()
					.create(
							params,
							com.stripe.net.RequestOptions.builder()
									.setIdempotencyKey(command.stripeIdempotencyKey())
									.build());
			return toResult(session);
		} catch (ApiConnectionException exception) {
			throw new BusinessException(ErrorCode.BAD_GATEWAY);
		} catch (StripeException exception) {
			throw new BusinessException(ErrorCode.BAD_GATEWAY);
		}
	}

	@Override
	public Optional<CheckoutSessionResult> retrieveCheckoutSession(String sessionId) {
		try {
			Session session = stripeClient.v1().checkout().sessions().retrieve(sessionId);
			return Optional.of(toResult(session));
		} catch (ApiConnectionException exception) {
			throw new BusinessException(ErrorCode.BAD_GATEWAY);
		} catch (StripeException exception) {
			return Optional.empty();
		}
	}

	private String buildSuccessUrl(UUID paymentUuid) {
		String base = requireUrl(stripeProperties.getSuccessUrl(), "STRIPE_CHECKOUT_SUCCESS_URL");
		String separator = base.contains("?") ? "&" : "?";
		return base
				+ separator
				+ "paymentUuid="
				+ paymentUuid
				+ "&session_id={CHECKOUT_SESSION_ID}";
	}

	private String buildCancelUrl(UUID paymentUuid) {
		String base = requireUrl(stripeProperties.getCancelUrl(), "STRIPE_CHECKOUT_CANCEL_URL");
		String separator = base.contains("?") ? "&" : "?";
		return base + separator + "paymentUuid=" + paymentUuid;
	}

	private static String requireUrl(String value, String name) {
		if (value == null || value.isBlank()) {
			throw new IllegalStateException(name + " 가 없습니다.");
		}
		return value.trim();
	}

	private static CheckoutSessionResult toResult(Session session) {
		String paymentIntentId = null;
		if (session.getPaymentIntent() != null && !session.getPaymentIntent().isBlank()) {
			paymentIntentId = session.getPaymentIntent();
		}
		return new CheckoutSessionResult(
				session.getId(), session.getUrl(), session.getStatus(), paymentIntentId);
	}
}
