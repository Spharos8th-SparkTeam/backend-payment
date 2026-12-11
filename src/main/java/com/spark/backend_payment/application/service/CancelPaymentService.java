package com.spark.backend_payment.application.service;

import com.spark.backend_payment.application.port.in.CancelPaymentResult;
import com.spark.backend_payment.application.port.in.CancelPaymentUseCase;
import com.spark.backend_payment.application.port.out.PaymentRepositoryPort;
import com.spark.backend_payment.application.port.out.StripeCheckoutPort;
import com.spark.backend_payment.application.port.out.StripeCheckoutPort.CheckoutSessionResult;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.domain.exception.ConcurrentPaymentUpdateException;
import com.spark.backend_payment.domain.exception.InvalidPaymentStateTransitionException;
import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentChangeSource;
import com.spark.backend_payment.domain.model.PaymentStatus;
import com.spark.backend_payment.domain.model.PaymentStatusChange;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 사용자 결제 취소.
 *
 * <p>변경 출처: 취소 API는 {@link PaymentChangeSource#USER}. Session 만료 Webhook은 {@code WEBHOOK},
 * 생성 경로의 expired 복구는 {@code SYSTEM}. 경합 시 CAS 승자만 이력을 남기며, 이미 CANCELED면 멱등
 * 성공(기존 canceledAt 유지)한다.
 */
@Slf4j
@Service
public class CancelPaymentService implements CancelPaymentUseCase {

	static final String USER_CANCEL_REASON = "사용자 결제 취소";

	private final PaymentRepositoryPort paymentRepositoryPort;
	private final StripeCheckoutPort stripeCheckoutPort;
	private final TransactionTemplate transactionTemplate;

	public CancelPaymentService(
			PaymentRepositoryPort paymentRepositoryPort,
			StripeCheckoutPort stripeCheckoutPort,
			TransactionTemplate transactionTemplate) {
		this.paymentRepositoryPort = paymentRepositoryPort;
		this.stripeCheckoutPort = stripeCheckoutPort;
		this.transactionTemplate = transactionTemplate;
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
			// READY + Session 미연결: 생성 중일 수 있어 임의 취소하지 않는다.
			throw new BusinessException(ErrorCode.CHECKOUT_SESSION_UNAVAILABLE);
		}

		ensureCheckoutSessionExpired(sessionId);
		return commitUserCancel(paymentUuid, sessionId);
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

	private CancelPaymentResult commitUserCancel(UUID paymentUuid, String expectedSessionId) {
		Instant now = Instant.now();
		try {
			transactionTemplate.executeWithoutResult(status -> {
				Payment current = paymentRepositoryPort
						.findByPaymentUuidForUpdate(paymentUuid)
						.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));

				if (current.getStatus() == PaymentStatus.CANCELED) {
					return;
				}
				assertCancelableStatus(current.getStatus());

				if (current.getProviderSessionId() == null
						|| !expectedSessionId.equals(current.getProviderSessionId())) {
					throw new BusinessException(ErrorCode.CHECKOUT_SESSION_UNAVAILABLE);
				}

				PaymentStatusChange change = current
						.cancel(USER_CANCEL_REASON, PaymentChangeSource.USER, now)
						.orElse(null);
				if (change != null) {
					paymentRepositoryPort.update(current, change);
					log.info(
							"결제 취소 반영. paymentUuid={}, from={}, to={}, source={}",
							paymentUuid,
							change.previousStatus(),
							change.currentStatus(),
							PaymentChangeSource.USER);
				}
			});
		} catch (ConcurrentPaymentUpdateException concurrent) {
			Payment latest = paymentRepositoryPort
					.findByPaymentUuid(paymentUuid)
					.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
			if (latest.getStatus() == PaymentStatus.CANCELED) {
				return toResult(latest);
			}
			if (latest.getStatus() == PaymentStatus.SUCCEEDED
					|| latest.getStatus() == PaymentStatus.REFUNDED
					|| latest.getStatus() == PaymentStatus.FAILED) {
				throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
			}
			throw concurrent;
		} catch (InvalidPaymentStateTransitionException invalid) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
		}

		Payment canceled = paymentRepositoryPort
				.findByPaymentUuid(paymentUuid)
				.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
		if (canceled.getStatus() != PaymentStatus.CANCELED) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
		}
		return toResult(canceled);
	}

	private static void assertCancelableStatus(PaymentStatus status) {
		if (status != PaymentStatus.READY && status != PaymentStatus.PROCESSING) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
		}
	}

	private static CancelPaymentResult toResult(Payment payment) {
		return new CancelPaymentResult(
				payment.getPaymentUuid(), payment.getStatus().name(), payment.getCanceledAt());
	}
}
