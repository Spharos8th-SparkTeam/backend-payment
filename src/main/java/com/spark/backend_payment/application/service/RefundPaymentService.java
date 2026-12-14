package com.spark.backend_payment.application.service;

import com.spark.backend_payment.application.StripeRefundIdempotencyKeys;
import com.spark.backend_payment.application.port.in.RefundPaymentResult;
import com.spark.backend_payment.application.port.in.RefundPaymentUseCase;
import com.spark.backend_payment.application.port.out.PaymentRefundRepositoryPort;
import com.spark.backend_payment.application.port.out.PaymentRepositoryPort;
import com.spark.backend_payment.application.port.out.StripeRefundPort;
import com.spark.backend_payment.application.port.out.StripeRefundPort.CreateRefundCommand;
import com.spark.backend_payment.application.port.out.StripeRefundPort.RefundResult;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.config.StripeProperties;
import com.spark.backend_payment.domain.exception.ConcurrentPaymentUpdateException;
import com.spark.backend_payment.domain.exception.ConcurrentRefundUpdateException;
import com.spark.backend_payment.domain.exception.IdempotencyKeyConflictException;
import com.spark.backend_payment.domain.exception.InvalidRefundStateTransitionException;
import com.spark.backend_payment.domain.exception.RefundNotAllowedException;
import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentChangeSource;
import com.spark.backend_payment.domain.model.PaymentRefund;
import com.spark.backend_payment.domain.model.PaymentStatus;
import com.spark.backend_payment.domain.model.PaymentStatusChange;
import com.spark.backend_payment.domain.model.RefundStatus;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 사용자 전액 환불.
 *
 * <p>Stripe Refund 호출은 DB 트랜잭션 밖에서 수행한다. succeeded 확정 시에만 Payment를 REFUNDED로
 * 바꾸고, payment_refund / payment / payment_status_log 를 동일 TX에서 반영한다.
 */
@Slf4j
@Service
public class RefundPaymentService implements RefundPaymentUseCase {

	static final String USER_REFUND_STATUS_REASON = "사용자 결제 환불";

	/**
	 * Stripe API v1 멱등 키는 최소 약 24시간 보존된다. READY 환불 재생성은 이 시간 안에만
	 * 동일 Stripe 멱등 키({@code refund:{refundUuid}})로 시도한다. 경과 후에는 키 만료로 새
	 * Refund가 생길 수 있어 무조건 재요청하지 않는다.
	 */
	static final Duration STRIPE_IDEMPOTENCY_RETENTION = Duration.ofHours(24);

	private final PaymentRepositoryPort paymentRepositoryPort;
	private final PaymentRefundRepositoryPort paymentRefundRepositoryPort;
	private final StripeRefundPort stripeRefundPort;
	private final StripeProperties stripeProperties;
	private final TransactionTemplate transactionTemplate;
	private final PaymentEventOutboxRecorder paymentEventOutboxRecorder;
	private final Clock clock;

	@Autowired
	public RefundPaymentService(
			PaymentRepositoryPort paymentRepositoryPort,
			PaymentRefundRepositoryPort paymentRefundRepositoryPort,
			StripeRefundPort stripeRefundPort,
			StripeProperties stripeProperties,
			TransactionTemplate transactionTemplate,
			PaymentEventOutboxRecorder paymentEventOutboxRecorder) {
		this(
				paymentRepositoryPort,
				paymentRefundRepositoryPort,
				stripeRefundPort,
				stripeProperties,
				transactionTemplate,
				paymentEventOutboxRecorder,
				Clock.systemUTC());
	}

	RefundPaymentService(
			PaymentRepositoryPort paymentRepositoryPort,
			PaymentRefundRepositoryPort paymentRefundRepositoryPort,
			StripeRefundPort stripeRefundPort,
			StripeProperties stripeProperties,
			TransactionTemplate transactionTemplate,
			PaymentEventOutboxRecorder paymentEventOutboxRecorder,
			Clock clock) {
		this.paymentRepositoryPort = paymentRepositoryPort;
		this.paymentRefundRepositoryPort = paymentRefundRepositoryPort;
		this.stripeRefundPort = stripeRefundPort;
		this.stripeProperties = stripeProperties;
		this.transactionTemplate = transactionTemplate;
		this.paymentEventOutboxRecorder = paymentEventOutboxRecorder;
		this.clock = clock;
	}

