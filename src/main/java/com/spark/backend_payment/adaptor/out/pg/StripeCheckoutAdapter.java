package com.spark.backend_payment.adaptor.out.pg;

import com.spark.backend_payment.application.port.out.StripeCheckoutPort;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.config.StripeProperties;
import com.stripe.StripeClient;
import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.AuthenticationException;
import com.stripe.exception.PermissionException;
import com.stripe.exception.RateLimitException;
import com.stripe.exception.StripeException;
import com.stripe.model.checkout.Session;
import com.stripe.param.checkout.SessionCreateParams;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class StripeCheckoutAdapter implements StripeCheckoutPort {

	private static final Logger log = LoggerFactory.getLogger(StripeCheckoutAdapter.class);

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
			log.warn("Stripe Checkout Session 생성 연결 실패. type={}", exception.getClass().getSimpleName());
			throw new BusinessException(ErrorCode.BAD_GATEWAY);
		} catch (StripeException exception) {
			log.warn(
					"Stripe Checkout Session 생성 실패. type={}, status={}, code={}",
					exception.getClass().getSimpleName(),
					exception.getStatusCode(),
					exception.getCode());
			throw new BusinessException(ErrorCode.BAD_GATEWAY);
		}
	}

	@Override
	public Optional<CheckoutSessionResult> retrieveCheckoutSession(String sessionId) {
		try {
			Session session = stripeClient.v1().checkout().sessions().retrieve(sessionId);
			return Optional.of(toResult(session));
		} catch (StripeException exception) {
			ErrorCode errorCode = classifyRetrieveFailure(exception);
			if (errorCode == null) {
				return Optional.empty();
			}
			if (errorCode == ErrorCode.INTERNAL_SERVER_ERROR) {
				log.error(
						"Stripe Checkout Session 조회 인증/권한 실패. type={}, status={}, code={}",
						exception.getClass().getSimpleName(),
						exception.getStatusCode(),
						exception.getCode());
			} else {
				log.warn(
						"Stripe Checkout Session 조회 실패. type={}, status={}, code={}",
						exception.getClass().getSimpleName(),
						exception.getStatusCode(),
						exception.getCode());
			}
			throw new BusinessException(errorCode);
		}
	}

	/**
	 * Session 조회 실패 매핑. {@code null} 이면 Session 부재(Optional.empty).
	 * 429/5xx/연결 실패 → BAD_GATEWAY, 인증/권한 → INTERNAL_SERVER_ERROR.
	 */
	static ErrorCode classifyRetrieveFailure(StripeException exception) {
		if (exception instanceof ApiConnectionException) {
			return ErrorCode.BAD_GATEWAY;
		}
		if (exception instanceof RateLimitException) {
			return ErrorCode.BAD_GATEWAY;
		}
		if (exception instanceof AuthenticationException || exception instanceof PermissionException) {
			return ErrorCode.INTERNAL_SERVER_ERROR;
		}
		if (isResourceMissing(exception)) {
			return null;
		}
		Integer statusCode = exception.getStatusCode();
		if (statusCode != null && (statusCode == 429 || statusCode >= 500)) {
			return ErrorCode.BAD_GATEWAY;
		}
		return ErrorCode.BAD_GATEWAY;
	}

	static boolean isResourceMissing(StripeException exception) {
		Integer statusCode = exception.getStatusCode();
		if (statusCode != null && statusCode == 404) {
			return true;
		}
		return "resource_missing".equals(exception.getCode());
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
