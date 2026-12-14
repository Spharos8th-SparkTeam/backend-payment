package com.spark.backend_payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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
import com.spark.backend_payment.domain.model.CurrencyCode;
import com.spark.backend_payment.domain.model.Money;
import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentChangeSource;
import com.spark.backend_payment.domain.model.PaymentMethod;
import com.spark.backend_payment.domain.model.PaymentProvider;
import com.spark.backend_payment.domain.model.PaymentRefund;
import com.spark.backend_payment.domain.model.PaymentStatus;
import com.spark.backend_payment.domain.model.PaymentWebhookStatus;
import com.spark.backend_payment.domain.model.RefundStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

@ExtendWith(MockitoExtension.class)
class HandleStripeWebhookServiceTest {

	private static final UUID PAYMENT = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
	private static final UUID TRADE = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
	private static final UUID BUYER = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
	private static final UUID PRODUCT = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd");
	private static final String SESSION_ID = "cs_test_1";
	private static final String INTENT_ID = "pi_test_1";
	private static final String CHARGE_ID = "ch_test_1";
	private static final String EVENT_ID = "evt_test_1";
	private static final UUID REFUND = UUID.fromString("eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee");
	private static final String PROVIDER_REFUND_ID = "re_test_1";

	@Mock
	private StripeWebhookVerificationPort verificationPort;

	@Mock
	private PaymentWebhookRepositoryPort webhookRepositoryPort;

	@Mock
	private PaymentRepositoryPort paymentRepositoryPort;

	@Mock
	private PaymentRefundRepositoryPort paymentRefundRepositoryPort;

	@Mock
	private StripeCheckoutPort stripeCheckoutPort;

	@Mock
	private StripeRefundPort stripeRefundPort;

	@Mock
	private TransactionTemplate transactionTemplate;

	@Mock
	private PaymentEventOutboxRecorder paymentEventOutboxRecorder;

	private HandleStripeWebhookService service;

	@BeforeEach
	void setUp() {
		StripeProperties properties = new StripeProperties();
		properties.setEnvironment("local");
		service = new HandleStripeWebhookService(
				verificationPort,
				webhookRepositoryPort,
				paymentRepositoryPort,
				paymentRefundRepositoryPort,
				stripeCheckoutPort,
				stripeRefundPort,
				properties,
				transactionTemplate,
				paymentEventOutboxRecorder);
		org.mockito.Mockito.lenient()
				.doAnswer(invocation -> {
					Consumer<TransactionStatus> callback = invocation.getArgument(0);
					callback.accept(null);
					return null;
				})
				.when(transactionTemplate)
				.executeWithoutResult(any());
	}