	@Override
	public RefundPaymentResult refundPayment(
			UUID paymentUuid, UUID buyerUuid, String reason, String idempotencyKey) {
		Objects.requireNonNull(paymentUuid, "paymentUuid");
		Objects.requireNonNull(buyerUuid, "buyerUuid");
		if (reason == null || reason.isBlank()) {
			throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
		}
		if (idempotencyKey == null || idempotencyKey.isBlank()) {
			throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
		}

		Payment payment = paymentRepositoryPort
				.findByPaymentUuid(paymentUuid)
				.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
		payment.verifyBuyer(buyerUuid);

		Optional<PaymentRefund> byKey = paymentRefundRepositoryPort.findByIdempotencyKey(idempotencyKey);
		if (byKey.isPresent()) {
			return reuseExistingRefund(payment, byKey.get(), reason);
		}

		ClaimOutcome claim = claimNewOrExistingRefund(payment, reason, idempotencyKey);
		if (!claim.newlyCreated()) {
			return reuseExistingRefund(payment, claim.refund(), reason);
		}

		// Stripe에는 검증된 동일 paymentUuid/refundUuid만 전달한다.
		Payment stripePayment = paymentRepositoryPort
				.findByPaymentUuid(claim.refund().getPaymentUuid())
				.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
		RefundResult stripeResult = createStripeRefund(stripePayment, claim.refund());
		return applyStripeResult(claim.refund().getPaymentUuid(), claim.refund().getRefundUuid(), stripeResult);
	}

	private RefundPaymentResult reuseExistingRefund(
			Payment payment, PaymentRefund existing, String reason) {
		assertReusableExistingRefund(payment.getPaymentUuid(), reason, existing);

		if (existing.getStatus() == RefundStatus.SUCCEEDED
				|| existing.getStatus() == RefundStatus.FAILED
				|| existing.getStatus() == RefundStatus.PROCESSING) {
			Payment latest = paymentRepositoryPort
					.findByPaymentUuid(payment.getPaymentUuid())
					.orElse(payment);
			return toResult(latest, existing);
		}

		// READY: Stripe 결과 복구 시도
		if (existing.getProviderRefundId() != null) {
			RefundResult retrieved = stripeRefundPort
					.retrieveRefund(existing.getProviderRefundId())
					.orElseThrow(() -> new BusinessException(ErrorCode.BAD_GATEWAY));
			return applyStripeResult(payment.getPaymentUuid(), existing.getRefundUuid(), retrieved);
		}

		Instant now = clock.instant();
		if (existing.getCreatedAt() == null
				|| !isWithinStripeIdempotencyRetention(existing.getCreatedAt(), now)) {
			log.warn(
					"Stripe 멱등 키 보존 기간 경과로 환불 재요청을 거절. paymentUuid={}, refundUuid={}",
					payment.getPaymentUuid(),
					existing.getRefundUuid());
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
		}

		Payment stripePayment = paymentRepositoryPort
				.findByPaymentUuid(existing.getPaymentUuid())
				.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
		RefundResult created = createStripeRefund(stripePayment, existing);
		return applyStripeResult(payment.getPaymentUuid(), existing.getRefundUuid(), created);
	}

	/**
	 * 기존 환불 재사용 전 요청 일치 검증. 최초 조회·동시성 race·UNIQUE 충돌 복구 경로에 공통 적용.
	 */
	static void assertReusableExistingRefund(
			UUID requestedPaymentUuid, String requestedReason, PaymentRefund existing) {
		Objects.requireNonNull(requestedPaymentUuid, "requestedPaymentUuid");
		Objects.requireNonNull(requestedReason, "requestedReason");
		Objects.requireNonNull(existing, "existing");
		if (!existing.getPaymentUuid().equals(requestedPaymentUuid)) {
			throw new IdempotencyKeyConflictException("동일한 멱등 키에 다른 결제 환불이 존재합니다.");
		}
		if (!existing.getReason().equals(requestedReason)) {
			throw new IdempotencyKeyConflictException("동일한 멱등 키에 다른 요청 내용이 전달되었습니다.");
		}
	}

