package com.spark.backend_payment.application.service;

import com.spark.backend_payment.application.StripeCheckoutIdempotencyKeys;
import com.spark.backend_payment.application.port.in.CreatePaymentResult;
import com.spark.backend_payment.application.port.in.CreatePaymentUseCase;
import com.spark.backend_payment.application.port.out.CheckoutSessionCreationInProgressException;
import com.spark.backend_payment.application.port.out.CheckoutSessionCreationRejectedException;
import com.spark.backend_payment.application.port.out.PaymentRepositoryPort;
import com.spark.backend_payment.application.port.out.StripeCheckoutPort;
import com.spark.backend_payment.application.port.out.StripeCheckoutPort.CheckoutSessionResult;
import com.spark.backend_payment.application.port.out.StripeCheckoutPort.CreateCheckoutSessionCommand;
import com.spark.backend_payment.application.port.out.TradePaymentBoundPort;
import com.spark.backend_payment.application.port.out.TradeQueryPort;
import com.spark.backend_payment.application.port.out.TradeQueryPort.TradeSnapshot;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.config.StripeProperties;
import com.spark.backend_payment.domain.exception.ActivePaymentExistsException;
import com.spark.backend_payment.domain.exception.ConcurrentPaymentUpdateException;
import com.spark.backend_payment.domain.exception.IdempotencyKeyConflictException;
import com.spark.backend_payment.domain.model.CurrencyCode;
import com.spark.backend_payment.domain.model.Money;
import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentChangeSource;
import com.spark.backend_payment.domain.model.PaymentMethod;
import com.spark.backend_payment.domain.model.PaymentProvider;
import com.spark.backend_payment.domain.model.PaymentStatus;
import com.spark.backend_payment.domain.model.PaymentStatusChange;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class CreatePaymentService implements CreatePaymentUseCase {

	private static final String PAYABLE_PHASE = "AWAITING_PAYMENT";
	private static final Set<String> REPAYABLE_PAYMENT_STATUSES = Set.of("PENDING", "FAILED", "CANCELED");
	private static final BigDecimal STRIPE_MIN_USD = new BigDecimal("0.50");
	private static final String EXPIRED_SESSION_CANCEL_REASON = "Stripe Checkout Session expired";
	private static final String BOUND_FAILURE_CANCEL_REASON = "Payment bound failed";
	static final int BIND_RETRY_MAX_ATTEMPTS = 3;
	static final long BIND_RETRY_INTERVAL_MS = 100L;

	/**
	 * Stripe 멱등 키 처리 중 충돌 후 선행 Session 연결을 기다리는 정책.
	 * 내부 JWT TTL(60s)·서비스 간 호출 한도(1분)보다 짧게 두어 Gateway 타임아웃 전에 실패로 수렴한다.
	 * Stripe Session 생성은 보통 수 초 이내이므로 15회 × 200ms = 3.0s 로 제한한다.
	 */
	static final int SESSION_WAIT_MAX_ATTEMPTS = 15;

	static final long SESSION_WAIT_INTERVAL_MS = 200L;

	@FunctionalInterface
	interface Sleeper {
		void sleep(long millis) throws InterruptedException;
	}

	private final PaymentRepositoryPort paymentRepositoryPort;
	private final TradeQueryPort tradeQueryPort;
	private final TradePaymentBoundPort tradePaymentBoundPort;
	private final StripeCheckoutPort stripeCheckoutPort;
	private final StripeProperties stripeProperties;
	private final TransactionTemplate transactionTemplate;
	private final Sleeper sleeper;

	@Autowired
	public CreatePaymentService(
			PaymentRepositoryPort paymentRepositoryPort,
			TradeQueryPort tradeQueryPort,
			TradePaymentBoundPort tradePaymentBoundPort,
			StripeCheckoutPort stripeCheckoutPort,
			StripeProperties stripeProperties,
			TransactionTemplate transactionTemplate) {
		this(
				paymentRepositoryPort,
				tradeQueryPort,
				tradePaymentBoundPort,
				stripeCheckoutPort,
				stripeProperties,
				transactionTemplate,
				Thread::sleep);
	}

	CreatePaymentService(
			PaymentRepositoryPort paymentRepositoryPort,
			TradeQueryPort tradeQueryPort,
			TradePaymentBoundPort tradePaymentBoundPort,
			StripeCheckoutPort stripeCheckoutPort,
			StripeProperties stripeProperties,
			TransactionTemplate transactionTemplate,
			Sleeper sleeper) {
		this.paymentRepositoryPort = paymentRepositoryPort;
		this.tradeQueryPort = tradeQueryPort;
		this.tradePaymentBoundPort = tradePaymentBoundPort;
		this.stripeCheckoutPort = stripeCheckoutPort;
		this.stripeProperties = stripeProperties;
		this.transactionTemplate = transactionTemplate;
		this.sleeper = sleeper;
	}

	@Override
	public CreatePaymentResult createPayment(CreatePaymentCommand command) {
		validateCommand(command);

		return paymentRepositoryPort
				.findByIdempotencyKey(command.idempotencyKey())
				.map(existing -> reuseExistingPayment(existing, command))
				.orElseGet(() -> createNewPayment(command));
	}

	private CreatePaymentResult reuseExistingPayment(Payment existing, CreatePaymentCommand command) {
		existing.verifyBuyer(command.buyerUuid());
		existing.assertSameRequest(
				command.tradeUuid(),
				command.buyerUuid(),
				command.method(),
				command.termsCode(),
				command.termsVersion());

		if (existing.getStatus() == PaymentStatus.SUCCEEDED
				|| existing.getStatus() == PaymentStatus.REFUNDED) {
			throw new BusinessException(ErrorCode.ACTIVE_PAYMENT_EXISTS);
		}
		if (isEndedForRetry(existing)) {
			// 동일 멱등 키로는 신규 결제를 만들지 않는다. 종료가 확정된 경우에만 신규 키 사용을 안내한다.
			throw new BusinessException(ErrorCode.PAYMENT_RETRY_WITH_NEW_KEY);
		}

		// 금액 스냅샷은 유지하고, 거래 payable 여부만 재검증한다.
		assertTradeStillPayable(command);

		CheckoutSessionResult session = ensureCheckoutSession(existing, command);
		Payment refreshed = paymentRepositoryPort
				.findByPaymentUuid(existing.getPaymentUuid())
				.orElse(existing);
		throwIfEndedForRetry(refreshed, command);
		return bindAndReturn(refreshed, session.checkoutUrl(), true, command);
	}

	private CreatePaymentResult createNewPayment(CreatePaymentCommand command) {
		TradeSnapshot trade = loadPayableTrade(command);
		assertPayableTrade(trade, command.buyerUuid());

		Money amount = resolveAmount(trade);
		assertStripeMinimum(amount);

		Optional<Payment> activePayment = paymentRepositoryPort.findByTradeUuid(command.tradeUuid()).stream()
				.filter(Payment::blocksNewAttempt)
				.findFirst();
		if (activePayment.isPresent()) {
			Payment existing = activePayment.get();
			if (command.idempotencyKey().equals(existing.getIdempotencyKey())) {
				return reuseExistingPayment(existing, command);
			}
			// 다른 멱등 키: 기존 Session이 expired 로 확정되면 슬롯 해제 후 신규 진행
			if (!tryReleaseExpiredActivePayment(existing)) {
				throw new ActivePaymentExistsException("이미 진행 중이거나 완료된 결제가 있습니다.");
			}
		}

		UUID paymentUuid = UUID.randomUUID();
		Instant termsAgreedAt = Instant.now();
		Payment.Creation creation = Payment.create(
				paymentUuid,
				trade.tradeUuid(),
				command.buyerUuid(),
				trade.productUuid(),
				amount,
				command.method(),
				PaymentProvider.STRIPE,
				trade.productTitle(),
				command.termsCode(),
				command.termsVersion(),
				termsAgreedAt,
				command.idempotencyKey(),
				PaymentChangeSource.USER);

		try {
			// insert TX는 여기서 끝낸다. UNIQUE 충돌 시 rollback-only TX에서 재조회하지 않는다.
			transactionTemplate.executeWithoutResult(
					status -> paymentRepositoryPort.insert(creation.payment(), creation.statusChange()));
		} catch (IdempotencyKeyConflictException conflict) {
			return reclaimAfterIdempotencyConflict(command, conflict);
		} catch (ActivePaymentExistsException activeExists) {
			return reclaimAfterActiveTradeConflict(command, activeExists);
		}

		Payment payment = creation.payment();
		CheckoutSessionResult session = createCheckoutSessionForNewPayment(payment, command);
		attachSession(payment.getPaymentUuid(), session.sessionId(), command);

		Payment attached = paymentRepositoryPort
				.findByPaymentUuid(payment.getPaymentUuid())
				.orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR));
		return bindAndReturn(attached, session.checkoutUrl(), false, command);
	}

	private CreatePaymentResult reclaimAfterIdempotencyConflict(
			CreatePaymentCommand command, IdempotencyKeyConflictException conflict) {
		Payment existing = paymentRepositoryPort
				.findByIdempotencyKey(command.idempotencyKey())
				.orElseThrow(() -> conflict);
		return reuseExistingPayment(existing, command);
	}

	private CreatePaymentResult reclaimAfterActiveTradeConflict(
			CreatePaymentCommand command, ActivePaymentExistsException activeExists) {
		Optional<Payment> byKey = paymentRepositoryPort.findByIdempotencyKey(command.idempotencyKey());
		if (byKey.isPresent()) {
			return reuseExistingPayment(byKey.get(), command);
		}

		Optional<Payment> active = paymentRepositoryPort.findByTradeUuid(command.tradeUuid()).stream()
				.filter(Payment::blocksNewAttempt)
				.findFirst();
		if (active.isPresent() && tryReleaseExpiredActivePayment(active.get())) {
			// 만료 슬롯 해제 후 동일 요청으로 신규 생성을 다시 시도한다.
			return createNewPayment(command);
		}
		throw activeExists;
	}

	private CheckoutSessionResult ensureCheckoutSession(Payment payment, CreatePaymentCommand command) {
		if (payment.getProviderSessionId() != null) {
			return requireOpenCheckoutSession(payment);
		}

		if (!payment.canCreateCheckoutSession()) {
			throwIfEndedForRetry(payment, command);
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
		}

		CheckoutSessionResult created = createOrRecoverSession(payment, command);
		attachSession(payment.getPaymentUuid(), created.sessionId(), command);
		return created;
	}

	private CheckoutSessionResult createCheckoutSessionForNewPayment(
			Payment payment, CreatePaymentCommand command) {
		if (!payment.canCreateCheckoutSession()) {
			throwIfEndedForRetry(payment, command);
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
		}
		return createOrRecoverSession(payment, command);
	}

	private CheckoutSessionResult createOrRecoverSession(Payment payment, CreatePaymentCommand command) {
		try {
			return stripeCheckoutPort.createCheckoutSession(
					new CreateCheckoutSessionCommand(
							payment.getPaymentUuid(),
							payment.getTradeUuid(),
							payment.getProductNameSnapshot(),
							payment.getAmount(),
							StripeCheckoutIdempotencyKeys.forCheckoutSession(payment.getPaymentUuid()),
							stripeProperties.getEnvironment()));
		} catch (CheckoutSessionCreationInProgressException inProgress) {
			return waitForPeerAttachedSession(payment, command);
		} catch (CheckoutSessionCreationRejectedException rejected) {
			// 미생성 확정: TX 밖에서 실패를 커밋한 뒤 예외를 던져 롤백되지 않게 한다.
			markCheckoutSessionCreationFailed(
					payment.getPaymentUuid(), rejected.getFailureCode(), rejected.getMessage());
			throw new BusinessException(ErrorCode.BAD_GATEWAY);
		}
	}

	/**
	 * READY 이고 Session 미연결일 때만 FAILED로 확정한다.
	 * 동시 요청이 Session을 이미 연결했거나 상태가 바뀌었으면 덮어쓰지 않는다.
	 */
	private void markCheckoutSessionCreationFailed(
			UUID paymentUuid, String failureCode, String failureReason) {
		try {
			transactionTemplate.executeWithoutResult(status -> {
				Payment current = paymentRepositoryPort
						.findByPaymentUuidForUpdate(paymentUuid)
						.orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR));
				if (current.getProviderSessionId() != null) {
					return;
				}
				if (current.getStatus() != PaymentStatus.READY) {
					return;
				}
				PaymentStatusChange change = current
						.fail(failureCode, failureReason, PaymentChangeSource.SYSTEM, Instant.now())
						.orElse(null);
				if (change != null) {
					paymentRepositoryPort.update(current, change);
				}
			});
		} catch (ConcurrentPaymentUpdateException concurrent) {
			Payment latest = paymentRepositoryPort.findByPaymentUuid(paymentUuid).orElse(null);
			if (latest != null
					&& (latest.getStatus() == PaymentStatus.FAILED
							|| latest.getProviderSessionId() != null
							|| latest.getStatus() != PaymentStatus.READY)) {
				return;
			}
			throw concurrent;
		}
	}

	private CheckoutSessionResult waitForPeerAttachedSession(
			Payment expected, CreatePaymentCommand command) {
		for (int attempt = 0; attempt < SESSION_WAIT_MAX_ATTEMPTS; attempt++) {
			sleepQuietly(SESSION_WAIT_INTERVAL_MS);

			Payment current = paymentRepositoryPort
					.findByPaymentUuid(expected.getPaymentUuid())
					.orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR));

			if (current.getStatus() == PaymentStatus.SUCCEEDED
					|| current.getStatus() == PaymentStatus.REFUNDED) {
				throw new BusinessException(ErrorCode.ACTIVE_PAYMENT_EXISTS);
			}
			throwIfEndedForRetry(current, command);

			if (current.getProviderSessionId() != null) {
				return requireOpenCheckoutSession(current);
			}

			if (!current.canCreateCheckoutSession()) {
				throwIfEndedForRetry(current, command);
				throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
			}
		}

		throw new BusinessException(ErrorCode.BAD_GATEWAY);
	}

	/**
	 * open Session만 재사용한다. expired 확정 시에만 원장을 CANCELED로 커밋한 뒤 예외를 던진다.
	 * complete·조회 실패·불확실 상태는 취소하지 않는다.
	 */
	private CheckoutSessionResult requireOpenCheckoutSession(Payment payment) {
		String sessionId = payment.getProviderSessionId();
		if (sessionId == null || sessionId.isBlank()) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
		}

		CheckoutSessionResult existing = stripeCheckoutPort
				.retrieveCheckoutSession(sessionId)
				.orElseThrow(() -> new BusinessException(ErrorCode.CHECKOUT_SESSION_UNAVAILABLE));

		if (existing.isExpired()) {
			cancelExpiredCheckoutPayment(payment.getPaymentUuid(), sessionId);
			throw new BusinessException(ErrorCode.CHECKOUT_SESSION_UNAVAILABLE);
		}
		if (existing.isComplete()) {
			throw new BusinessException(ErrorCode.ACTIVE_PAYMENT_EXISTS);
		}
		if (!existing.isOpen() || existing.checkoutUrl() == null || existing.checkoutUrl().isBlank()) {
			throw new BusinessException(ErrorCode.CHECKOUT_SESSION_UNAVAILABLE);
		}
		return existing;
	}

	/**
	 * 다른 멱등 키 요청이 활성 결제를 만났을 때, Session expired 가 확정되면 슬롯을 해제한다.
	 * Session 미연결·complete·조회 실패는 해제하지 않는다.
	 */
	private boolean tryReleaseExpiredActivePayment(Payment active) {
		if (active.getStatus() == PaymentStatus.FAILED
				|| active.getStatus() == PaymentStatus.CANCELED) {
			return true;
		}
		if (active.getProviderSessionId() == null || active.getProviderSessionId().isBlank()) {
			// Session 생성 중 복구 정책 유지: 임의 취소하지 않는다.
			return false;
		}

		Optional<CheckoutSessionResult> retrieved = stripeCheckoutPort.retrieveCheckoutSession(
				active.getProviderSessionId());
		if (retrieved.isEmpty()) {
			// 조회 결과 불확실 — 취소하지 않는다.
			return false;
		}

		CheckoutSessionResult session = retrieved.get();
		if (session.isComplete()) {
			return false;
		}
		if (!session.isExpired()) {
			return false;
		}

		cancelExpiredCheckoutPayment(active.getPaymentUuid(), active.getProviderSessionId());
		Payment latest = paymentRepositoryPort
				.findByPaymentUuid(active.getPaymentUuid())
				.orElse(active);
		return latest.getStatus() == PaymentStatus.CANCELED;
	}

	/**
	 * Stripe 호출 밖에 둔 짧은 TX로 CANCELED 전이·이력을 커밋한다.
	 * 이후 BusinessException 이 나더라도 이미 커밋된 취소는 롤백되지 않는다.
	 */
	private void cancelExpiredCheckoutPayment(UUID paymentUuid, String expectedSessionId) {
		try {
			transactionTemplate.executeWithoutResult(status -> {
				Payment current = paymentRepositoryPort
						.findByPaymentUuidForUpdate(paymentUuid)
						.orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR));

				if (current.getStatus() == PaymentStatus.CANCELED) {
					return;
				}
				if (current.getProviderSessionId() == null
						|| !expectedSessionId.equals(current.getProviderSessionId())) {
					return;
				}
				if (current.getStatus() != PaymentStatus.READY
						&& current.getStatus() != PaymentStatus.PROCESSING) {
					return;
				}

				PaymentStatusChange change = current
						.cancel(EXPIRED_SESSION_CANCEL_REASON, PaymentChangeSource.SYSTEM, Instant.now())
						.orElse(null);
				if (change != null) {
					paymentRepositoryPort.update(current, change);
				}
			});
		} catch (ConcurrentPaymentUpdateException concurrent) {
			Payment latest = paymentRepositoryPort.findByPaymentUuid(paymentUuid).orElse(null);
			if (latest != null && latest.getStatus() == PaymentStatus.CANCELED) {
				return;
			}
			throw concurrent;
		}
	}

	private void attachSession(UUID paymentUuid, String sessionId, CreatePaymentCommand command) {
		try {
			transactionTemplate.executeWithoutResult(status -> {
				Payment current = paymentRepositoryPort
						.findByPaymentUuidForUpdate(paymentUuid)
						.orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR));
				throwIfEndedForRetry(current, command);
				PaymentStatusChange change =
						current.attachCheckoutSession(sessionId, PaymentChangeSource.SYSTEM).orElse(null);
				if (change != null) {
					paymentRepositoryPort.update(current, change);
				}
			});
		} catch (ConcurrentPaymentUpdateException concurrent) {
			Payment latest = paymentRepositoryPort.findByPaymentUuid(paymentUuid).orElse(null);
			if (latest != null) {
				throwIfEndedForRetry(latest, command);
			}
			throw concurrent;
		}
	}

	private void throwIfEndedForRetry(Payment payment, CreatePaymentCommand command) {
		if (isEndedForRetry(payment)) {
			throwRetryWithNewKeyIfEnded(payment, command);
		}
	}

	private void throwRetryWithNewKeyIfEnded(Payment payment, CreatePaymentCommand command) {
		payment.verifyBuyer(command.buyerUuid());
		payment.assertSameRequest(
				command.tradeUuid(),
				command.buyerUuid(),
				command.method(),
				command.termsCode(),
				command.termsVersion());
		if (isEndedForRetry(payment)) {
			throw new BusinessException(ErrorCode.PAYMENT_RETRY_WITH_NEW_KEY);
		}
	}

	private static boolean isEndedForRetry(Payment payment) {
		return payment.getStatus() == PaymentStatus.FAILED
				|| payment.getStatus() == PaymentStatus.CANCELED;
	}

	private void assertTradeStillPayable(CreatePaymentCommand command) {
		TradeSnapshot trade = loadPayableTrade(command);
		assertPayableTrade(trade, command.buyerUuid());
	}

	private CreatePaymentResult bindAndReturn(
			Payment payment, String checkoutUrl, boolean reused, CreatePaymentCommand command) {
		bindPaymentOrCleanup(payment, command);
		Payment latest = paymentRepositoryPort
				.findByPaymentUuid(payment.getPaymentUuid())
				.orElse(payment);
		if (latest.getStatus() == PaymentStatus.CANCELED
				|| latest.getStatus() == PaymentStatus.FAILED) {
			throw new BusinessException(ErrorCode.PAYMENT_RETRY_WITH_NEW_KEY);
		}
		if (latest.getStatus() == PaymentStatus.SUCCEEDED
				|| latest.getStatus() == PaymentStatus.REFUNDED) {
			throw new BusinessException(ErrorCode.ACTIVE_PAYMENT_EXISTS);
		}
		if (checkoutUrl == null || checkoutUrl.isBlank()) {
			throw new BusinessException(ErrorCode.CHECKOUT_SESSION_UNAVAILABLE);
		}
		return toResult(latest, checkoutUrl, reused);
	}

	private void bindPaymentOrCleanup(Payment payment, CreatePaymentCommand command) {
		TradeSnapshot trade;
		UUID previousPaymentUuid;
		try {
			trade = loadPayableTrade(command);
			assertPayableTrade(trade, command.buyerUuid());
			previousPaymentUuid = previousPaymentUuid(trade.paymentUuid(), payment.getPaymentUuid());
			assertPreviousPaymentRebindable(previousPaymentUuid);
		} catch (BusinessException exception) {
			// 인증·권한·통신 장애는 바인딩 거절이 아니므로 Session을 유지하고 동일 키 재시도를 허용한다.
			cleanupUnboundCheckoutIfRejected(payment, exception.getErrorCode());
			throw exception;
		}

		BusinessException lastUnavailable = null;
		for (int attempt = 0; attempt < BIND_RETRY_MAX_ATTEMPTS; attempt++) {
			try {
				tradePaymentBoundPort.bindPayment(
						command.tradeUuid(),
						command.buyerUuid(),
						command.internalToken(),
						payment.getPaymentUuid(),
						previousPaymentUuid);
				return;
			} catch (BusinessException exception) {
				if (exception.getErrorCode() != ErrorCode.PURCHASE_SERVICE_UNAVAILABLE) {
					cleanupUnboundCheckoutIfRejected(payment, exception.getErrorCode());
					throw exception;
				}
				lastUnavailable = exception;
				if (attempt + 1 < BIND_RETRY_MAX_ATTEMPTS) {
					sleepQuietly(BIND_RETRY_INTERVAL_MS);
				}
			}
		}

		if (confirmedBoundToCurrentPayment(command, payment)) {
			return;
		}
		// 재시도 이후에도 연결이 확인되지 않으면 거절로 보지 않고 Session을 유지한다.
		throw lastUnavailable == null
				? new BusinessException(ErrorCode.PURCHASE_SERVICE_UNAVAILABLE)
				: lastUnavailable;
	}

	private boolean confirmedBoundToCurrentPayment(CreatePaymentCommand command, Payment payment) {
		TradeSnapshot latest;
		try {
			latest = loadPayableTrade(command);
		} catch (BusinessException exception) {
			cleanupUnboundCheckoutIfRejected(payment, exception.getErrorCode());
			throw exception;
		}

		boolean boundToCurrentPayment = payment.getPaymentUuid().equals(latest.paymentUuid());
		try {
			assertPayableTrade(latest, command.buyerUuid());
		} catch (BusinessException exception) {
			cleanupUnboundCheckoutIfRejected(payment, exception.getErrorCode());
			throw exception;
		}
		return boundToCurrentPayment;
	}

	/**
	 * 인증·권한·통신 장애는 거래 거절이 아니므로 기존 Session을 유지한다.
	 * 거래 없음·결제 불가·배송지 누락처럼 결제 불가가 확정된 경우에만 정리한다.
	 */
	private void cleanupUnboundCheckoutIfRejected(Payment payment, ErrorCode errorCode) {
		if (isDefinitiveCheckoutRejection(errorCode)) {
			cleanupUnboundCheckout(payment);
		}
	}

	private static boolean isDefinitiveCheckoutRejection(ErrorCode errorCode) {
		return errorCode == ErrorCode.TRADE_NOT_PAYABLE
				|| errorCode == ErrorCode.TRADE_NOT_FOUND
				|| errorCode == ErrorCode.TRADE_BUYER_ADDRESS_REQUIRED;
	}

	private void assertPreviousPaymentRebindable(UUID previousPaymentUuid) {
		if (previousPaymentUuid == null) {
			return;
		}
		paymentRepositoryPort.findByPaymentUuid(previousPaymentUuid).ifPresent(previous -> {
			if (previous.getStatus() != PaymentStatus.FAILED
					&& previous.getStatus() != PaymentStatus.CANCELED) {
				throw new BusinessException(ErrorCode.TRADE_NOT_PAYABLE);
			}
		});
	}

	private static UUID previousPaymentUuid(UUID boundPaymentUuid, UUID currentPaymentUuid) {
		if (boundPaymentUuid == null || boundPaymentUuid.equals(currentPaymentUuid)) {
			return null;
		}
		return boundPaymentUuid;
	}

	private void cleanupUnboundCheckout(Payment payment) {
		Payment current = paymentRepositoryPort
				.findByPaymentUuid(payment.getPaymentUuid())
				.orElse(payment);
		String sessionId = current.getProviderSessionId();
		if (sessionId == null || sessionId.isBlank()) {
			return;
		}
		try {
			Optional<CheckoutSessionResult> expired = stripeCheckoutPort.expireCheckoutSession(sessionId);
			boolean expiredConfirmed = expired.isPresent() && expired.get().isExpired();
			if (!expiredConfirmed) {
				Optional<CheckoutSessionResult> retrieved =
						stripeCheckoutPort.retrieveCheckoutSession(sessionId);
				if (retrieved.isPresent() && retrieved.get().isComplete()) {
					return;
				}
				expiredConfirmed = retrieved.isPresent() && retrieved.get().isExpired();
			}
			if (expiredConfirmed) {
				cancelBoundFailurePayment(current.getPaymentUuid(), sessionId);
			}
		} catch (BusinessException cleanupFailed) {
			// Checkout URL은 반환하지 않고, 만료가 확정되지 않은 상태는 재시도로 복구한다.
		}
	}

	private void cancelBoundFailurePayment(UUID paymentUuid, String expectedSessionId) {
		try {
			transactionTemplate.executeWithoutResult(status -> {
				Payment current = paymentRepositoryPort
						.findByPaymentUuidForUpdate(paymentUuid)
						.orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR));
				if (current.getStatus() == PaymentStatus.CANCELED) {
					return;
				}
				if (current.getProviderSessionId() == null
						|| !expectedSessionId.equals(current.getProviderSessionId())) {
					return;
				}
				if (current.getStatus() != PaymentStatus.READY
						&& current.getStatus() != PaymentStatus.PROCESSING) {
					return;
				}
				PaymentStatusChange change = current
						.cancel(BOUND_FAILURE_CANCEL_REASON, PaymentChangeSource.SYSTEM, Instant.now())
						.orElse(null);
				if (change != null) {
					paymentRepositoryPort.update(current, change);
				}
			});
		} catch (ConcurrentPaymentUpdateException concurrent) {
			Payment latest = paymentRepositoryPort.findByPaymentUuid(paymentUuid).orElse(null);
			if (latest != null && latest.getStatus() == PaymentStatus.CANCELED) {
				return;
			}
			throw concurrent;
		}
	}

	private TradeSnapshot loadPayableTrade(CreatePaymentCommand command) {
		return tradeQueryPort
				.findPayableTrade(command.tradeUuid(), command.buyerUuid(), command.internalToken())
				.orElseThrow(() -> new BusinessException(ErrorCode.TRADE_NOT_FOUND));
	}

	private void sleepQuietly(long millis) {
		try {
			sleeper.sleep(millis);
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			throw new BusinessException(ErrorCode.BAD_GATEWAY);
		}
	}

	private static void validateCommand(CreatePaymentCommand command) {
		if (command.buyerUuid() == null
				|| command.internalToken() == null
				|| command.internalToken().isBlank()
				|| command.idempotencyKey() == null
				|| command.idempotencyKey().isBlank()
				|| command.tradeUuid() == null
				|| command.method() == null
				|| command.termsCode() == null
				|| command.termsCode().isBlank()
				|| command.termsVersion() == null
				|| command.termsVersion().isBlank()) {
			throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
		}
		if (!command.termsAgreed()) {
			throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
		}
		if (command.method() != PaymentMethod.CARD) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_REQUEST);
		}
	}

	private static void assertPayableTrade(TradeSnapshot trade, UUID buyerUuid) {
		if (!buyerUuid.equals(trade.buyerUuid())) {
			throw new BusinessException(ErrorCode.FORBIDDEN);
		}
		if (!PAYABLE_PHASE.equals(trade.phase())
				|| trade.paymentStatus() == null
				|| !REPAYABLE_PAYMENT_STATUSES.contains(trade.paymentStatus())
				|| trade.paidAt() != null) {
			throw new BusinessException(ErrorCode.TRADE_NOT_PAYABLE);
		}
	}

	private static Money resolveAmount(TradeSnapshot trade) {
		if (trade.productPriceAmount() == null) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_REQUEST);
		}
		BigDecimal delivery = trade.deliveryFeeAmount() == null
				? BigDecimal.ZERO
				: trade.deliveryFeeAmount();
		return Money.of(trade.productPriceAmount().add(delivery), CurrencyCode.USD);
	}

	private static void assertStripeMinimum(Money amount) {
		if (amount.getAmount().compareTo(STRIPE_MIN_USD) < 0) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_REQUEST);
		}
	}

	private static CreatePaymentResult toResult(Payment payment, String checkoutUrl, boolean reused) {
		return new CreatePaymentResult(
				payment.getPaymentUuid(),
				payment.getTradeUuid(),
				payment.getAmount().getAmount(),
				payment.getAmount().getCurrency().name(),
				payment.getStatus().name(),
				checkoutUrl,
				reused);
	}
}