	@Test
	@DisplayName("checkout.session.completed 는 PROCESSING 결제를 SUCCEEDED 로 승인한다")
	void completesPaidCheckoutSession() {
		Payment processing = processingPayment();
		when(verificationPort.verify("payload", "sig"))
				.thenReturn(completedEvent("local", "paid"));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "checkout.session.completed"))
				.thenReturn(ClaimResult.CLAIMED);
		when(paymentRepositoryPort.findByProviderSessionId(SESSION_ID))
				.thenReturn(Optional.of(processing));
		when(stripeCheckoutPort.retrievePaymentIntent(INTENT_ID))
				.thenReturn(Optional.of(succeededIntent("local")));
		when(webhookRepositoryPort.findByProviderEventIdForUpdate(EVENT_ID))
				.thenReturn(Optional.of(receivedWebhook()));
		when(paymentRepositoryPort.findByProviderSessionIdForUpdate(SESSION_ID))
				.thenReturn(Optional.of(processingPayment()));

		service.handleWebhook("payload", "sig");

		ArgumentCaptor<Payment> paymentCaptor = ArgumentCaptor.forClass(Payment.class);
		verify(paymentRepositoryPort).update(paymentCaptor.capture(), any());
		assertThat(paymentCaptor.getValue().getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
		assertThat(paymentCaptor.getValue().getProviderIntentId()).isEqualTo(INTENT_ID);
		assertThat(paymentCaptor.getValue().getProviderChargeId()).isEqualTo(CHARGE_ID);
		verify(paymentEventOutboxRecorder).recordPaymentSucceeded(paymentCaptor.getValue());
		verify(webhookRepositoryPort).markProcessed(eq(EVENT_ID), eq(PAYMENT), any());
	}

	@Test
	@DisplayName("이미 PROCESSED 된 이벤트는 결제 변경 없이 성공한다")
	void alreadyProcessedReturnsWithoutPaymentUpdate() {
		when(verificationPort.verify("payload", "sig"))
				.thenReturn(completedEvent("local", "paid"));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "checkout.session.completed"))
				.thenReturn(ClaimResult.ALREADY_PROCESSED);

		service.handleWebhook("payload", "sig");

		verify(paymentRepositoryPort, never()).update(any(), any());
		verify(stripeCheckoutPort, never()).retrievePaymentIntent(any());
	}

	@Test
	@DisplayName("타 환경 이벤트는 상태 변경 없이 PROCESSED 한다")
	void ignoresForeignEnvironment() {
		when(verificationPort.verify("payload", "sig"))
				.thenReturn(completedEvent("prod", "paid"));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "checkout.session.completed"))
				.thenReturn(ClaimResult.CLAIMED);
		when(webhookRepositoryPort.findByProviderEventIdForUpdate(EVENT_ID))
				.thenReturn(Optional.of(receivedWebhook()));

		service.handleWebhook("payload", "sig");

		verify(paymentRepositoryPort, never()).findByProviderSessionId(any());
		verify(webhookRepositoryPort).markProcessed(eq(EVENT_ID), isNull(), any());
	}

	@Test
	@DisplayName("environment metadata 가 없어도 Session ID 로 매핑되면 승인한다")
	void acceptsLegacySessionWithoutEnvironment() {
		Payment processing = processingPayment();
		when(verificationPort.verify("payload", "sig"))
				.thenReturn(completedEvent(null, "paid"));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "checkout.session.completed"))
				.thenReturn(ClaimResult.CLAIMED);
		when(paymentRepositoryPort.findByProviderSessionId(SESSION_ID))
				.thenReturn(Optional.of(processing));
		when(stripeCheckoutPort.retrievePaymentIntent(INTENT_ID))
				.thenReturn(Optional.of(succeededIntent(null)));
		when(webhookRepositoryPort.findByProviderEventIdForUpdate(EVENT_ID))
				.thenReturn(Optional.of(receivedWebhook()));
		when(paymentRepositoryPort.findByProviderSessionIdForUpdate(SESSION_ID))
				.thenReturn(Optional.of(processingPayment()));

		service.handleWebhook("payload", "sig");

		verify(paymentRepositoryPort).update(any(), any());
		verify(webhookRepositoryPort).markProcessed(eq(EVENT_ID), eq(PAYMENT), any());
	}

	@Test
	@DisplayName("현재 환경 결제 매핑 실패는 5xx 로 드러내고 RECEIVED 를 유지한다")
	void unmappedCurrentEnvironmentEventReturns5xx() {
		when(verificationPort.verify("payload", "sig"))
				.thenReturn(completedEvent("local", "paid"));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "checkout.session.completed"))
				.thenReturn(ClaimResult.CLAIMED);
		when(paymentRepositoryPort.findByProviderSessionId(SESSION_ID)).thenReturn(Optional.empty());

		assertThatThrownBy(() -> service.handleWebhook("payload", "sig"))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		verify(webhookRepositoryPort, never()).markProcessed(any(), any(), any());
		verify(webhookRepositoryPort, never()).markFailed(any(), any(), any(), any());
	}

	@Test
	@DisplayName("금액 불일치는 webhook FAILED 후 non-2xx 를 반환한다")
	void amountMismatchMarksWebhookFailed() {
		when(verificationPort.verify("payload", "sig"))
				.thenReturn(completedEvent("local", "paid", 9999L));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "checkout.session.completed"))
				.thenReturn(ClaimResult.CLAIMED);
		when(paymentRepositoryPort.findByProviderSessionId(SESSION_ID))
				.thenReturn(Optional.of(processingPayment()));

		assertThatThrownBy(() -> service.handleWebhook("payload", "sig"))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.PAYMENT_AMOUNT_MISMATCH);
		verify(webhookRepositoryPort).markFailed(eq(EVENT_ID), eq(PAYMENT), any(), any());
		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("이미 SUCCEEDED 결제에 동일 승인 정보가 오면 이력 없이 멱등 처리한다")
	void succeededPaymentIsIdempotentWithoutStatusUpdate() {
		Payment succeeded = approvedPayment();
		when(verificationPort.verify("payload", "sig"))
				.thenReturn(completedEvent("local", "paid"));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "checkout.session.completed"))
				.thenReturn(ClaimResult.CLAIMED);
		when(paymentRepositoryPort.findByProviderSessionId(SESSION_ID))
				.thenReturn(Optional.of(succeeded));
		when(stripeCheckoutPort.retrievePaymentIntent(INTENT_ID))
				.thenReturn(Optional.of(succeededIntent("local")));
		when(webhookRepositoryPort.findByProviderEventIdForUpdate(EVENT_ID))
				.thenReturn(Optional.of(receivedWebhook()));
		when(paymentRepositoryPort.findByProviderSessionIdForUpdate(SESSION_ID))
				.thenReturn(Optional.of(copySucceeded(succeeded)));

		service.handleWebhook("payload", "sig");

		verify(paymentRepositoryPort, never()).update(any(), any());
		verify(webhookRepositoryPort).markProcessed(eq(EVENT_ID), eq(PAYMENT), any());
	}

	@Test
	@DisplayName("SUCCEEDED 결제에 다른 Charge ID 가 오면 충돌로 기록한다")
	void succeededPaymentWithConflictingChargeFails() {
		Payment succeeded = approvedPayment();
		when(verificationPort.verify("payload", "sig"))
				.thenReturn(completedEvent("local", "paid"));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "checkout.session.completed"))
				.thenReturn(ClaimResult.CLAIMED);
		when(paymentRepositoryPort.findByProviderSessionId(SESSION_ID))
				.thenReturn(Optional.of(succeeded));
		when(stripeCheckoutPort.retrievePaymentIntent(INTENT_ID))
				.thenReturn(Optional.of(new PaymentIntentSnapshot(
						INTENT_ID,
						"succeeded",
						"ch_other",
						new BigDecimal("25.00"),
						"usd",
						PAYMENT.toString(),
						TRADE.toString(),
						"local")));
		when(webhookRepositoryPort.findByProviderEventIdForUpdate(EVENT_ID))
				.thenReturn(Optional.of(receivedWebhook()));
		when(paymentRepositoryPort.findByProviderSessionIdForUpdate(SESSION_ID))
				.thenReturn(Optional.of(copySucceeded(succeeded)));

		assertThatThrownBy(() -> service.handleWebhook("payload", "sig"))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		verify(paymentRepositoryPort, never()).update(any(), any());
		verify(webhookRepositoryPort).markFailed(eq(EVENT_ID), eq(PAYMENT), any(), any());
	}

	@Test
	@DisplayName("SUCCEEDED 결제에 다른 Intent ID 가 오면 충돌로 기록한다")
	void succeededPaymentWithConflictingIntentFails() {
		Payment succeeded = approvedPayment();
		VerifiedStripeWebhookEvent conflictingIntentEvent = new VerifiedStripeWebhookEvent(
				EVENT_ID,
				"checkout.session.completed",
				Optional.of(new CheckoutSessionEvent(
						SESSION_ID,
						"paid",
						"pi_other",
						2500L,
						"usd",
						PAYMENT.toString(),
						PAYMENT.toString(),
						TRADE.toString(),
						"local")),
				Optional.empty());
		when(verificationPort.verify("payload", "sig")).thenReturn(conflictingIntentEvent);
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "checkout.session.completed"))
				.thenReturn(ClaimResult.CLAIMED);
		when(paymentRepositoryPort.findByProviderSessionId(SESSION_ID))
				.thenReturn(Optional.of(succeeded));
		when(stripeCheckoutPort.retrievePaymentIntent("pi_other"))
				.thenReturn(Optional.of(new PaymentIntentSnapshot(
						"pi_other",
						"succeeded",
						CHARGE_ID,
						new BigDecimal("25.00"),
						"usd",
						PAYMENT.toString(),
						TRADE.toString(),
						"local")));

		assertThatThrownBy(() -> service.handleWebhook("payload", "sig"))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		verify(paymentRepositoryPort, never()).update(any(), any());
		verify(paymentRepositoryPort, never()).findByProviderSessionIdForUpdate(any());
		verify(webhookRepositoryPort).markFailed(eq(EVENT_ID), eq(PAYMENT), any(), any());
	}

	@Test
	@DisplayName("REFUNDED 결제에 동일 승인 정보가 오면 멱등 처리한다")
	void refundedPaymentIsIdempotentWithoutStatusUpdate() {
		Payment refunded = approvedPayment();
		refunded.refund(
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				"환불",
				PaymentChangeSource.ADMIN);
		when(verificationPort.verify("payload", "sig"))
				.thenReturn(completedEvent("local", "paid"));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "checkout.session.completed"))
				.thenReturn(ClaimResult.CLAIMED);
		when(paymentRepositoryPort.findByProviderSessionId(SESSION_ID))
				.thenReturn(Optional.of(refunded));
		when(stripeCheckoutPort.retrievePaymentIntent(INTENT_ID))
				.thenReturn(Optional.of(succeededIntent("local")));
		when(webhookRepositoryPort.findByProviderEventIdForUpdate(EVENT_ID))
				.thenReturn(Optional.of(receivedWebhook()));
		when(paymentRepositoryPort.findByProviderSessionIdForUpdate(SESSION_ID))
				.thenReturn(Optional.of(copyRefunded(refunded)));

		service.handleWebhook("payload", "sig");

		verify(paymentRepositoryPort, never()).update(any(), any());
		verify(webhookRepositoryPort).markProcessed(eq(EVENT_ID), eq(PAYMENT), any());
	}

	@Test
	@DisplayName("CANCELED 결제에 paid 이벤트는 정합성 오류로 기록한다")
	void canceledPaymentWithPaidEventIsIntegrityFailure() {
		Payment canceled = processingPayment();
		canceled.cancel("expired", PaymentChangeSource.SYSTEM, Instant.parse("2026-01-01T01:00:00Z"));
		when(verificationPort.verify("payload", "sig"))
				.thenReturn(completedEvent("local", "paid"));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "checkout.session.completed"))
				.thenReturn(ClaimResult.CLAIMED);
		when(paymentRepositoryPort.findByProviderSessionId(SESSION_ID))
				.thenReturn(Optional.of(canceled));
		when(stripeCheckoutPort.retrievePaymentIntent(INTENT_ID))
				.thenReturn(Optional.of(succeededIntent("local")));
		when(webhookRepositoryPort.findByProviderEventIdForUpdate(EVENT_ID))
				.thenReturn(Optional.of(receivedWebhook()));
		when(paymentRepositoryPort.findByProviderSessionIdForUpdate(SESSION_ID))
				.thenReturn(Optional.of(copyCanceled(canceled)));

		assertThatThrownBy(() -> service.handleWebhook("payload", "sig"))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.STRIPE_WEBHOOK_PROCESSING_FAILED);
		verify(webhookRepositoryPort).markFailed(eq(EVENT_ID), eq(PAYMENT), any(), any());
		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("checkout.session.expired 는 PROCESSING 을 CANCELED 로 바꾼다")
	void expiresProcessingPayment() {
		when(verificationPort.verify("payload", "sig"))
				.thenReturn(expiredEvent("local"));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "checkout.session.expired"))
				.thenReturn(ClaimResult.CLAIMED);
		when(paymentRepositoryPort.findByProviderSessionId(SESSION_ID))
				.thenReturn(Optional.of(processingPayment()));
		when(webhookRepositoryPort.findByProviderEventIdForUpdate(EVENT_ID))
				.thenReturn(Optional.of(receivedWebhook()));
		when(paymentRepositoryPort.findByProviderSessionIdForUpdate(SESSION_ID))
				.thenReturn(Optional.of(processingPayment()));

		service.handleWebhook("payload", "sig");

		ArgumentCaptor<Payment> paymentCaptor = ArgumentCaptor.forClass(Payment.class);
		verify(paymentRepositoryPort).update(paymentCaptor.capture(), any());
		assertThat(paymentCaptor.getValue().getStatus()).isEqualTo(PaymentStatus.CANCELED);
		verify(webhookRepositoryPort).markProcessed(eq(EVENT_ID), eq(PAYMENT), any());
	}

	@Test
	@DisplayName("이미 CANCELED 결제에 expired 는 Session ID로 조회하고 이력 없이 멱등 처리한다")
	void expiredOnCanceledPaymentIsIdempotent() {
		Payment canceled = processingPayment();
		canceled.cancel("사용자 결제 취소", PaymentChangeSource.USER, Instant.parse("2026-01-01T01:00:00Z"));
		when(verificationPort.verify("payload", "sig")).thenReturn(expiredEvent("local"));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "checkout.session.expired"))
				.thenReturn(ClaimResult.CLAIMED);
		when(paymentRepositoryPort.findByProviderSessionId(SESSION_ID))
				.thenReturn(Optional.of(canceled));
		when(webhookRepositoryPort.findByProviderEventIdForUpdate(EVENT_ID))
				.thenReturn(Optional.of(receivedWebhook()));
		when(paymentRepositoryPort.findByProviderSessionIdForUpdate(SESSION_ID))
				.thenReturn(Optional.of(canceled));

		service.handleWebhook("payload", "sig");

		verify(paymentRepositoryPort, never()).update(any(), any());
		verify(webhookRepositoryPort).markProcessed(eq(EVENT_ID), eq(PAYMENT), any());
	}

	@Test
	@DisplayName("SUCCEEDED 결제에 대한 expired 는 상태를 바꾸지 않는다")
	void expiredDoesNotReverseSucceeded() {
		Payment succeeded = processingPayment();
		succeeded.attachProviderIntentId(INTENT_ID);
		succeeded.succeed(
				CHARGE_ID,
				new BigDecimal("25.00"),
				"USD",
				PaymentChangeSource.WEBHOOK,
				Instant.parse("2026-01-01T02:00:00Z"));
		when(verificationPort.verify("payload", "sig"))
				.thenReturn(expiredEvent("local"));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "checkout.session.expired"))
				.thenReturn(ClaimResult.CLAIMED);
		when(paymentRepositoryPort.findByProviderSessionId(SESSION_ID))
				.thenReturn(Optional.of(succeeded));
		when(webhookRepositoryPort.findByProviderEventIdForUpdate(EVENT_ID))
				.thenReturn(Optional.of(receivedWebhook()));
		when(paymentRepositoryPort.findByProviderSessionIdForUpdate(SESSION_ID))
				.thenReturn(Optional.of(copySucceeded(succeeded)));

		service.handleWebhook("payload", "sig");

		verify(paymentRepositoryPort, never()).update(any(), any());
		verify(webhookRepositoryPort).markProcessed(eq(EVENT_ID), eq(PAYMENT), any());
	}

	@Test
	@DisplayName("payment_intent.succeeded 는 결제 상태를 변경하지 않는다")
	void ignoresPaymentIntentSucceeded() {
		when(verificationPort.verify("payload", "sig"))
				.thenReturn(new VerifiedStripeWebhookEvent(
						EVENT_ID, "payment_intent.succeeded", Optional.empty(), Optional.empty()));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "payment_intent.succeeded"))
				.thenReturn(ClaimResult.CLAIMED);
		when(webhookRepositoryPort.findByProviderEventIdForUpdate(EVENT_ID))
				.thenReturn(Optional.of(receivedWebhook()));

		service.handleWebhook("payload", "sig");

		verify(paymentRepositoryPort, never()).update(any(), any());
		verify(webhookRepositoryPort).markProcessed(eq(EVENT_ID), isNull(), any());
	}

	@Test
	@DisplayName("payment_intent.payment_failed 는 즉시 FAILED 로 바꾸지 않는다")
	void ignoresPaymentIntentFailed() {
		when(verificationPort.verify("payload", "sig"))
				.thenReturn(new VerifiedStripeWebhookEvent(
						EVENT_ID, "payment_intent.payment_failed", Optional.empty(), Optional.empty()));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "payment_intent.payment_failed"))
				.thenReturn(ClaimResult.CLAIMED);
		when(webhookRepositoryPort.findByProviderEventIdForUpdate(EVENT_ID))
				.thenReturn(Optional.of(receivedWebhook()));

		service.handleWebhook("payload", "sig");

		verify(paymentRepositoryPort, never()).update(any(), any());
		verify(webhookRepositoryPort).markProcessed(eq(EVENT_ID), isNull(), any());
	}

	@Test
	@DisplayName("refund.updated succeeded 는 환불과 결제를 함께 반영한다")
	void refundUpdatedSucceededMarksPaymentRefunded() {
		PaymentRefund processing = processingRefund();
		Payment succeeded = approvedPayment();
		when(verificationPort.verify("payload", "sig")).thenReturn(refundEvent("succeeded"));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "refund.updated"))
				.thenReturn(ClaimResult.CLAIMED);
		when(paymentRefundRepositoryPort.findByProviderRefundId(PROVIDER_REFUND_ID))
				.thenReturn(Optional.of(processing));
		when(webhookRepositoryPort.findByProviderEventIdForUpdate(EVENT_ID))
				.thenReturn(Optional.of(receivedWebhook()));
		when(paymentRefundRepositoryPort.findByRefundUuidForUpdate(REFUND))
				.thenReturn(Optional.of(processingRefund()));
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT)).thenReturn(Optional.of(succeeded));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(PAYMENT))
				.thenReturn(Optional.of(copySucceeded(succeeded)));

		service.handleWebhook("payload", "sig");

		verify(paymentRefundRepositoryPort).update(any(PaymentRefund.class), eq(RefundStatus.PROCESSING));
		verify(paymentRepositoryPort).update(any(Payment.class), any());
		verify(paymentEventOutboxRecorder).recordPaymentRefunded(any(Payment.class), any(PaymentRefund.class));
		verify(webhookRepositoryPort).markProcessed(eq(EVENT_ID), eq(PAYMENT), any());
	}

	@Test
	@DisplayName("refund.updated pending 은 PROCESSING 을 유지하고 결제 상태를 바꾸지 않는다")
	void refundUpdatedPendingKeepsProcessing() {
		when(verificationPort.verify("payload", "sig")).thenReturn(refundEvent("pending"));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "refund.updated"))
				.thenReturn(ClaimResult.CLAIMED);
		when(paymentRefundRepositoryPort.findByProviderRefundId(PROVIDER_REFUND_ID))
				.thenReturn(Optional.of(processingRefund()));
		when(webhookRepositoryPort.findByProviderEventIdForUpdate(EVENT_ID))
				.thenReturn(Optional.of(receivedWebhook()));
		when(paymentRefundRepositoryPort.findByRefundUuidForUpdate(REFUND))
				.thenReturn(Optional.of(processingRefund()));
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT))
				.thenReturn(Optional.of(approvedPayment()));

		service.handleWebhook("payload", "sig");

		verify(paymentRefundRepositoryPort, never()).update(any(), any());
		verify(paymentRepositoryPort, never()).update(any(), any());
		verify(paymentEventOutboxRecorder, never()).recordPaymentRefunded(any(), any());
		verify(webhookRepositoryPort).markProcessed(eq(EVENT_ID), eq(PAYMENT), any());
	}

	@Test
	@DisplayName("SUCCEEDED 환불에 Stripe가 여전히 succeeded면 오래된 실패 이벤트를 무시한다")
	void staleFailureEventIgnoredWhenStripeStillSucceeded() {
		when(verificationPort.verify("payload", "sig")).thenReturn(refundEvent("failed"));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "refund.updated"))
				.thenReturn(ClaimResult.CLAIMED);
		when(paymentRefundRepositoryPort.findByProviderRefundId(PROVIDER_REFUND_ID))
				.thenReturn(Optional.of(succeededRefund()));
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT))
				.thenReturn(Optional.of(approvedPayment()));
		when(stripeRefundPort.retrieveRefund(PROVIDER_REFUND_ID))
				.thenReturn(Optional.of(stripeRefundResult("succeeded", null)));
		when(webhookRepositoryPort.findByProviderEventIdForUpdate(EVENT_ID))
				.thenReturn(Optional.of(receivedWebhook()));

		service.handleWebhook("payload", "sig");

		verify(paymentRefundRepositoryPort, never()).update(any(), any());
		verify(paymentRepositoryPort, never()).update(any(), any());
		verify(webhookRepositoryPort).markProcessed(eq(EVENT_ID), eq(PAYMENT), any());
	}

	@Test
	@DisplayName("SUCCEEDED 이후 Stripe 실제 실패면 환불 FAILED와 결제 SUCCEEDED로 복구한다")
	void restoresPaymentWhenStripeConfirmsPostSuccessFailure() {
		PaymentRefund succeeded = succeededRefund();
		Payment refunded = copyRefunded(approvedPayment());
		when(verificationPort.verify("payload", "sig")).thenReturn(refundEvent("failed"));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "refund.updated"))
				.thenReturn(ClaimResult.CLAIMED);
		when(paymentRefundRepositoryPort.findByProviderRefundId(PROVIDER_REFUND_ID))
				.thenReturn(Optional.of(succeeded));
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT)).thenReturn(Optional.of(refunded));
		when(stripeRefundPort.retrieveRefund(PROVIDER_REFUND_ID))
				.thenReturn(Optional.of(stripeRefundResult("failed", "declined")));
		when(webhookRepositoryPort.findByProviderEventIdForUpdate(EVENT_ID))
				.thenReturn(Optional.of(receivedWebhook()));
		when(paymentRefundRepositoryPort.findByRefundUuidForUpdate(REFUND))
				.thenReturn(Optional.of(succeededRefund()));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(PAYMENT))
				.thenReturn(Optional.of(copyRefunded(approvedPayment())));

		service.handleWebhook("payload", "sig");

		ArgumentCaptor<PaymentRefund> refundCaptor = ArgumentCaptor.forClass(PaymentRefund.class);
		verify(paymentRefundRepositoryPort).update(refundCaptor.capture(), eq(RefundStatus.SUCCEEDED));
		assertThat(refundCaptor.getValue().getStatus()).isEqualTo(RefundStatus.FAILED);
		assertThat(refundCaptor.getValue().getCompletedAt()).isNull();
		ArgumentCaptor<Payment> paymentCaptor = ArgumentCaptor.forClass(Payment.class);
		verify(paymentRepositoryPort).update(paymentCaptor.capture(), any());
		assertThat(paymentCaptor.getValue().getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
		assertThat(paymentCaptor.getValue().getApprovedAt()).isNotNull();
		verify(webhookRepositoryPort).markProcessed(eq(EVENT_ID), eq(PAYMENT), any());
	}

	@Test
	@DisplayName("Stripe 재조회 실패 시 DB를 유지하고 웹훅을 재처리 가능하게 둔다")
	void retrieveFailureKeepsDbAndMarksWebhookFailed() {
		when(verificationPort.verify("payload", "sig")).thenReturn(refundEvent("failed"));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "refund.updated"))
				.thenReturn(ClaimResult.CLAIMED);
		when(paymentRefundRepositoryPort.findByProviderRefundId(PROVIDER_REFUND_ID))
				.thenReturn(Optional.of(succeededRefund()));
		when(stripeRefundPort.retrieveRefund(PROVIDER_REFUND_ID))
				.thenThrow(new BusinessException(ErrorCode.BAD_GATEWAY));

		assertThatThrownBy(() -> service.handleWebhook("payload", "sig"))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.BAD_GATEWAY);
		verify(paymentRefundRepositoryPort, never()).update(any(), any());
		verify(paymentRepositoryPort, never()).update(any(), any());
		verify(webhookRepositoryPort).markFailed(eq(EVENT_ID), eq(PAYMENT), any(), any());
		verify(webhookRepositoryPort, never()).markProcessed(any(), any(), any());
	}

	@Test
	@DisplayName("이미 FAILED로 복구된 환불의 중복 실패 이벤트는 이력을 반복하지 않는다")
	void duplicatePostSuccessFailureIsIdempotent() {
		PaymentRefund alreadyFailed = PaymentRefund.restore(
				REFUND,
				PAYMENT,
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				"단순 변심",
				"refund-idem-1",
				RefundStatus.FAILED,
				PROVIDER_REFUND_ID,
				"declined",
				null,
				Instant.parse("2026-01-01T00:00:00Z"));
		when(verificationPort.verify("payload", "sig")).thenReturn(refundEvent("failed"));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "refund.updated"))
				.thenReturn(ClaimResult.CLAIMED);
		when(paymentRefundRepositoryPort.findByProviderRefundId(PROVIDER_REFUND_ID))
				.thenReturn(Optional.of(succeededRefund()));
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT))
				.thenReturn(Optional.of(approvedPayment()));
		when(stripeRefundPort.retrieveRefund(PROVIDER_REFUND_ID))
				.thenReturn(Optional.of(stripeRefundResult("failed", "declined")));
		when(webhookRepositoryPort.findByProviderEventIdForUpdate(EVENT_ID))
				.thenReturn(Optional.of(receivedWebhook()));
		when(paymentRefundRepositoryPort.findByRefundUuidForUpdate(REFUND))
				.thenReturn(Optional.of(alreadyFailed));

		service.handleWebhook("payload", "sig");

		verify(paymentRefundRepositoryPort, never()).update(any(), any());
		verify(paymentRepositoryPort, never()).update(any(), any());
		verify(webhookRepositoryPort).markProcessed(eq(EVENT_ID), eq(PAYMENT), any());
	}

	@Test
	@DisplayName("provider_refund_id 없으면 metadata refundUuid 로 매핑한다")
	void resolvesRefundByMetadataWhenProviderIdMissing() {
		when(verificationPort.verify("payload", "sig"))
				.thenReturn(refundEventWithoutProviderLookup("succeeded"));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "refund.updated"))
				.thenReturn(ClaimResult.CLAIMED);
		when(paymentRefundRepositoryPort.findByProviderRefundId(PROVIDER_REFUND_ID))
				.thenReturn(Optional.empty());
		when(paymentRefundRepositoryPort.findByRefundUuid(REFUND))
				.thenReturn(Optional.of(processingRefund()));
		when(webhookRepositoryPort.findByProviderEventIdForUpdate(EVENT_ID))
				.thenReturn(Optional.of(receivedWebhook()));
		when(paymentRefundRepositoryPort.findByRefundUuidForUpdate(REFUND))
				.thenReturn(Optional.of(processingRefund()));
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT))
				.thenReturn(Optional.of(approvedPayment()));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(PAYMENT))
				.thenReturn(Optional.of(copySucceeded(approvedPayment())));

		service.handleWebhook("payload", "sig");

		verify(paymentRefundRepositoryPort).findByRefundUuid(REFUND);
		verify(webhookRepositoryPort).markProcessed(eq(EVENT_ID), eq(PAYMENT), any());
	}

	@Test
	@DisplayName("FAILED 웹훅 재수신은 다시 처리할 수 있다")
	void reprocessesFailedWebhook() {
		when(verificationPort.verify("payload", "sig"))
				.thenReturn(completedEvent("local", "paid"));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "checkout.session.completed"))
				.thenReturn(ClaimResult.EXISTS_FAILED);
		when(paymentRepositoryPort.findByProviderSessionId(SESSION_ID))
				.thenReturn(Optional.of(processingPayment()));
		when(stripeCheckoutPort.retrievePaymentIntent(INTENT_ID))
				.thenReturn(Optional.of(succeededIntent("local")));
		when(webhookRepositoryPort.findByProviderEventIdForUpdate(EVENT_ID))
				.thenReturn(Optional.of(new WebhookRecord(
						EVENT_ID,
						PAYMENT,
						"checkout.session.completed",
						PaymentWebhookStatus.FAILED,
						"이전 실패",
						Instant.parse("2026-01-01T00:00:00Z"),
						Instant.parse("2026-01-01T00:01:00Z"))));
		when(paymentRepositoryPort.findByProviderSessionIdForUpdate(SESSION_ID))
				.thenReturn(Optional.of(processingPayment()));

		service.handleWebhook("payload", "sig");

		verify(paymentRepositoryPort).update(any(), any());
		verify(webhookRepositoryPort).markProcessed(eq(EVENT_ID), eq(PAYMENT), any());
	}

	@Test
	@DisplayName("Charge ID 조회 실패 시 PROCESSED 하지 않는다")
	void chargeLookupFailureKeepsUnprocessed() {
		when(verificationPort.verify("payload", "sig"))
				.thenReturn(completedEvent("local", "paid"));
		when(webhookRepositoryPort.tryInsertReceived(EVENT_ID, null, "checkout.session.completed"))
				.thenReturn(ClaimResult.CLAIMED);
		when(paymentRepositoryPort.findByProviderSessionId(SESSION_ID))
				.thenReturn(Optional.of(processingPayment()));
		when(stripeCheckoutPort.retrievePaymentIntent(INTENT_ID))
				.thenReturn(Optional.of(new PaymentIntentSnapshot(
						INTENT_ID,
						"succeeded",
						null,
						new BigDecimal("25.00"),
						"usd",
						PAYMENT.toString(),
						TRADE.toString(),
						"local")));

		assertThatThrownBy(() -> service.handleWebhook("payload", "sig"))
				.isInstanceOf(BusinessException.class);
		verify(webhookRepositoryPort, never()).markProcessed(any(), any(), any());
	}

	private static VerifiedStripeWebhookEvent completedEvent(String environment, String paymentStatus) {
		return completedEvent(environment, paymentStatus, 2500L);
	}

	private static VerifiedStripeWebhookEvent completedEvent(
			String environment, String paymentStatus, long amountMinor) {
		return new VerifiedStripeWebhookEvent(
				EVENT_ID,
				"checkout.session.completed",
				Optional.of(new CheckoutSessionEvent(
						SESSION_ID,
						paymentStatus,
						INTENT_ID,
						amountMinor,
						"usd",
						PAYMENT.toString(),
						PAYMENT.toString(),
						TRADE.toString(),
						environment)),
				Optional.empty());
	}

	private static VerifiedStripeWebhookEvent expiredEvent(String environment) {
		return new VerifiedStripeWebhookEvent(
				EVENT_ID,
				"checkout.session.expired",
				Optional.of(new CheckoutSessionEvent(
						SESSION_ID,
						"unpaid",
						null,
						2500L,
						"usd",
						PAYMENT.toString(),
						PAYMENT.toString(),
						TRADE.toString(),
						environment)),
				Optional.empty());
	}

	private static VerifiedStripeWebhookEvent refundEvent(String status) {
		return new VerifiedStripeWebhookEvent(
				EVENT_ID,
				"refund.updated",
				Optional.empty(),
				Optional.of(new RefundEvent(
						PROVIDER_REFUND_ID,
						status,
						2500L,
						"usd",
						null,
						INTENT_ID,
						CHARGE_ID,
						PAYMENT.toString(),
						REFUND.toString(),
						"local")));
	}

	private static VerifiedStripeWebhookEvent refundEventWithoutProviderLookup(String status) {
		return refundEvent(status);
	}

	private static PaymentRefund processingRefund() {
		PaymentRefund refund = PaymentRefund.restore(
				REFUND,
				PAYMENT,
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				"단순 변심",
				"refund-idem-1",
				RefundStatus.PROCESSING,
				PROVIDER_REFUND_ID,
				null,
				null,
				Instant.parse("2026-01-01T00:00:00Z"));
		return refund;
	}

	private static PaymentRefund succeededRefund() {
		return PaymentRefund.restore(
				REFUND,
				PAYMENT,
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				"단순 변심",
				"refund-idem-1",
				RefundStatus.SUCCEEDED,
				PROVIDER_REFUND_ID,
				null,
				Instant.parse("2026-01-01T03:00:00Z"),
				Instant.parse("2026-01-01T00:00:00Z"));
	}

	private static RefundResult stripeRefundResult(String status, String failureReason) {
		return new RefundResult(
				PROVIDER_REFUND_ID,
				status,
				new BigDecimal("25.00"),
				"usd",
				failureReason,
				INTENT_ID,
				CHARGE_ID,
				PAYMENT.toString(),
				REFUND.toString(),
				"local");
	}

	private static PaymentIntentSnapshot succeededIntent(String environment) {
		return new PaymentIntentSnapshot(
				INTENT_ID,
				"succeeded",
				CHARGE_ID,
				new BigDecimal("25.00"),
				"usd",
				PAYMENT.toString(),
				TRADE.toString(),
				environment);
	}

	private static WebhookRecord receivedWebhook() {
		return new WebhookRecord(
				EVENT_ID,
				null,
				"checkout.session.completed",
				PaymentWebhookStatus.RECEIVED,
				null,
				Instant.parse("2026-01-01T00:00:00Z"),
				null);
	}

	private static Payment processingPayment() {
		Payment payment = Payment.create(
						PAYMENT,
						TRADE,
						BUYER,
						PRODUCT,
						Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
						PaymentMethod.CARD,
						PaymentProvider.STRIPE,
						"상품",
						"PAYMENT",
						"2026-01",
						Instant.parse("2026-01-01T00:00:00Z"),
						"idem-1",
						PaymentChangeSource.USER)
				.payment();
		payment.attachCheckoutSession(SESSION_ID, PaymentChangeSource.SYSTEM);
		return payment;
	}

	private static Payment approvedPayment() {
		Payment payment = processingPayment();
		payment.attachProviderIntentId(INTENT_ID);
		payment.succeed(
				CHARGE_ID,
				new BigDecimal("25.00"),
				"USD",
				PaymentChangeSource.WEBHOOK,
				Instant.parse("2026-01-01T02:00:00Z"));
		return payment;
	}

	private static Payment copyCanceled(Payment source) {
		return Payment.restore(
				source.getPaymentUuid(),
				source.getTradeUuid(),
				source.getBuyerUuid(),
				source.getProductUuid(),
				source.getAmount(),
				source.getMethod(),
				source.getProvider(),
				source.getProductNameSnapshot(),
				source.getTermsCode(),
				source.getTermsVersion(),
				source.getTermsAgreedAt(),
				source.getIdempotencyKey(),
				PaymentStatus.CANCELED,
				source.getProviderSessionId(),
				source.getProviderIntentId(),
				source.getProviderChargeId(),
				source.getApprovedAt(),
				source.getFailedAt(),
				source.getCanceledAt(),
				source.getFailureCode(),
				source.getFailureReason());
	}

	private static Payment copySucceeded(Payment source) {
		return Payment.restore(
				source.getPaymentUuid(),
				source.getTradeUuid(),
				source.getBuyerUuid(),
				source.getProductUuid(),
				source.getAmount(),
				source.getMethod(),
				source.getProvider(),
				source.getProductNameSnapshot(),
				source.getTermsCode(),
				source.getTermsVersion(),
				source.getTermsAgreedAt(),
				source.getIdempotencyKey(),
				PaymentStatus.SUCCEEDED,
				source.getProviderSessionId(),
				source.getProviderIntentId(),
				source.getProviderChargeId(),
				source.getApprovedAt(),
				source.getFailedAt(),
				source.getCanceledAt(),
				source.getFailureCode(),
				source.getFailureReason());
	}

	private static Payment copyRefunded(Payment source) {
		return Payment.restore(
				source.getPaymentUuid(),
				source.getTradeUuid(),
				source.getBuyerUuid(),
				source.getProductUuid(),
				source.getAmount(),
				source.getMethod(),
				source.getProvider(),
				source.getProductNameSnapshot(),
				source.getTermsCode(),
				source.getTermsVersion(),
				source.getTermsAgreedAt(),
				source.getIdempotencyKey(),
				PaymentStatus.REFUNDED,
				source.getProviderSessionId(),
				source.getProviderIntentId(),
				source.getProviderChargeId(),
				source.getApprovedAt(),
				source.getFailedAt(),
				source.getCanceledAt(),
				source.getFailureCode(),
				source.getFailureReason());
	}
}
