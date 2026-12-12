package com.spark.backend_payment.adaptor.out.pg;

import com.spark.backend_payment.application.port.out.StripeRefundPort;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.config.StripeProperties;
import com.stripe.StripeClient;
import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.AuthenticationException;
import com.stripe.exception.PermissionException;
import com.stripe.exception.RateLimitException;
import com.stripe.exception.StripeException;
import com.stripe.model.Refund;
import com.stripe.param.RefundCreateParams;
import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class StripeRefundAdapter implements StripeRefundPort {

	private final StripeClient stripeClient;

	public StripeRefundAdapter(StripeProperties stripeProperties) {
		String secretKey = stripeProperties.getSecretKey();
		if (secretKey == null || secretKey.isBlank()) {
			throw new IllegalStateException("STRIPE_SECRET_KEY 가 없습니다.");
		}
		this.stripeClient = new StripeClient(secretKey);
	}

	@Override
	public RefundResult createRefund(CreateRefundCommand command) {
		if ((command.paymentIntentId() == null || command.paymentIntentId().isBlank())
				&& (command.chargeId() == null || command.chargeId().isBlank())) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
		}

		try {
			RefundCreateParams.Builder params = RefundCreateParams.builder()
					.setAmount(command.amount().toMinorUnits())
					.setReason(RefundCreateParams.Reason.REQUESTED_BY_CUSTOMER)
					.putMetadata("paymentUuid", command.paymentUuid().toString())
					.putMetadata("refundUuid", command.refundUuid().toString())
					.putMetadata("environment", command.environment());

			// PaymentIntent ID를 우선 사용하고, 없을 때만 Charge ID로 환불한다.
			if (command.paymentIntentId() != null && !command.paymentIntentId().isBlank()) {
				params.setPaymentIntent(command.paymentIntentId());
			} else {
				params.setCharge(command.chargeId());
			}

			Refund refund = stripeClient.v1()
					.refunds()
					.create(
							params.build(),
							com.stripe.net.RequestOptions.builder()
									.setIdempotencyKey(command.stripeIdempotencyKey())
									.build());
			return toResult(refund);
		} catch (ApiConnectionException | RateLimitException exception) {
			log.warn("Stripe Refund 생성 연결/한도 실패. type={}", exception.getClass().getSimpleName());
			// 응답 유실·한도 — Refund 생성 여부 불확실. READY/활성 슬롯을 유지한다.
			throw new BusinessException(ErrorCode.BAD_GATEWAY);
		} catch (AuthenticationException exception) {
			log.error(
					"Stripe Refund 생성 인증/권한 실패. type={}, status={}, code={}",
					exception.getClass().getSimpleName(),
					exception.getStatusCode(),
					exception.getCode());
			// 인증 오류만으로 미생성 확정이 아니며 FAILED로 확정하지 않는다.
			throw new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR);
		} catch (StripeException exception) {
			if (exception instanceof PermissionException) {
				log.error(
						"Stripe Refund 생성 권한 실패. type={}, status={}, code={}",
						exception.getClass().getSimpleName(),
						exception.getStatusCode(),
						exception.getCode());
				throw new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR);
			}
			Integer statusCode = exception.getStatusCode();
			if (statusCode != null && (statusCode == 429 || statusCode >= 500)) {
				log.warn(
						"Stripe Refund 생성 일시 실패. type={}, status={}, code={}",
						exception.getClass().getSimpleName(),
						statusCode,
						exception.getCode());
				throw new BusinessException(ErrorCode.BAD_GATEWAY);
			}
			log.warn(
					"Stripe Refund 생성 거절. type={}, status={}, code={}",
					exception.getClass().getSimpleName(),
					statusCode,
					exception.getCode());
			// 4xx/invalid_request 만으로 미생성·FAILED를 단정하지 않는다.
			// charge_already_refunded·멱등 충돌 등은 기존 환불 실행 가능성이 있어 READY를 유지한다.
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
		}
	}

	@Override
	public Optional<RefundResult> retrieveRefund(String providerRefundId) {
		try {
			Refund refund = stripeClient.v1().refunds().retrieve(providerRefundId);
			return Optional.of(toResult(refund));
		} catch (StripeException exception) {
			ErrorCode errorCode = classifyRetrieveFailure(exception);
			if (errorCode == null) {
				return Optional.empty();
			}
			throw new BusinessException(errorCode);
		}
	}

	static ErrorCode classifyRetrieveFailure(StripeException exception) {
		if (exception instanceof ApiConnectionException || exception instanceof RateLimitException) {
			return ErrorCode.BAD_GATEWAY;
		}
		if (exception instanceof AuthenticationException || exception instanceof PermissionException) {
			return ErrorCode.INTERNAL_SERVER_ERROR;
		}
		Integer statusCode = exception.getStatusCode();
		if (statusCode != null && statusCode == 404) {
			return null;
		}
		if ("resource_missing".equals(exception.getCode())) {
			return null;
		}
		if (statusCode != null && (statusCode == 429 || statusCode >= 500)) {
			return ErrorCode.BAD_GATEWAY;
		}
		return ErrorCode.BAD_GATEWAY;
	}

	private static RefundResult toResult(Refund refund) {
		Map<String, String> metadata = refund.getMetadata();
		String paymentUuid = metadata == null ? null : metadata.get("paymentUuid");
		String refundUuid = metadata == null ? null : metadata.get("refundUuid");
		String environment = metadata == null ? null : metadata.get("environment");
		BigDecimal amount = null;
		if (refund.getAmount() != null) {
			amount = BigDecimal.valueOf(refund.getAmount(), 2);
		}
		String failureReason = refund.getFailureReason();
		if (failureReason != null && failureReason.isBlank()) {
			failureReason = null;
		}
		String paymentIntentId = refund.getPaymentIntent();
		if (paymentIntentId != null && paymentIntentId.isBlank()) {
			paymentIntentId = null;
		}
		String chargeId = refund.getCharge();
		if (chargeId != null && chargeId.isBlank()) {
			chargeId = null;
		}
		return new RefundResult(
				refund.getId(),
				refund.getStatus(),
				amount,
				refund.getCurrency(),
				failureReason,
				paymentIntentId,
				chargeId,
				paymentUuid,
				refundUuid,
				environment);
	}
}