	static boolean isWithinStripeIdempotencyRetention(Instant createdAt, Instant now) {
		Objects.requireNonNull(createdAt, "createdAt");
		Objects.requireNonNull(now, "now");
		return !createdAt.isBefore(now.minus(STRIPE_IDEMPOTENCY_RETENTION));
	}

	private void assertNoBlockingRefund(UUID paymentUuid) {
		List<PaymentRefund> refunds = paymentRefundRepositoryPort.findByPaymentUuid(paymentUuid);
		boolean blocked = refunds.stream().anyMatch(PaymentRefund::blocksNewRefund);
		if (blocked) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
		}
	}

	/**
	 * 잠금 획득 후 동일 멱등 키를 신규 환불 가능 검사보다 먼저 확인한다. UNIQUE 충돌 시 롤백된 TX 밖에서
	 * 재조회·검증한다.
	 */
	private ClaimOutcome claimNewOrExistingRefund(
			Payment payment, String reason, String idempotencyKey) {
		UUID refundUuid = UUID.randomUUID();
		try {
			return transactionTemplate.execute(status -> {
				Payment current = paymentRepositoryPort
						.findByPaymentUuidForUpdate(payment.getPaymentUuid())
						.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));

				Optional<PaymentRefund> raced =
						paymentRefundRepositoryPort.findByIdempotencyKey(idempotencyKey);
				if (raced.isPresent()) {
					assertReusableExistingRefund(current.getPaymentUuid(), reason, raced.get());
					return new ClaimOutcome(raced.get(), false);
				}

				if (current.getStatus() != PaymentStatus.SUCCEEDED) {
					throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
				}

				assertNoBlockingRefund(current.getPaymentUuid());

				PaymentRefund refund = PaymentRefund.request(refundUuid, current, reason, idempotencyKey);
				paymentRefundRepositoryPort.insert(refund);
				return new ClaimOutcome(refund, true);
			});
		} catch (IdempotencyKeyConflictException conflict) {
			// insert UNIQUE 충돌로 TX는 rollback-only. 새 조회는 롤백된 TX 밖에서 수행한다.
			PaymentRefund existing = paymentRefundRepositoryPort
					.findByIdempotencyKey(idempotencyKey)
					.orElseThrow(() -> conflict);
			assertReusableExistingRefund(payment.getPaymentUuid(), reason, existing);
			return new ClaimOutcome(existing, false);
		} catch (RefundNotAllowedException notAllowed) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
		}
	}

	private RefundResult createStripeRefund(Payment payment, PaymentRefund refund) {
		if (!payment.getPaymentUuid().equals(refund.getPaymentUuid())) {
			throw new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR);
		}
		String paymentIntentId = payment.getProviderIntentId();
		String chargeId = payment.getProviderChargeId();
		if ((paymentIntentId == null || paymentIntentId.isBlank())
				&& (chargeId == null || chargeId.isBlank())) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
		}

		// 사용자 Idempotency-Key는 DB 멱등성만 담당. Stripe에는 refundUuid 기반 키를 쓴다.
		return stripeRefundPort.createRefund(
				new CreateRefundCommand(
						paymentIntentId,
						chargeId,
						payment.getAmount(),
						StripeRefundIdempotencyKeys.forRefund(refund.getRefundUuid()),
						payment.getPaymentUuid(),
						refund.getRefundUuid(),
						stripeProperties.getEnvironment()));
	}

	private RefundPaymentResult applyStripeResult(
			UUID paymentUuid, UUID refundUuid, RefundResult stripeResult) {
		Instant now = clock.instant();
		try {
			transactionTemplate.executeWithoutResult(status -> {
				PaymentRefund refund = paymentRefundRepositoryPort
						.findByRefundUuidForUpdate(refundUuid)
						.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
				RefundStatus previous = refund.getStatus();

				if (previous == RefundStatus.SUCCEEDED || previous == RefundStatus.FAILED) {
					return;
				}

				applyProviderOutcome(refund, stripeResult, now);
				if (refund.getStatus() != previous
						|| !Objects.equals(refund.getProviderRefundId(), stripeResult.refundId())) {
					paymentRefundRepositoryPort.update(refund, previous);
				}

				if (refund.getStatus() == RefundStatus.SUCCEEDED) {
					Payment payment = paymentRepositoryPort
							.findByPaymentUuidForUpdate(paymentUuid)
							.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
					PaymentStatusChange change = payment
							.refund(
									refund.getAmount(),
									USER_REFUND_STATUS_REASON,
									PaymentChangeSource.USER)
							.orElse(null);
					if (change != null) {
						paymentRepositoryPort.update(payment, change);
						paymentEventOutboxRecorder.recordPaymentRefunded(payment, refund);
						log.info(
								"결제 환불 반영. paymentUuid={}, refundUuid={}, from={}, to={}",
								paymentUuid,
								refundUuid,
								change.previousStatus(),
								change.currentStatus());
					}
				}
			});
		} catch (ConcurrentRefundUpdateException | ConcurrentPaymentUpdateException concurrent) {
			PaymentRefund latestRefund = paymentRefundRepositoryPort
					.findByRefundUuid(refundUuid)
					.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
			if (latestRefund.getStatus() == RefundStatus.SUCCEEDED
					|| latestRefund.getStatus() == RefundStatus.PROCESSING
					|| latestRefund.getStatus() == RefundStatus.FAILED) {
				Payment latestPayment = paymentRepositoryPort
						.findByPaymentUuid(paymentUuid)
						.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
				return toResult(latestPayment, latestRefund);
			}
			throw concurrent;
		} catch (InvalidRefundStateTransitionException | RefundNotAllowedException invalid) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
		}

		PaymentRefund refund = paymentRefundRepositoryPort
				.findByRefundUuid(refundUuid)
				.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
		Payment payment = paymentRepositoryPort
				.findByPaymentUuid(paymentUuid)
				.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
		return toResult(payment, refund);
	}

	static void applyProviderOutcome(PaymentRefund refund, RefundResult stripeResult, Instant now) {
		String refundId = stripeResult.refundId();
		if (refundId == null || refundId.isBlank()) {
			throw new BusinessException(ErrorCode.BAD_GATEWAY);
		}

		if (stripeResult.isSucceeded()) {
			if (refund.getProviderRefundId() == null) {
				refund.markProcessing(refundId);
			} else if (!refundId.equals(refund.getProviderRefundId())) {
				throw new InvalidRefundStateTransitionException("기존 PG 환불 ID와 전달받은 PG 환불 ID가 일치하지 않습니다.");
			} else if (refund.getStatus() == RefundStatus.READY) {
				refund.markProcessing(refundId);
			}
			refund.succeed(refundId, stripeResult.amount(), stripeResult.currencyCode(), now);
			return;
		}

		if (stripeResult.isPending()) {
			if (refund.getStatus() == RefundStatus.READY
					|| refund.getProviderRefundId() == null
					|| refundId.equals(refund.getProviderRefundId())) {
				refund.markProcessing(refundId);
			}
			return;
		}

		if (stripeResult.isFailed() || stripeResult.isCanceled()) {
			String failureReason = stripeResult.failureReason();
			if (failureReason == null || failureReason.isBlank()) {
				failureReason = stripeResult.isCanceled() ? "Stripe refund canceled" : "Stripe refund failed";
			}
			if (refund.getStatus() == RefundStatus.READY) {
				refund.markProcessing(refundId);
			} else if (refund.getProviderRefundId() != null
					&& !refundId.equals(refund.getProviderRefundId())) {
				throw new InvalidRefundStateTransitionException(
						"기존 PG 환불 ID와 전달받은 PG 환불 ID가 일치하지 않습니다.");
			}
			refund.fail(truncate(failureReason, 500));
			return;
		}

		throw new BusinessException(ErrorCode.BAD_GATEWAY);
	}

	private static String truncate(String value, int maxLength) {
		if (value.length() <= maxLength) {
			return value;
		}
		return value.substring(0, maxLength);
	}

	private static RefundPaymentResult toResult(Payment payment, PaymentRefund refund) {
		return new RefundPaymentResult(
				payment.getPaymentUuid(),
				refund.getRefundUuid(),
				payment.getStatus().name(),
				refund.getStatus().name(),
				refund.getAmount().getAmount(),
				refund.getAmount().getCurrency().name(),
				refund.getCompletedAt());
	}

	private record ClaimOutcome(PaymentRefund refund, boolean newlyCreated) {}
}
