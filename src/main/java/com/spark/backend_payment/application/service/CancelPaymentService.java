package com.spark.backend_payment.application.service;

import com.spark.backend_payment.application.StripeCheckoutIdempotencyKeys;
import com.spark.backend_payment.application.port.in.CancelPaymentResult;
import com.spark.backend_payment.application.port.in.CancelPaymentUseCase;
import com.spark.backend_payment.application.port.out.CheckoutSessionCreationInProgressException;
import com.spark.backend_payment.application.port.out.CheckoutSessionCreationRejectedException;
import com.spark.backend_payment.application.port.out.PaymentRepositoryPort;
import com.spark.backend_payment.application.port.out.StripeCheckoutPort;
import com.spark.backend_payment.application.port.out.StripeCheckoutPort.CheckoutSessionResult;
import com.spark.backend_payment.application.port.out.StripeCheckoutPort.CreateCheckoutSessionCommand;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.config.StripeProperties;
import com.spark.backend_payment.domain.exception.ConcurrentPaymentUpdateException;
import com.spark.backend_payment.domain.exception.InvalidPaymentStateTransitionException;
import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentChangeSource;
import com.spark.backend_payment.domain.model.PaymentStatus;
import com.spark.backend_payment.domain.model.PaymentStatusChange;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 사용자 결제 취소.
 *
 * <p>변경 출처: 취소 API는 {@link PaymentChangeSource#USER}. Session 만료 Webhook은 {@code WEBHOOK},
 * 생성 경로의 expired 복구는 {@code SYSTEM}. 경합 시 CAS 승자만 이력을 남기며, 이미 CANCELED면 멱등
 * 성공(기존 canceledAt 유지)한다.
 *
 * <p>READY + Session 미연결은 Session 미생성을 단정하지 않는다. 결제 생성과 동일한 Stripe 멱등 키로
 * Session을 복구한 뒤에만 취소한다. 복구 거절·인증/권한·검증 오류·불확실 결과는 DB를 유지한다.
 */
@Slf4j
@Service
public class CancelPaymentService implements CancelPaymentUseCase {

	static final String USER_CANCEL_REASON = "사용자 결제 취소";

	/**
	 * Stripe API v1 멱등 키는 최소 약 24시간 보존된다. 이 시간 안에만 동일 키로 Session 복구를
	 * 시도한다. 경과 후에는 키 만료로 새 Session이 생길 수 있어 재생성·임의 취소를 하지 않는다.
	 */
	static final Duration STRIPE_IDEMPOTENCY_RETENTION = Duration.ofHours(24);

	private final PaymentRepositoryPort paymentRepositoryPort;
	private final StripeCheckoutPort stripeCheckoutPort;
	private final StripeProperties stripeProperties;
	private final TransactionTemplate transactionTemplate;
	private final Clock clock;

	@Autowired
	public CancelPaymentService(
			PaymentRepositoryPort paymentRepositoryPort,
			StripeCheckoutPort stripeCheckoutPort,
			StripeProperties stripeProperties,
			TransactionTemplate transactionTemplate) {
		this(
				paymentRepositoryPort,
				stripeCheckoutPort,
				stripeProperties,
				transactionTemplate,
				Clock.systemUTC());
	}

	CancelPaymentService(
			PaymentRepositoryPort paymentRepositoryPort,
			StripeCheckoutPort stripeCheckoutPort,
			StripeProperties stripeProperties,
			TransactionTemplate transactionTemplate,
			Clock clock) {
		this.paymentRepositoryPort = paymentRepositoryPort;
		this.stripeCheckoutPort = stripeCheckoutPort;
		this.stripeProperties = stripeProperties;
		this.transactionTemplate = transactionTemplate;
		this.clock = clock;
	}

	@Override
	public CancelPaymentResult cancelPayment(UUID paymentUuid, UUID buyerUuid) {
		Objects.requireNonNull(paymentUuid, "paymentUuid");
		Objects.requireNonNull(buyerUuid, "buyerUuid");

		Payment payment = paymentRepositoryPort
				.findByPaymentUuid(paymentUuid)
				.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
		payment.verifyBuyer(buyerUuid);

		if (payment.getStatus() == PaymentStatus.CANCELED) {
			return toResult(payment);
		}
		assertCancelableStatus(payment.getStatus());

		String sessionId = payment.getProviderSessionId();
		if (sessionId == null || sessionId.isBlank()) {
			return cancelReadyWithoutAttachedSession(payment);
		}

		ensureCheckoutSessionExpired(sessionId);
		return commitUserCancel(paymentUuid, sessionId, false);
	}

	/**
	 * READY + Session 미연결 복구/취소.
	 *
	 * <p>동일 Stripe 멱등 키로 Session을 복구한 뒤에만 취소한다. 생성 진행 중·복구 거절(인증·권한·검증
	 * 포함)·결과 불확실·멱등 키 만료 가능 구간에서는 READY와 활성 슬롯을 유지한다.
	 */
	private CancelPaymentResult cancelReadyWithoutAttachedSession(Payment payment) {
		if (payment.getStatus() != PaymentStatus.READY) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
		}
		if (!payment.canCreateCheckoutSession()) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
		}

		Instant now = clock.instant();
		if (!isWithinStripeIdempotencyRetention(payment.getTermsAgreedAt(), now)) {
			log.warn(
					"Stripe 멱등 키 보존 기간 경과로 Session 복구/취소를 거절. paymentUuid={}",
					payment.getPaymentUuid());
			throw new BusinessException(ErrorCode.CHECKOUT_SESSION_UNAVAILABLE);
		}

		CheckoutSessionResult recovered;
		try {
			recovered = stripeCheckoutPort.createCheckoutSession(
					new CreateCheckoutSessionCommand(
							payment.getPaymentUuid(),
							payment.getTradeUuid(),
							payment.getProductNameSnapshot(),
							payment.getAmount(),
							StripeCheckoutIdempotencyKeys.forCheckoutSession(payment.getPaymentUuid()),
							stripeProperties.getEnvironment()));
		} catch (CheckoutSessionCreationInProgressException inProgress) {
			throw new BusinessException(ErrorCode.CHECKOUT_SESSION_UNAVAILABLE);
		} catch (CheckoutSessionCreationRejectedException rejected) {
			// 거절만으로 기존 Session 부재를 입증하지 않는다. 인증·권한·검증·기타 거절 모두 DB 유지.
			log.warn(
					"Checkout Session 복구 거절로 취소하지 않음. paymentUuid={}, failureCode={}",
					payment.getPaymentUuid(),
					rejected.getFailureCode());
			throw new BusinessException(ErrorCode.CHECKOUT_SESSION_UNAVAILABLE);
		}

		ensureCheckoutSessionExpired(recovered.sessionId());
		return commitUserCancel(payment.getPaymentUuid(), recovered.sessionId(), true);
	}

	/**
	 * Stripe Session이 취소 가능한지 확인하고, open이면 Expire한다.
	 * 조회↔Expire 사이 상태 변경을 고려해 Expire 실패 시 재조회한다.
	 * 결과가 불확실하면 예외를 던져 DB를 CANCELED로 바꾸지 않는다.
	 */
	private void ensureCheckoutSessionExpired(String sessionId) {
		CheckoutSessionResult session = retrieveRequired(sessionId);
		if (session.isExpired()) {
			return;
		}
		if (session.isComplete()) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
		}
		if (!session.isOpen()) {
			throw new BusinessException(ErrorCode.CHECKOUT_SESSION_UNAVAILABLE);
		}

		Optional<CheckoutSessionResult> expired = stripeCheckoutPort.expireCheckoutSession(sessionId);
		if (expired.isPresent() && expired.get().isExpired()) {
			return;
		}

		CheckoutSessionResult afterExpire = retrieveRequired(sessionId);
		if (afterExpire.isExpired()) {
			return;
		}
		if (afterExpire.isComplete()) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
		}
		log.warn(
				"Checkout Session Expire 후 상태가 확정되지 않음. sessionId={}, status={}",
				sessionId,
				afterExpire.status());
		throw new BusinessException(ErrorCode.BAD_GATEWAY);
	}

	private CheckoutSessionResult retrieveRequired(String sessionId) {
		return stripeCheckoutPort
				.retrieveCheckoutSession(sessionId)
				.orElseThrow(() -> new BusinessException(ErrorCode.CHECKOUT_SESSION_UNAVAILABLE));
	}

	/**
	 * @param persistRecoveredSession true면 DB에 Session이 없을 때 복구 Session ID를 취소와 함께 저장한다.
	 */
	private CancelPaymentResult commitUserCancel(
			UUID paymentUuid, String expectedSessionId, boolean persistRecoveredSession) {
		Instant now = clock.instant();
		try {
			transactionTemplate.executeWithoutResult(status -> {
				Payment current = paymentRepositoryPort
						.findByPaymentUuidForUpdate(paymentUuid)
						.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));

				if (current.getStatus() == PaymentStatus.CANCELED) {
					return;
				}
				assertCancelableStatus(current.getStatus());

				String attachedSessionId = current.getProviderSessionId();
				PaymentStatusChange change;
				if (attachedSessionId == null || attachedSessionId.isBlank()) {
					if (!persistRecoveredSession) {
						throw new BusinessException(ErrorCode.CHECKOUT_SESSION_UNAVAILABLE);
					}
					change = current
							.cancelWithProviderSession(
									expectedSessionId, USER_CANCEL_REASON, PaymentChangeSource.USER, now)
							.orElse(null);
				} else if (!expectedSessionId.equals(attachedSessionId)) {
					throw new BusinessException(ErrorCode.CHECKOUT_SESSION_UNAVAILABLE);
				} else {
					change = current
							.cancel(USER_CANCEL_REASON, PaymentChangeSource.USER, now)
							.orElse(null);
				}

				if (change != null) {
					paymentRepositoryPort.update(current, change);
					log.info(
							"결제 취소 반영. paymentUuid={}, from={}, to={}, source={}, sessionId={}",
							paymentUuid,
							change.previousStatus(),
							change.currentStatus(),
							PaymentChangeSource.USER,
							current.getProviderSessionId());
				}
			});
		} catch (ConcurrentPaymentUpdateException concurrent) {
			return resolveAfterConcurrentCancel(paymentUuid, concurrent);
		} catch (InvalidPaymentStateTransitionException invalid) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
		}

		return requireCanceledResult(paymentUuid);
	}

	private CancelPaymentResult resolveAfterConcurrentCancel(
			UUID paymentUuid, ConcurrentPaymentUpdateException concurrent) {
		Payment latest = paymentRepositoryPort
				.findByPaymentUuid(paymentUuid)
				.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
		if (latest.getStatus() == PaymentStatus.CANCELED) {
			return toResult(latest);
		}
		if (latest.getStatus() == PaymentStatus.SUCCEEDED
				|| latest.getStatus() == PaymentStatus.REFUNDED) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
		}
		if (latest.getStatus() == PaymentStatus.FAILED) {
			throw new BusinessException(ErrorCode.PAYMENT_NOT_COMPLETED);
		}
		throw concurrent;
	}

	private CancelPaymentResult requireCanceledResult(UUID paymentUuid) {
		Payment canceled = paymentRepositoryPort
				.findByPaymentUuid(paymentUuid)
				.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
		if (canceled.getStatus() != PaymentStatus.CANCELED) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
		}
		return toResult(canceled);
	}

	private static void assertCancelableStatus(PaymentStatus status) {
		if (status == PaymentStatus.FAILED) {
			throw new BusinessException(ErrorCode.PAYMENT_NOT_COMPLETED);
		}
		if (status != PaymentStatus.READY && status != PaymentStatus.PROCESSING) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
		}
	}

	static boolean isWithinStripeIdempotencyRetention(Instant termsAgreedAt, Instant now) {
		Objects.requireNonNull(termsAgreedAt, "termsAgreedAt");
		Objects.requireNonNull(now, "now");
		return !termsAgreedAt.isBefore(now.minus(STRIPE_IDEMPOTENCY_RETENTION));
	}

	private static CancelPaymentResult toResult(Payment payment) {
		return new CancelPaymentResult(
				payment.getPaymentUuid(), payment.getStatus().name(), payment.getCanceledAt());
	}
}
