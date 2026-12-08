package com.spark.backend_payment.application.service;

import com.spark.backend_payment.application.port.in.CreatePaymentResult;
import com.spark.backend_payment.application.port.in.CreatePaymentUseCase;
import com.spark.backend_payment.application.port.out.PaymentRepositoryPort;
import com.spark.backend_payment.application.port.out.StripeCheckoutPort;
import com.spark.backend_payment.application.port.out.StripeCheckoutPort.CheckoutSessionResult;
import com.spark.backend_payment.application.port.out.StripeCheckoutPort.CreateCheckoutSessionCommand;
import com.spark.backend_payment.application.port.out.TradeQueryPort;
import com.spark.backend_payment.application.port.out.TradeQueryPort.TradeSnapshot;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.domain.exception.ActivePaymentExistsException;
import com.spark.backend_payment.domain.model.CurrencyCode;
import com.spark.backend_payment.domain.model.Money;
import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentChangeSource;
import com.spark.backend_payment.domain.model.PaymentProvider;
import com.spark.backend_payment.domain.model.PaymentStatus;
import com.spark.backend_payment.domain.model.PaymentStatusChange;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class CreatePaymentService implements CreatePaymentUseCase {

	private static final String PAYABLE_PHASE = "AWAITING_PAYMENT";
	private static final String PAYABLE_PAYMENT_STATUS = "PENDING";
	private static final BigDecimal STRIPE_MIN_USD = new BigDecimal("0.50");

	private final PaymentRepositoryPort paymentRepositoryPort;
	private final TradeQueryPort tradeQueryPort;
	private final StripeCheckoutPort stripeCheckoutPort;
	private final TransactionTemplate transactionTemplate;

	public CreatePaymentService(
			PaymentRepositoryPort paymentRepositoryPort,
			TradeQueryPort tradeQueryPort,
			StripeCheckoutPort stripeCheckoutPort,
			TransactionTemplate transactionTemplate) {
		this.paymentRepositoryPort = paymentRepositoryPort;
		this.tradeQueryPort = tradeQueryPort;
		this.stripeCheckoutPort = stripeCheckoutPort;
		this.transactionTemplate = transactionTemplate;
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
		if (existing.getStatus() == PaymentStatus.FAILED
				|| existing.getStatus() == PaymentStatus.CANCELED) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_STATE);
		}

		CheckoutSessionResult session = ensureCheckoutSession(existing);
		Payment refreshed = paymentRepositoryPort
				.findByPaymentUuid(existing.getPaymentUuid())
				.orElse(existing);
		return toResult(refreshed, session.checkoutUrl(), true);
	}

	private CreatePaymentResult createNewPayment(CreatePaymentCommand command) {
		TradeSnapshot trade = tradeQueryPort
				.findPayableTrade(command.tradeUuid(), command.buyerUuid(), command.internalToken())
				.orElseThrow(() -> new BusinessException(ErrorCode.TRADE_NOT_FOUND));
		assertPayableTrade(trade, command.buyerUuid());

		Money amount = resolveAmount(trade);
		assertStripeMinimum(amount);

		paymentRepositoryPort.findByTradeUuid(command.tradeUuid()).stream()
				.filter(Payment::blocksNewAttempt)
				.findFirst()
				.ifPresent(payment -> {
					throw new ActivePaymentExistsException("이미 진행 중이거나 완료된 결제가 있습니다.");
				});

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

		transactionTemplate.executeWithoutResult(
				status -> paymentRepositoryPort.insert(creation.payment(), creation.statusChange()));

		Payment payment = creation.payment();
		CheckoutSessionResult session = createOrRecoverSession(payment);
		attachSession(payment.getPaymentUuid(), session.sessionId());

		Payment attached = paymentRepositoryPort
				.findByPaymentUuid(payment.getPaymentUuid())
				.orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR));
		return toResult(attached, session.checkoutUrl(), false);
	}

	private CheckoutSessionResult ensureCheckoutSession(Payment payment) {
		if (payment.getProviderSessionId() != null) {
			CheckoutSessionResult existing = stripeCheckoutPort
					.retrieveCheckoutSession(payment.getProviderSessionId())
					.orElseThrow(() -> new BusinessException(ErrorCode.CHECKOUT_SESSION_UNAVAILABLE));
			if (!existing.isOpen() || existing.checkoutUrl() == null || existing.checkoutUrl().isBlank()) {
				throw new BusinessException(ErrorCode.CHECKOUT_SESSION_UNAVAILABLE);
			}
			return existing;
		}

		CheckoutSessionResult created = createOrRecoverSession(payment);
		if (payment.getStatus() == PaymentStatus.READY) {
			attachSession(payment.getPaymentUuid(), created.sessionId());
		}
		return created;
	}

	private CheckoutSessionResult createOrRecoverSession(Payment payment) {
		return stripeCheckoutPort.createCheckoutSession(
				new CreateCheckoutSessionCommand(
						payment.getPaymentUuid(),
						payment.getTradeUuid(),
						payment.getProductNameSnapshot(),
						payment.getAmount(),
						stripeIdempotencyKey(payment.getPaymentUuid())));
	}

	private void attachSession(UUID paymentUuid, String sessionId) {
		transactionTemplate.executeWithoutResult(status -> {
			Payment current = paymentRepositoryPort
					.findByPaymentUuidForUpdate(paymentUuid)
					.orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR));
			PaymentStatusChange change =
					current.attachCheckoutSession(sessionId, PaymentChangeSource.SYSTEM).orElse(null);
			if (change != null) {
				paymentRepositoryPort.update(current, change);
			}
		});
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
	}

	private static void assertPayableTrade(TradeSnapshot trade, UUID buyerUuid) {
		if (!buyerUuid.equals(trade.buyerUuid())) {
			throw new BusinessException(ErrorCode.FORBIDDEN);
		}
		if (!PAYABLE_PHASE.equals(trade.phase())
				|| !PAYABLE_PAYMENT_STATUS.equals(trade.paymentStatus())
				|| trade.paidAt() != null) {
			throw new BusinessException(ErrorCode.TRADE_NOT_PAYABLE);
		}
	}

	private static Money resolveAmount(TradeSnapshot trade) {
		BigDecimal product = trade.productPriceAmount();
		BigDecimal delivery = trade.deliveryFeeAmount() == null
				? BigDecimal.ZERO
				: trade.deliveryFeeAmount();
		return Money.of(product.add(delivery), CurrencyCode.USD);
	}

	private static void assertStripeMinimum(Money amount) {
		if (amount.getAmount().compareTo(STRIPE_MIN_USD) < 0) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_REQUEST);
		}
	}

	private static String stripeIdempotencyKey(UUID paymentUuid) {
		return "checkout-session:" + paymentUuid;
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
