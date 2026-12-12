package com.spark.backend_payment.application.service;

import com.spark.backend_payment.application.port.in.HandleStripeWebhookUseCase;
import com.spark.backend_payment.application.port.out.PaymentRefundRepositoryPort;
import com.spark.backend_payment.application.port.out.PaymentRepositoryPort;
import com.spark.backend_payment.application.port.out.PaymentWebhookRepositoryPort;
import com.spark.backend_payment.application.port.out.PaymentWebhookRepositoryPort.ClaimResult;
import com.spark.backend_payment.application.port.out.PaymentWebhookRepositoryPort.WebhookRecord;
import com.spark.backend_payment.application.port.out.StripeCheckoutPort;
import com.spark.backend_payment.application.port.out.StripeCheckoutPort.PaymentIntentSnapshot;
import com.spark.backend_payment.application.port.out.StripeRefundPort;
import com.spark.backend_payment.application.port.out.StripeRefundPort.RefundResult;
import com.spark.backend_payment.application.port.out.StripeWebhookVerificationPort;
import com.spark.backend_payment.application.port.out.StripeWebhookVerificationPort.CheckoutSessionEvent;
import com.spark.backend_payment.application.port.out.StripeWebhookVerificationPort.RefundEvent;
import com.spark.backend_payment.application.port.out.StripeWebhookVerificationPort.VerifiedStripeWebhookEvent;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.config.StripeProperties;
import com.spark.backend_payment.domain.exception.ConcurrentPaymentUpdateException;
import com.spark.backend_payment.domain.exception.ConcurrentRefundUpdateException;
import com.spark.backend_payment.domain.exception.InvalidPaymentStateTransitionException;
import com.spark.backend_payment.domain.exception.InvalidRefundStateTransitionException;
import com.spark.backend_payment.domain.exception.PaymentAmountMismatchException;
import com.spark.backend_payment.domain.exception.RefundNotAllowedException;
import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentChangeSource;
import com.spark.backend_payment.domain.model.PaymentRefund;
import com.spark.backend_payment.domain.model.PaymentStatus;
import com.spark.backend_payment.domain.model.PaymentStatusChange;
import com.spark.backend_payment.domain.model.PaymentWebhookStatus;
import com.spark.backend_payment.domain.model.RefundStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Service
public class HandleStripeWebhookService implements HandleStripeWebhookUseCase {

	static final String EVENT_CHECKOUT_SESSION_COMPLETED = "checkout.session.completed";
	static final String EVENT_CHECKOUT_SESSION_EXPIRED = "checkout.session.expired";
	static final String EVENT_PAYMENT_INTENT_SUCCEEDED = "payment_intent.succeeded";
	static final String EVENT_PAYMENT_INTENT_PAYMENT_FAILED = "payment_intent.payment_failed";
	static final String EVENT_REFUND_CREATED = "refund.created";
	static final String EVENT_REFUND_UPDATED = "refund.updated";
	static final String EVENT_REFUND_FAILED = "refund.failed";
	private static final String EXPIRED_SESSION_CANCEL_REASON = "Stripe Checkout Session expired";
	private static final String WEBHOOK_REFUND_STATUS_REASON = "Stripe refund webhook";
	private static final String WEBHOOK_REFUND_FAILURE_RESTORE_REASON = "Stripe refund failed after success";

	private final StripeWebhookVerificationPort verificationPort;
	private final PaymentWebhookRepositoryPort webhookRepositoryPort;
	private final PaymentRepositoryPort paymentRepositoryPort;
	private final PaymentRefundRepositoryPort paymentRefundRepositoryPort;
	private final StripeCheckoutPort stripeCheckoutPort;
	private final StripeRefundPort stripeRefundPort;
	private final StripeProperties stripeProperties;
	private final TransactionTemplate transactionTemplate;
	private final PaymentEventOutboxRecorder paymentEventOutboxRecorder;

	public HandleStripeWebhookService(
			StripeWebhookVerificationPort verificationPort,
			PaymentWebhookRepositoryPort webhookRepositoryPort,
			PaymentRepositoryPort paymentRepositoryPort,
			PaymentRefundRepositoryPort paymentRefundRepositoryPort,
			StripeCheckoutPort stripeCheckoutPort,
			StripeRefundPort stripeRefundPort,
			StripeProperties stripeProperties,
			TransactionTemplate transactionTemplate,
			PaymentEventOutboxRecorder paymentEventOutboxRecorder) {
		this.verificationPort = verificationPort;
		this.webhookRepositoryPort = webhookRepositoryPort;
		this.paymentRepositoryPort = paymentRepositoryPort;
		this.paymentRefundRepositoryPort = paymentRefundRepositoryPort;
		this.stripeCheckoutPort = stripeCheckoutPort;
		this.stripeRefundPort = stripeRefundPort;
		this.stripeProperties = stripeProperties;
		this.transactionTemplate = transactionTemplate;
		this.paymentEventOutboxRecorder = paymentEventOutboxRecorder;
	}

