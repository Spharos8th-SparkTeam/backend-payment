package com.spark.backend_payment.adaptor.out.pg;

import com.spark.backend_payment.application.port.out.CheckoutSessionCreationInProgressException;
import com.spark.backend_payment.application.port.out.CheckoutSessionCreationRejectedException;
import com.spark.backend_payment.application.port.out.StripeCheckoutPort;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.config.StripeProperties;
import com.stripe.StripeClient;
import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.AuthenticationException;
import com.stripe.exception.CardException;
import com.stripe.exception.IdempotencyException;
import com.stripe.exception.InvalidRequestException;
import com.stripe.exception.PermissionException;
import com.stripe.exception.RateLimitException;
import com.stripe.exception.StripeException;
import com.stripe.model.PaymentIntent;
import com.stripe.model.checkout.Session;
import com.stripe.param.checkout.SessionCreateParams;
import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Slf4j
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
					.putMetadata("environment", command.environment())
					.setPaymentIntentData(SessionCreateParams.PaymentIntentData.builder()
							.putMetadata("paymentUuid", command.paymentUuid().toString())
							.putMetadata("tradeUuid", command.tradeUuid().toString())
							.putMetadata("environment", command.environment())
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
			// 응답 유실·타임아웃 가능 — Session 생성 여부 불확실
			throw new BusinessException(ErrorCode.BAD_GATEWAY);
		} catch (StripeException exception) {
			// stripe-java 34.x: 409 idempotency_key_in_use → ApiException,
			// 400 type=idempotency_error(파라미터 불일치) → IdempotencyException
			if (isIdempotencyRequestInProgress(exception)) {
				log.warn(
						"Stripe Checkout Session 생성 멱등 키 처리 중. type={}, status={}, code={}",
						exception.getClass().getSimpleName(),
						exception.getStatusCode(),
						exception.getCode());
				throw new CheckoutSessionCreationInProgressException(
						"동일 Stripe 멱등 키로 Checkout Session 생성이 진행 중입니다.");
			}
			if (isIdempotencyParameterMismatch(exception)) {
				log.warn(
						"Stripe Checkout Session 생성 멱등 키 파라미터 불일치. type={}, status={}, code={}",
						exception.getClass().getSimpleName(),
						exception.getStatusCode(),
						exception.getCode());
				// 선행 요청 Session 존재 가능 — FAILED로 확정하지 않는다.
				throw new BusinessException(ErrorCode.BAD_GATEWAY);
			}
			if (isDefinitiveSessionCreationRejection(exception)) {
				log.warn(
						"Stripe Checkout Session 생성 거절(미생성 확정). type={}, status={}, code={}",
						exception.getClass().getSimpleName(),
						exception.getStatusCode(),
						exception.getCode());
				throw new CheckoutSessionCreationRejectedException(
						resolveFailureCode(exception),
						resolveFailureReason(exception));
			}
			log.warn(
					"Stripe Checkout Session 생성 실패(생성 여부 불확실). type={}, status={}, code={}",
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

	@Override
	public Optional<CheckoutSessionResult> expireCheckoutSession(String sessionId) {
		try {
			Session session = stripeClient.v1().checkout().sessions().expire(sessionId);
			return Optional.of(toResult(session));
		} catch (StripeException exception) {
			ErrorCode errorCode = classifyExpireFailure(exception);
			if (errorCode == null) {
				log.warn(
						"Stripe Checkout Session Expire 거절(재조회 필요). type={}, status={}, code={}",
						exception.getClass().getSimpleName(),
						exception.getStatusCode(),
						exception.getCode());
				return Optional.empty();
			}
			if (errorCode == ErrorCode.INTERNAL_SERVER_ERROR) {
				log.error(
						"Stripe Checkout Session Expire 인증/권한 실패. type={}, status={}, code={}",
						exception.getClass().getSimpleName(),
						exception.getStatusCode(),
						exception.getCode());
			} else {
				log.warn(
						"Stripe Checkout Session Expire 실패(결과 불확실). type={}, status={}, code={}",
						exception.getClass().getSimpleName(),
						exception.getStatusCode(),
						exception.getCode());
			}
			throw new BusinessException(errorCode);
		}
	}

	@Override
	public Optional<PaymentIntentSnapshot> retrievePaymentIntent(String paymentIntentId) {
		try {
			PaymentIntent intent = stripeClient.v1().paymentIntents().retrieve(paymentIntentId);
			return Optional.of(toPaymentIntentSnapshot(intent));
		} catch (StripeException exception) {
			ErrorCode errorCode = classifyRetrieveFailure(exception);
			if (errorCode == null) {
				return Optional.empty();
			}
			if (errorCode == ErrorCode.INTERNAL_SERVER_ERROR) {
				log.error(
						"Stripe PaymentIntent 조회 인증/권한 실패. type={}, status={}, code={}",
						exception.getClass().getSimpleName(),
						exception.getStatusCode(),
						exception.getCode());
			} else {
				log.warn(
						"Stripe PaymentIntent 조회 실패. type={}, status={}, code={}",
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

	/**
	 * Session Expire 실패 매핑. {@code null} 이면 호출측 재조회로 상태 구분(이미 expired/complete 등).
	 * 연결 실패·429·5xx → BAD_GATEWAY, 인증/권한 → INTERNAL_SERVER_ERROR.
	 */
	static ErrorCode classifyExpireFailure(StripeException exception) {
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
		// 이미 expired/complete 등 Stripe 거절 — 재조회로 구분한다.
		if (exception instanceof InvalidRequestException
				|| (statusCode != null && statusCode >= 400 && statusCode < 500)) {
			return null;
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

	/**
	 * 동일 멱등 키 요청이 아직 처리 중일 때의 충돌(재시도·원장 재조회 대상).
	 * 모든 HTTP 409를 여기에 넣지 않고, Stripe 코드/메시지와 파라미터 불일치를 구분한다.
	 */
	static boolean isIdempotencyRequestInProgress(StripeException exception) {
		if (isIdempotencyParameterMismatch(exception)) {
			return false;
		}
		if ("idempotency_key_in_use".equals(exception.getCode())) {
			return true;
		}
		Integer statusCode = exception.getStatusCode();
		String message = exception.getMessage() == null ? "" : exception.getMessage().toLowerCase();
		if (statusCode != null && statusCode == 409) {
			return message.contains("in-progress")
					|| message.contains("in progress")
					|| message.contains("idempotent key");
		}
		return false;
	}

	/**
	 * 동일 멱등 키에 서로 다른 요청 파라미터를 사용한 경우.
	 * stripe-java는 type=idempotency_error 를 {@link IdempotencyException} 으로 매핑한다.
	 */
	static boolean isIdempotencyParameterMismatch(StripeException exception) {
		if (exception instanceof IdempotencyException) {
			return true;
		}
		String message = exception.getMessage() == null ? "" : exception.getMessage().toLowerCase();
		return message.contains("same parameters they were first used with")
				|| message.contains("different parameters");
	}

	/**
	 * Session이 생성되지 않았음이 확실한 거절.
	 * 연결 실패·429·5xx·멱등 충돌은 제외한다. 모든 4xx를 확정 실패로 보지 않는다.
	 */
	static boolean isDefinitiveSessionCreationRejection(StripeException exception) {
		if (exception instanceof ApiConnectionException || exception instanceof RateLimitException) {
			return false;
		}
		if (isIdempotencyRequestInProgress(exception) || isIdempotencyParameterMismatch(exception)) {
			return false;
		}
		if (exception instanceof AuthenticationException
				|| exception instanceof PermissionException
				|| exception instanceof InvalidRequestException
				|| exception instanceof CardException) {
			return true;
		}
		Integer statusCode = exception.getStatusCode();
		if (statusCode == null || statusCode == 429 || statusCode >= 500 || statusCode == 409) {
			return false;
		}
		// 그 외 클라이언트 오류(400대)만 미생성 확정으로 본다.
		return statusCode >= 400 && statusCode < 500;
	}

	private static String resolveFailureCode(StripeException exception) {
		String code = exception.getCode();
		if (code != null && !code.isBlank()) {
			return truncate(code, 100);
		}
		return truncate(exception.getClass().getSimpleName(), 100);
	}

	private static String resolveFailureReason(StripeException exception) {
		String message = exception.getMessage();
		if (message == null || message.isBlank()) {
			return "Stripe Checkout Session 생성이 거절되었습니다.";
		}
		return truncate(message, 500);
	}

	private static String truncate(String value, int maxLength) {
		if (value.length() <= maxLength) {
			return value;
		}
		return value.substring(0, maxLength);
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

	private static PaymentIntentSnapshot toPaymentIntentSnapshot(PaymentIntent intent) {
		Map<String, String> metadata = intent.getMetadata();
		String paymentUuid = metadata == null ? null : metadata.get("paymentUuid");
		String tradeUuid = metadata == null ? null : metadata.get("tradeUuid");
		String environment = metadata == null ? null : metadata.get("environment");
		BigDecimal amount = null;
		if (intent.getAmount() != null) {
			amount = BigDecimal.valueOf(intent.getAmount(), 2);
		}
		String latestChargeId = intent.getLatestCharge();
		if (latestChargeId != null && latestChargeId.isBlank()) {
			latestChargeId = null;
		}
		return new PaymentIntentSnapshot(
				intent.getId(),
				intent.getStatus(),
				latestChargeId,
				amount,
				intent.getCurrency(),
				paymentUuid,
				tradeUuid,
				environment);
	}
}