	@Override
	public void handleWebhook(String payload, String stripeSignature) {
		VerifiedStripeWebhookEvent event = verificationPort.verify(payload, stripeSignature);
		String eventId = event.eventId();
		String eventType = event.eventType();

		log.debug("Stripe 웹훅 수신. eventId={}, eventType={}", eventId, eventType);

		ClaimResult claim = webhookRepositoryPort.tryInsertReceived(eventId, null, eventType);
		if (claim == ClaimResult.ALREADY_PROCESSED) {
			log.debug("이미 처리된 Stripe 웹훅. eventId={}, eventType={}", eventId, eventType);
			return;
		}

		try {
			switch (eventType) {
				case EVENT_CHECKOUT_SESSION_COMPLETED -> handleCheckoutSessionCompleted(event);
				case EVENT_CHECKOUT_SESSION_EXPIRED -> handleCheckoutSessionExpired(event);
				case EVENT_PAYMENT_INTENT_SUCCEEDED, EVENT_PAYMENT_INTENT_PAYMENT_FAILED ->
						acknowledgeWithoutPaymentChange(eventId, null, "ignored:" + eventType);
				case EVENT_REFUND_CREATED, EVENT_REFUND_UPDATED, EVENT_REFUND_FAILED ->
						handleRefundEvent(event);
				default -> acknowledgeWithoutPaymentChange(eventId, null, "unsupported:" + eventType);
			}
		} catch (BusinessException exception) {
			throw exception;
		} catch (RuntimeException exception) {
			log.error(
					"Stripe 웹훅 처리 중 예기치 못한 오류. eventId={}, eventType={}",
					eventId,
					eventType,
					exception);
			throw new BusinessException(ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}
	}

	private void handleCheckoutSessionCompleted(VerifiedStripeWebhookEvent event) {
		CheckoutSessionEvent session = event
				.checkoutSession()
				.orElseThrow(() -> {
					failWebhookAndThrow(
							event.eventId(),
							null,
							"Checkout Session payload 역직렬화 실패",
							ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
					return new IllegalStateException("unreachable");
				});

		if (isForeignEnvironment(session.environmentMetadata())) {
			log.debug(
					"타 환경 Stripe Checkout completed 무시. eventId={}, sessionId={}, environment={}",
					event.eventId(),
					session.sessionId(),
					session.environmentMetadata());
			acknowledgeWithoutPaymentChange(event.eventId(), null, "foreign-environment");
			return;
		}

		if (!"paid".equalsIgnoreCase(session.paymentStatus())) {
			failWebhookAndThrow(
					event.eventId(),
					null,
					"payment_status가 paid가 아님: " + session.paymentStatus(),
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}

		Optional<Payment> mapped = paymentRepositoryPort.findByProviderSessionId(session.sessionId());
		if (mapped.isEmpty()) {
			log.warn(
					"Checkout Session에 매핑된 결제 없음. eventId={}, sessionId={}, environment={}",
					event.eventId(),
					session.sessionId(),
					session.environmentMetadata());
			throw new BusinessException(ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}

		Payment paymentSnapshot = mapped.get();
		UUID paymentUuid = paymentSnapshot.getPaymentUuid();
		assertSessionIdentifiers(event.eventId(), paymentSnapshot, session);

		String paymentIntentId = session.paymentIntentId();
		if (paymentIntentId == null || paymentIntentId.isBlank()) {
			failWebhookAndThrow(
					event.eventId(),
					paymentUuid,
					"Checkout Session에 PaymentIntent ID 없음",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}

		PaymentIntentSnapshot intent = stripeCheckoutPort
				.retrievePaymentIntent(paymentIntentId)
				.orElseThrow(() -> {
					log.warn(
							"PaymentIntent 조회 결과 없음. eventId={}, intentId={}",
							event.eventId(),
							paymentIntentId);
					return new BusinessException(ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
				});

		assertPaymentIntentMatches(event.eventId(), paymentSnapshot, session, intent);

		String chargeId = intent.latestChargeId();
		if (chargeId == null || chargeId.isBlank()) {
			log.warn(
					"PaymentIntent latest_charge 없음. eventId={}, intentId={}",
					event.eventId(),
					paymentIntentId);
			throw new BusinessException(ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}

		BigDecimal providerAmount = intent.amount();
		String providerCurrency = intent.currencyCode();
		Instant now = Instant.now();

		try {
			transactionTemplate.executeWithoutResult(status -> {
				WebhookRecord webhook = webhookRepositoryPort
						.findByProviderEventIdForUpdate(event.eventId())
						.orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR));
				if (webhook.status() == PaymentWebhookStatus.PROCESSED) {
					return;
				}

				Payment current = paymentRepositoryPort
						.findByProviderSessionIdForUpdate(session.sessionId())
						.orElseThrow(() -> new BusinessException(ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED));

				PaymentStatus previousStatus = current.getStatus();
				if (previousStatus == PaymentStatus.CANCELED
						|| previousStatus == PaymentStatus.FAILED) {
					throw new IntegrityWebhookException(
							current.getPaymentUuid(),
							"이미 종료된 결제에 paid 이벤트 수신. status=" + previousStatus);
				}

				if (previousStatus == PaymentStatus.SUCCEEDED
						|| previousStatus == PaymentStatus.REFUNDED) {
					assertAlreadyApprovedPaymentMatches(
							current, session.sessionId(), paymentIntentId, chargeId, providerAmount, providerCurrency);
					webhookRepositoryPort.markProcessed(event.eventId(), current.getPaymentUuid(), now);
					log.debug(
							"이미 승인된 결제 웹훅 멱등 처리. eventId={}, paymentUuid={}, status={}",
							event.eventId(),
							current.getPaymentUuid(),
							previousStatus);
					return;
				}

				if (previousStatus != PaymentStatus.PROCESSING) {
					throw new IntegrityWebhookException(
							current.getPaymentUuid(),
							"승인할 수 없는 결제 상태. status=" + previousStatus);
				}

				current.attachProviderIntentId(paymentIntentId);
				PaymentStatusChange change = current
						.succeed(
								chargeId,
								providerAmount,
								providerCurrency,
								PaymentChangeSource.WEBHOOK,
								now)
						.orElse(null);
				if (change != null) {
					paymentRepositoryPort.update(current, change);
					paymentEventOutboxRecorder.recordPaymentSucceeded(current);
				}

				webhookRepositoryPort.markProcessed(event.eventId(), current.getPaymentUuid(), now);
				log.info(
						"Checkout Session 결제 승인 반영. eventId={}, paymentUuid={}, sessionId={}, from={}, to={}",
						event.eventId(),
						current.getPaymentUuid(),
						session.sessionId(),
						previousStatus,
						current.getStatus());
			});
		} catch (IntegrityWebhookException integrity) {
			failWebhookAndThrow(
					event.eventId(),
					integrity.paymentUuid(),
					integrity.getMessage(),
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		} catch (PaymentAmountMismatchException mismatch) {
			failWebhookAndThrow(
					event.eventId(),
					paymentUuid,
					"금액 또는 통화 불일치",
					ErrorCode.PAYMENT_AMOUNT_MISMATCH);
		} catch (InvalidPaymentStateTransitionException invalid) {
			failWebhookAndThrow(
					event.eventId(),
					paymentUuid,
					"허용되지 않는 결제 상태 전이",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		} catch (ConcurrentPaymentUpdateException concurrent) {
			log.warn(
					"Checkout Session 승인 CAS 충돌. eventId={}, paymentUuid={}",
					event.eventId(),
					paymentUuid);
			throw new BusinessException(ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}
	}

	private void handleCheckoutSessionExpired(VerifiedStripeWebhookEvent event) {
		CheckoutSessionEvent session = event
				.checkoutSession()
				.orElseThrow(() -> {
					failWebhookAndThrow(
							event.eventId(),
							null,
							"Checkout Session payload 역직렬화 실패",
							ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
					return new IllegalStateException("unreachable");
				});

		if (isForeignEnvironment(session.environmentMetadata())) {
			log.debug(
					"타 환경 Stripe Checkout expired 무시. eventId={}, sessionId={}, environment={}",
					event.eventId(),
					session.sessionId(),
					session.environmentMetadata());
			acknowledgeWithoutPaymentChange(event.eventId(), null, "foreign-environment");
			return;
		}

		Optional<Payment> mapped = paymentRepositoryPort.findByProviderSessionId(session.sessionId());
		if (mapped.isEmpty()) {
			log.warn(
					"만료 이벤트에 매핑된 결제 없음. eventId={}, sessionId={}",
					event.eventId(),
					session.sessionId());
			throw new BusinessException(ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}

		UUID paymentUuid = mapped.get().getPaymentUuid();
		Instant now = Instant.now();

		try {
			transactionTemplate.executeWithoutResult(status -> {
				WebhookRecord webhook = webhookRepositoryPort
						.findByProviderEventIdForUpdate(event.eventId())
						.orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR));
				if (webhook.status() == PaymentWebhookStatus.PROCESSED) {
					return;
				}

				Payment current = paymentRepositoryPort
						.findByProviderSessionIdForUpdate(session.sessionId())
						.orElseThrow(() -> new BusinessException(ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED));

				PaymentStatus previous = current.getStatus();
				if (previous == PaymentStatus.SUCCEEDED || previous == PaymentStatus.REFUNDED) {
					log.debug(
							"승인된 결제에 대한 expired 무시. eventId={}, paymentUuid={}, status={}",
							event.eventId(),
							current.getPaymentUuid(),
							previous);
					webhookRepositoryPort.markProcessed(event.eventId(), current.getPaymentUuid(), now);
					return;
				}

				if (previous == PaymentStatus.CANCELED || previous == PaymentStatus.FAILED) {
					webhookRepositoryPort.markProcessed(event.eventId(), current.getPaymentUuid(), now);
					return;
				}

				PaymentStatusChange change = current
						.cancel(EXPIRED_SESSION_CANCEL_REASON, PaymentChangeSource.WEBHOOK, now)
						.orElse(null);
				if (change != null) {
					paymentRepositoryPort.update(current, change);
				}
				webhookRepositoryPort.markProcessed(event.eventId(), current.getPaymentUuid(), now);
				log.info(
						"Checkout Session 만료 반영. eventId={}, paymentUuid={}, from={}, to={}",
						event.eventId(),
						current.getPaymentUuid(),
						previous,
						current.getStatus());
			});
		} catch (ConcurrentPaymentUpdateException concurrent) {
			log.warn("Checkout Session 만료 CAS 충돌. eventId={}, paymentUuid={}", event.eventId(), paymentUuid);
			throw new BusinessException(ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		} catch (InvalidPaymentStateTransitionException invalid) {
			failWebhookAndThrow(
					event.eventId(),
					paymentUuid,
					"만료 상태 전이 실패",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}
	}

	private void acknowledgeWithoutPaymentChange(String eventId, UUID paymentUuid, String reason) {
		Instant now = Instant.now();
		transactionTemplate.executeWithoutResult(status -> {
			WebhookRecord webhook = webhookRepositoryPort
					.findByProviderEventIdForUpdate(eventId)
					.orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR));
			if (webhook.status() == PaymentWebhookStatus.PROCESSED) {
				return;
			}
			webhookRepositoryPort.markProcessed(eventId, paymentUuid, now);
		});
		log.debug("Stripe 웹훅 상태 변경 없이 완료. eventId={}, reason={}", eventId, reason);
	}

	/**
	 * SUCCEEDED/REFUNDED 재전달은 저장된 Session·Intent·Charge·금액이 일치할 때만 멱등 처리한다.
	 * 충돌 이벤트는 조용히 PROCESSED 하지 않는다.
	 */
	private static void assertAlreadyApprovedPaymentMatches(
			Payment payment,
			String sessionId,
			String paymentIntentId,
			String chargeId,
			BigDecimal providerAmount,
			String providerCurrency) {
		if (payment.getProviderSessionId() == null
				|| !payment.getProviderSessionId().equals(sessionId)) {
			throw new IntegrityWebhookException(
					payment.getPaymentUuid(), "승인된 결제의 Session ID 불일치");
		}
		if (payment.getProviderIntentId() == null
				|| !payment.getProviderIntentId().equals(paymentIntentId)) {
			throw new IntegrityWebhookException(
					payment.getPaymentUuid(), "승인된 결제의 PaymentIntent ID 불일치");
		}
		// succeed()는 동일 Charge면 empty, 다른 Charge/금액이면 도메인 예외
		payment
				.succeed(
						chargeId,
						providerAmount,
						providerCurrency,
						PaymentChangeSource.WEBHOOK,
						Instant.now())
				.ifPresent(ignored -> {
					throw new IntegrityWebhookException(
							payment.getPaymentUuid(), "승인된 결제에서 예상치 못한 상태 전이가 발생했습니다.");
				});
	}

	private void assertSessionIdentifiers(
			String eventId, Payment payment, CheckoutSessionEvent session) {
		UUID metadataPaymentUuid = parseUuidOrNull(session.paymentUuidMetadata());
		UUID clientReferenceUuid = parseUuidOrNull(session.clientReferenceId());
		UUID metadataTradeUuid = parseUuidOrNull(session.tradeUuidMetadata());

		if (metadataPaymentUuid != null && !metadataPaymentUuid.equals(payment.getPaymentUuid())) {
			failWebhookAndThrow(
					eventId,
					payment.getPaymentUuid(),
					"metadata paymentUuid 불일치",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}
		if (clientReferenceUuid != null && !clientReferenceUuid.equals(payment.getPaymentUuid())) {
			failWebhookAndThrow(
					eventId,
					payment.getPaymentUuid(),
					"client_reference_id 불일치",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}
		if (metadataTradeUuid != null && !metadataTradeUuid.equals(payment.getTradeUuid())) {
			failWebhookAndThrow(
					eventId,
					payment.getPaymentUuid(),
					"metadata tradeUuid 불일치",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}

		BigDecimal sessionAmount = session.amountMajorUnits().orElse(null);
		if (sessionAmount != null
				&& !payment.getAmount().matchesProvider(sessionAmount, session.currency())) {
			failWebhookAndThrow(
					eventId,
					payment.getPaymentUuid(),
					"Session 금액 또는 통화 불일치",
					ErrorCode.PAYMENT_AMOUNT_MISMATCH);
		}
	}

	private void assertPaymentIntentMatches(
			String eventId,
			Payment payment,
			CheckoutSessionEvent session,
			PaymentIntentSnapshot intent) {
		if (!"succeeded".equalsIgnoreCase(intent.status())) {
			failWebhookAndThrow(
					eventId,
					payment.getPaymentUuid(),
					"PaymentIntent 상태가 succeeded가 아님: " + intent.status(),
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}
		if (intent.paymentIntentId() == null
				|| !intent.paymentIntentId().equals(session.paymentIntentId())) {
			failWebhookAndThrow(
					eventId,
					payment.getPaymentUuid(),
					"PaymentIntent ID 불일치",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}
		if (payment.getProviderIntentId() != null
				&& !payment.getProviderIntentId().equals(intent.paymentIntentId())) {
			failWebhookAndThrow(
					eventId,
					payment.getPaymentUuid(),
					"저장된 Intent ID와 이벤트 Intent ID 불일치",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}

		UUID intentPaymentUuid = parseUuidOrNull(intent.paymentUuidMetadata());
		UUID intentTradeUuid = parseUuidOrNull(intent.tradeUuidMetadata());
		if (intentPaymentUuid != null && !intentPaymentUuid.equals(payment.getPaymentUuid())) {
			failWebhookAndThrow(
					eventId,
					payment.getPaymentUuid(),
					"PaymentIntent metadata paymentUuid 불일치",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}
		if (intentTradeUuid != null && !intentTradeUuid.equals(payment.getTradeUuid())) {
			failWebhookAndThrow(
					eventId,
					payment.getPaymentUuid(),
					"PaymentIntent metadata tradeUuid 불일치",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}
		if (isForeignEnvironment(intent.environmentMetadata())) {
			failWebhookAndThrow(
					eventId,
					payment.getPaymentUuid(),
					"PaymentIntent environment 불일치",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}
		if (intent.amount() == null
				|| intent.currencyCode() == null
				|| !payment.getAmount().matchesProvider(intent.amount(), intent.currencyCode())) {
			failWebhookAndThrow(
					eventId,
					payment.getPaymentUuid(),
					"PaymentIntent 금액 또는 통화 불일치",
					ErrorCode.PAYMENT_AMOUNT_MISMATCH);
		}
	}

	private void handleRefundEvent(VerifiedStripeWebhookEvent event) {
		RefundEvent refundEvent = event
				.refund()
				.orElseThrow(() -> {
					failWebhookAndThrow(
							event.eventId(),
							null,
							"Refund payload 역직렬화 실패",
							ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
					return new IllegalStateException("unreachable");
				});

		if (isForeignEnvironment(refundEvent.environmentMetadata())) {
			acknowledgeWithoutPaymentChange(event.eventId(), null, "foreign-environment");
			return;
		}

		PaymentRefund mapped = resolveRefund(refundEvent)
				.orElseThrow(() -> {
					failWebhookAndThrow(
							event.eventId(),
							parseUuidOrNull(refundEvent.paymentUuidMetadata()),
							"Refund 이벤트에 매핑된 환불 없음",
							ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
					return new IllegalStateException("unreachable");
				});

		RefundResult eventResult = toRefundResult(refundEvent);
		if (mapped.getStatus() == RefundStatus.SUCCEEDED
				&& (eventResult.isFailed() || eventResult.isCanceled())) {
			handlePostSuccessRefundFailure(event, mapped, refundEvent);
			return;
		}

		applyRefundEventInTransaction(event, mapped, refundEvent, eventResult);
	}

	/**
	 * SUCCEEDED 환불에 대한 실패 웹훅. Stripe 현재 상태를 TX 밖에서 재조회한 뒤에만 복구한다.
	 */
	private void handlePostSuccessRefundFailure(
			VerifiedStripeWebhookEvent event, PaymentRefund mapped, RefundEvent refundEvent) {
		String providerRefundId = mapped.getProviderRefundId();
		if (providerRefundId == null || providerRefundId.isBlank()) {
			failWebhookAndThrow(
					event.eventId(),
					mapped.getPaymentUuid(),
					"성공 환불에 PG 환불 ID가 없어 실패 복구 불가",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
			return;
		}

		RefundResult current;
		try {
			current = stripeRefundPort
					.retrieveRefund(providerRefundId)
					.orElseThrow(() -> new BusinessException(ErrorCode.BAD_GATEWAY));
		} catch (BusinessException exception) {
			failWebhookAndThrow(
					event.eventId(),
					mapped.getPaymentUuid(),
					"Stripe Refund 재조회 실패",
					exception.getErrorCode() == ErrorCode.BAD_GATEWAY
									|| exception.getErrorCode() == ErrorCode.INTERNAL_SERVER_ERROR
							? exception.getErrorCode()
							: ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
			return;
		}

		assertRefundResultIntegrity(event.eventId(), mapped, current);

		if (current.isSucceeded() || current.isPending()) {
			// 오래된 실패 이벤트. 현재 Stripe 상태가 성공/진행이면 DB를 바꾸지 않는다.
			acknowledgeWithoutPaymentChange(event.eventId(), mapped.getPaymentUuid(), "stale-refund-failure");
			return;
		}
		if (!current.isFailed() && !current.isCanceled()) {
			failWebhookAndThrow(
					event.eventId(),
					mapped.getPaymentUuid(),
					"Stripe Refund 재조회 상태 불확실",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
			return;
		}

		applyPostSuccessRefundFailureInTransaction(event, mapped.getRefundUuid(), current);
	}

	private void applyPostSuccessRefundFailureInTransaction(
			VerifiedStripeWebhookEvent event, UUID refundUuid, RefundResult confirmedFailure) {
		Instant now = Instant.now();
		try {
			transactionTemplate.executeWithoutResult(status -> {
				WebhookRecord webhook = webhookRepositoryPort
						.findByProviderEventIdForUpdate(event.eventId())
						.orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR));
				if (webhook.status() == PaymentWebhookStatus.PROCESSED) {
					return;
				}

				PaymentRefund refund = paymentRefundRepositoryPort
						.findByRefundUuidForUpdate(refundUuid)
						.orElseThrow(() -> new BusinessException(ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED));
				UUID lockedPaymentUuid = refund.getPaymentUuid();
				RefundStatus previous = refund.getStatus();

				if (previous == RefundStatus.FAILED
						&& Objects.equals(refund.getProviderRefundId(), confirmedFailure.refundId())) {
					webhookRepositoryPort.markProcessed(event.eventId(), lockedPaymentUuid, now);
					return;
				}

				if (previous != RefundStatus.SUCCEEDED
						|| !Objects.equals(refund.getProviderRefundId(), confirmedFailure.refundId())) {
					// 다른 환불 시도·상태가 끼어든 경우 오래된 실패로 덮지 않는다.
					webhookRepositoryPort.markProcessed(event.eventId(), lockedPaymentUuid, now);
					return;
				}

				String failureReason = confirmedFailure.failureReason();
				if (failureReason == null || failureReason.isBlank()) {
					failureReason = confirmedFailure.isCanceled()
							? "Stripe refund canceled"
							: "Stripe refund failed";
				}
				refund.failAfterSucceeded(
						truncateWebhookReason(failureReason), confirmedFailure.refundId());
				paymentRefundRepositoryPort.update(refund, previous);

				Payment payment = paymentRepositoryPort
						.findByPaymentUuidForUpdate(lockedPaymentUuid)
						.orElseThrow(() -> new BusinessException(ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED));
				PaymentStatusChange change = payment
						.restoreSucceededAfterRefundFailure(
								WEBHOOK_REFUND_FAILURE_RESTORE_REASON, PaymentChangeSource.WEBHOOK)
						.orElse(null);
				if (change != null) {
					paymentRepositoryPort.update(payment, change);
				}

				webhookRepositoryPort.markProcessed(event.eventId(), lockedPaymentUuid, now);
				log.info(
						"Stripe Refund 사후 실패 복구. eventId={}, refundUuid={}, paymentStatus={}",
						event.eventId(),
						refundUuid,
						payment.getStatus());
			});
		} catch (ConcurrentRefundUpdateException | ConcurrentPaymentUpdateException concurrent) {
			log.warn("Stripe Refund 사후 실패 CAS 충돌. eventId={}, refundUuid={}", event.eventId(), refundUuid);
			throw new BusinessException(ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		} catch (InvalidRefundStateTransitionException
				| RefundNotAllowedException
				| InvalidPaymentStateTransitionException invalid) {
			failWebhookAndThrow(
					event.eventId(),
					null,
					"환불 사후 실패 상태 전이 실패",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		} catch (PaymentAmountMismatchException mismatch) {
			failWebhookAndThrow(
					event.eventId(), null, "환불 금액 불일치", ErrorCode.PAYMENT_AMOUNT_MISMATCH);
		}
	}

	private void applyRefundEventInTransaction(
			VerifiedStripeWebhookEvent event,
			PaymentRefund mapped,
			RefundEvent refundEvent,
			RefundResult stripeResult) {
		UUID paymentUuid = mapped.getPaymentUuid();
		UUID refundUuid = mapped.getRefundUuid();
		Instant now = Instant.now();

		try {
			transactionTemplate.executeWithoutResult(status -> {
				WebhookRecord webhook = webhookRepositoryPort
						.findByProviderEventIdForUpdate(event.eventId())
						.orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR));
				if (webhook.status() == PaymentWebhookStatus.PROCESSED) {
					return;
				}

				PaymentRefund refund = paymentRefundRepositoryPort
						.findByRefundUuidForUpdate(refundUuid)
						.orElseThrow(() -> new BusinessException(ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED));
				RefundStatus previous = refund.getStatus();

				assertRefundEventIntegrity(event.eventId(), refund, refundEvent);

				// 종료 상태에 대한 일반 역순/중복 이벤트는 상태를 되돌리지 않는다.
				if (previous == RefundStatus.SUCCEEDED || previous == RefundStatus.FAILED) {
					webhookRepositoryPort.markProcessed(event.eventId(), paymentUuid, now);
					return;
				}

				RefundPaymentService.applyProviderOutcome(refund, stripeResult, now);
				if (refund.getStatus() != previous
						|| !java.util.Objects.equals(refund.getProviderRefundId(), refundEvent.refundId())) {
					paymentRefundRepositoryPort.update(refund, previous);
				}

				if (refund.getStatus() == RefundStatus.SUCCEEDED) {
					Payment payment = paymentRepositoryPort
							.findByPaymentUuidForUpdate(paymentUuid)
							.orElseThrow(
									() -> new BusinessException(ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED));
					PaymentStatusChange change = payment
							.refund(
									refund.getAmount(),
									WEBHOOK_REFUND_STATUS_REASON,
									PaymentChangeSource.WEBHOOK)
							.orElse(null);
					if (change != null) {
						paymentRepositoryPort.update(payment, change);
						paymentEventOutboxRecorder.recordPaymentRefunded(payment, refund);
					}
				}

				webhookRepositoryPort.markProcessed(event.eventId(), paymentUuid, now);
				log.info(
						"Stripe Refund 웹훅 반영. eventId={}, refundUuid={}, refundStatus={}",
						event.eventId(),
						refundUuid,
						refund.getStatus());
			});
		} catch (ConcurrentRefundUpdateException | ConcurrentPaymentUpdateException concurrent) {
			log.warn(
					"Stripe Refund 웹훅 CAS 충돌. eventId={}, refundUuid={}",
					event.eventId(),
					refundUuid);
			throw new BusinessException(ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		} catch (InvalidRefundStateTransitionException
				| RefundNotAllowedException
				| InvalidPaymentStateTransitionException invalid) {
			failWebhookAndThrow(
					event.eventId(),
					paymentUuid,
					"환불 상태 전이 실패",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		} catch (PaymentAmountMismatchException mismatch) {
			failWebhookAndThrow(
					event.eventId(), paymentUuid, "환불 금액 불일치", ErrorCode.PAYMENT_AMOUNT_MISMATCH);
		}
	}

	private void assertRefundResultIntegrity(
			String eventId, PaymentRefund refund, RefundResult stripeResult) {
		if (stripeResult.refundId() == null
				|| !stripeResult.refundId().equals(refund.getProviderRefundId())) {
			failWebhookAndThrow(
					eventId,
					refund.getPaymentUuid(),
					"재조회 Refund ID 불일치",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}
		UUID paymentUuidMeta = parseUuidOrNull(stripeResult.paymentUuidMetadata());
		if (paymentUuidMeta != null && !paymentUuidMeta.equals(refund.getPaymentUuid())) {
			failWebhookAndThrow(
					eventId,
					refund.getPaymentUuid(),
					"재조회 metadata paymentUuid 불일치",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}
		UUID refundUuidMeta = parseUuidOrNull(stripeResult.refundUuidMetadata());
		if (refundUuidMeta != null && !refundUuidMeta.equals(refund.getRefundUuid())) {
			failWebhookAndThrow(
					eventId,
					refund.getPaymentUuid(),
					"재조회 metadata refundUuid 불일치",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}
		if (isForeignEnvironment(stripeResult.environmentMetadata())) {
			failWebhookAndThrow(
					eventId,
					refund.getPaymentUuid(),
					"재조회 environment 불일치",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}
		Payment payment = paymentRepositoryPort
				.findByPaymentUuid(refund.getPaymentUuid())
				.orElseThrow(() -> new BusinessException(ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED));
		if (stripeResult.paymentIntentId() != null
				&& payment.getProviderIntentId() != null
				&& !stripeResult.paymentIntentId().equals(payment.getProviderIntentId())) {
			failWebhookAndThrow(
					eventId,
					payment.getPaymentUuid(),
					"재조회 PaymentIntent 불일치",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}
		if (stripeResult.chargeId() != null
				&& payment.getProviderChargeId() != null
				&& !stripeResult.chargeId().equals(payment.getProviderChargeId())) {
			failWebhookAndThrow(
					eventId,
					payment.getPaymentUuid(),
					"재조회 Charge 불일치",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}
		if (stripeResult.amount() != null
				|| (stripeResult.currencyCode() != null && !stripeResult.currencyCode().isBlank())) {
			if (!refund.getAmount().matchesProvider(stripeResult.amount(), stripeResult.currencyCode())) {
				failWebhookAndThrow(
						eventId,
						refund.getPaymentUuid(),
						"재조회 금액 또는 통화 불일치",
						ErrorCode.PAYMENT_AMOUNT_MISMATCH);
			}
		}
	}

	private static String truncateWebhookReason(String value) {
		if (value.length() <= 500) {
			return value;
		}
		return value.substring(0, 500);
	}

	private Optional<PaymentRefund> resolveRefund(RefundEvent refundEvent) {
		if (refundEvent.refundId() != null && !refundEvent.refundId().isBlank()) {
			Optional<PaymentRefund> byProvider =
					paymentRefundRepositoryPort.findByProviderRefundId(refundEvent.refundId());
			if (byProvider.isPresent()) {
				return byProvider;
			}
		}
		UUID refundUuid = parseUuidOrNull(refundEvent.refundUuidMetadata());
		if (refundUuid != null) {
			return paymentRefundRepositoryPort.findByRefundUuid(refundUuid);
		}
		return Optional.empty();
	}

	private void assertRefundEventIntegrity(
			String eventId, PaymentRefund refund, RefundEvent refundEvent) {
		UUID paymentUuidMeta = parseUuidOrNull(refundEvent.paymentUuidMetadata());
		if (paymentUuidMeta != null && !paymentUuidMeta.equals(refund.getPaymentUuid())) {
			failWebhookAndThrow(
					eventId,
					refund.getPaymentUuid(),
					"Refund metadata paymentUuid 불일치",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}
		UUID refundUuidMeta = parseUuidOrNull(refundEvent.refundUuidMetadata());
		if (refundUuidMeta != null && !refundUuidMeta.equals(refund.getRefundUuid())) {
			failWebhookAndThrow(
					eventId,
					refund.getPaymentUuid(),
					"Refund metadata refundUuid 불일치",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}
		Payment payment = paymentRepositoryPort
				.findByPaymentUuid(refund.getPaymentUuid())
				.orElseThrow(() -> new BusinessException(ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED));
		if (refundEvent.paymentIntentId() != null
				&& payment.getProviderIntentId() != null
				&& !refundEvent.paymentIntentId().equals(payment.getProviderIntentId())) {
			failWebhookAndThrow(
					eventId,
					payment.getPaymentUuid(),
					"Refund PaymentIntent 불일치",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}
		if (refundEvent.chargeId() != null
				&& payment.getProviderChargeId() != null
				&& !refundEvent.chargeId().equals(payment.getProviderChargeId())) {
			failWebhookAndThrow(
					eventId,
					payment.getPaymentUuid(),
					"Refund Charge 불일치",
					ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		}
		if (refundEvent.amountMinor() != null || (refundEvent.currency() != null && !refundEvent.currency().isBlank())) {
			if (!refund
					.getAmount()
					.matchesProvider(refundEvent.amountMajorUnits().orElse(null), refundEvent.currency())) {
				failWebhookAndThrow(
						eventId,
						refund.getPaymentUuid(),
						"Refund 금액 또는 통화 불일치",
						ErrorCode.PAYMENT_AMOUNT_MISMATCH);
			}
		}
	}

	private static RefundResult toRefundResult(RefundEvent event) {
		return new RefundResult(
				event.refundId(),
				event.status(),
				event.amountMajorUnits().orElse(null),
				event.currency(),
				event.failureReason(),
				event.paymentIntentId(),
				event.chargeId(),
				event.paymentUuidMetadata(),
				event.refundUuidMetadata(),
				event.environmentMetadata());
	}

	private boolean isForeignEnvironment(String eventEnvironment) {
		if (eventEnvironment == null || eventEnvironment.isBlank()) {
			return false;
		}
		String configured = stripeProperties.getEnvironment();
		return configured != null
				&& !configured.isBlank()
				&& !configured.equalsIgnoreCase(eventEnvironment.trim());
	}

	private void failWebhookAndThrow(
			String eventId, UUID paymentUuid, String errorMessage, ErrorCode errorCode) {
		markFailedSeparately(eventId, paymentUuid, errorMessage);
		log.warn(
				"Stripe 웹훅 처리 실패 기록. eventId={}, paymentUuid={}, reason={}",
				eventId,
				paymentUuid,
				errorMessage);
		throw new BusinessException(errorCode);
	}

	private void markFailedSeparately(String eventId, UUID paymentUuid, String errorMessage) {
		try {
			transactionTemplate.executeWithoutResult(status -> {
				webhookRepositoryPort.markFailed(eventId, paymentUuid, errorMessage, Instant.now());
			});
		} catch (RuntimeException exception) {
			log.error("웹훅 FAILED 기록 실패. eventId={}", eventId, exception);
		}
	}

	private static UUID parseUuidOrNull(String value) {
		if (value == null || value.isBlank()) {
			return null;
		}
		try {
			return UUID.fromString(value.trim());
		} catch (IllegalArgumentException exception) {
			return null;
		}
	}

	private static final class IntegrityWebhookException extends RuntimeException {
		private final UUID paymentUuid;

		private IntegrityWebhookException(UUID paymentUuid, String message) {
			super(message);
			this.paymentUuid = paymentUuid;
		}

		private UUID paymentUuid() {
			return paymentUuid;
		}
	}
}
