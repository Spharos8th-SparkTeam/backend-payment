package com.spark.backend_payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.spark.backend_payment.application.StripeCheckoutIdempotencyKeys;
import com.spark.backend_payment.application.port.in.CreatePaymentResult;
import com.spark.backend_payment.application.port.in.CreatePaymentUseCase.CreatePaymentCommand;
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
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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
class CreatePaymentServiceTest {

	private static final UUID BUYER = UUID.fromString("11111111-1111-1111-1111-111111111111");
	private static final UUID TRADE = UUID.fromString("22222222-2222-2222-2222-222222222222");
	private static final UUID PRODUCT = UUID.fromString("33333333-3333-3333-3333-333333333333");
	private static final String IDEMPOTENCY = "idem-create-1";
	private static final String INTERNAL_TOKEN = "internal-token";
	private static final long TEST_WAIT_TIMEOUT_SECONDS = 5L;

	@Mock
	private PaymentRepositoryPort paymentRepositoryPort;

	@Mock
	private TradeQueryPort tradeQueryPort;

	@Mock
	private TradePaymentBoundPort tradePaymentBoundPort;

	@Mock
	private StripeCheckoutPort stripeCheckoutPort;

	@Mock
	private TransactionTemplate transactionTemplate;

	private CreatePaymentService service;

	@BeforeEach
	void setUp() {
		service = new CreatePaymentService(
				paymentRepositoryPort,
				tradeQueryPort,
				tradePaymentBoundPort,
				stripeCheckoutPort,
				testStripeProperties(),
				transactionTemplate,
				millis -> {
					/* 단위 테스트에서 실제 대기를 생략한다 */
				});
		lenient()
				.doAnswer(invocation -> {
					Consumer<TransactionStatus> callback = invocation.getArgument(0);
					callback.accept(null);
					return null;
				})
				.when(transactionTemplate)
				.executeWithoutResult(any());
	}

	private static StripeProperties testStripeProperties() {
		StripeProperties stripeProperties = new StripeProperties();
		stripeProperties.setEnvironment("local");
		return stripeProperties;
	}

	@Test
	@DisplayName("정상 결제 요청은 Checkout Session을 만들고 checkoutUrl을 반환한다")
	void createsCheckoutSession() {
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of());
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenReturn(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "open", null));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(any()))
				.thenAnswer(invocation -> {
					UUID paymentUuid = invocation.getArgument(0);
					return Optional.of(readyPayment(paymentUuid));
				});
		when(paymentRepositoryPort.findByPaymentUuid(any()))
				.thenAnswer(invocation -> {
					UUID paymentUuid = invocation.getArgument(0);
					Payment payment = readyPayment(paymentUuid);
					payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
					return Optional.of(payment);
				});

		CreatePaymentResult result = service.createPayment(command());

		assertThat(result.reused()).isFalse();
		assertThat(result.checkoutUrl()).isEqualTo("https://checkout.stripe.com/c/pay/cs_test_1");
		assertThat(result.amount()).isEqualByComparingTo("125.00");
		assertThat(result.currencyCode()).isEqualTo("USD");
		assertThat(result.status()).isEqualTo("PROCESSING");

		ArgumentCaptor<CreateCheckoutSessionCommand> captor =
				ArgumentCaptor.forClass(CreateCheckoutSessionCommand.class);
		verify(stripeCheckoutPort).createCheckoutSession(captor.capture());
		assertThat(captor.getValue().amount().toMinorUnits()).isEqualTo(12500L);
		assertThat(captor.getValue().stripeIdempotencyKey())
				.isEqualTo(StripeCheckoutIdempotencyKeys.forCheckoutSession(captor.getValue().paymentUuid()));
		assertThat(captor.getValue().environment()).isEqualTo("local");
	}

	@Test
	@DisplayName("동일 멱등키 재요청은 거래 재검증 후 기존 open Session의 checkoutUrl을 재사용한다")
	void reusesOpenSessionForSameIdempotencyKey() {
		Payment existing = processingPaymentWithSession();
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(existing));
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(stripeCheckoutPort.retrieveCheckoutSession("cs_test_1"))
				.thenReturn(Optional.of(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "open", null)));
		when(paymentRepositoryPort.findByPaymentUuid(existing.getPaymentUuid()))
				.thenReturn(Optional.of(existing));

		CreatePaymentResult result = service.createPayment(command());

		assertThat(result.reused()).isTrue();
		assertThat(result.checkoutUrl()).contains("cs_test_1");
		assertThat(result.amount()).isEqualByComparingTo("125.00");
		verify(tradeQueryPort, times(2)).findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN);
		verify(stripeCheckoutPort, never()).createCheckoutSession(any());
	}

	@Test
	@DisplayName("거래 취소 후 동일 멱등 키 재요청은 TRADE_NOT_PAYABLE이다")
	void rejectsReuseWhenTradeNoLongerPayable() {
		Payment existing = processingPaymentWithSession();
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(existing));
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(canceledTrade()));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.TRADE_NOT_PAYABLE);

		verify(stripeCheckoutPort, never()).retrieveCheckoutSession(any());
		verify(stripeCheckoutPort, never()).createCheckoutSession(any());
	}

	@Test
	@DisplayName("동일 멱등키에 다른 요청이면 충돌한다")
	void rejectsConflictingIdempotencyPayload() {
		Payment existing = processingPaymentWithSession();
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(existing));

		CreatePaymentCommand otherTrade = new CreatePaymentCommand(
				BUYER,
				INTERNAL_TOKEN,
				IDEMPOTENCY,
				UUID.randomUUID(),
				PaymentMethod.CARD,
				"PAYMENT",
				"2026-01",
				true);

		assertThatThrownBy(() -> service.createPayment(otherTrade))
				.isInstanceOf(IdempotencyKeyConflictException.class);
	}

	@Test
	@DisplayName("존재하지 않는 거래는 TRADE_NOT_FOUND다")
	void missingTrade() {
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN)).thenReturn(Optional.empty());

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.TRADE_NOT_FOUND);
	}

	@Test
	@DisplayName("결제 불가능한 거래 상태는 TRADE_NOT_PAYABLE이다")
	void notPayableTrade() {
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(new TradeSnapshot(
						TRADE,
						BUYER,
						PRODUCT,
						"상품",
						new BigDecimal("120.00"),
						new BigDecimal("5.00"),
						"PAID",
						"PAID",
						null,
						null)));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.TRADE_NOT_PAYABLE);
	}

	@Test
	@DisplayName("구매자 불일치는 FORBIDDEN이다")
	void buyerMismatch() {
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(new TradeSnapshot(
						TRADE,
						UUID.randomUUID(),
						PRODUCT,
						"상품",
						new BigDecimal("120.00"),
						new BigDecimal("5.00"),
						"AWAITING_PAYMENT",
						"PENDING",
						null,
						null)));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.FORBIDDEN);
	}

	@Test
	@DisplayName("다른 멱등 키의 활성 결제가 있으면 신규 생성을 거절한다")
	void blocksActivePayment() {
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE))
				.thenReturn(List.of(processingPaymentWithSession("other-idem-key")));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(ActivePaymentExistsException.class);
		verify(stripeCheckoutPort, never()).createCheckoutSession(any());
	}

	@Test
	@DisplayName("Stripe 불확실 실패는 READY를 유지하고 BAD_GATEWAY로 전파한다")
	void stripeUncertainFailureKeepsReady() {
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of());
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenThrow(new BusinessException(ErrorCode.BAD_GATEWAY));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.BAD_GATEWAY);

		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("Stripe Session 생성 확정 거절 시 READY를 FAILED로 전환한다")
	void marksFailedWhenStripeRejectsSessionCreation() {
		AtomicReference<PaymentStatusChange> savedChange = new AtomicReference<>();
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of());
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenThrow(new CheckoutSessionCreationRejectedException(
						"parameter_invalid", "Invalid success_url"));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(any()))
				.thenAnswer(invocation -> Optional.of(readyPayment(invocation.getArgument(0))));
		org.mockito.Mockito.doAnswer(invocation -> {
					savedChange.set(invocation.getArgument(1));
					return null;
				})
				.when(paymentRepositoryPort)
				.update(any(), any());

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.BAD_GATEWAY);

		assertThat(savedChange.get()).isNotNull();
		assertThat(savedChange.get().previousStatus()).isEqualTo(PaymentStatus.READY);
		assertThat(savedChange.get().currentStatus()).isEqualTo(PaymentStatus.FAILED);
		verify(paymentRepositoryPort).update(any(), any());
		verify(paymentRepositoryPort).insert(any(), any());
	}

	@Test
	@DisplayName("확정 실패 후 동일 멱등 키 재요청은 PAYMENT_RETRY_WITH_NEW_KEY다")
	void rejectsSameIdempotencyKeyAfterCreateRejected() {
		Payment failed = failedPayment(
				UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"), IDEMPOTENCY);
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(failed));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.PAYMENT_RETRY_WITH_NEW_KEY);

		verify(stripeCheckoutPort, never()).createCheckoutSession(any());
		verify(paymentRepositoryPort, never()).insert(any(), any());
		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("FAILED 활성 슬롯 해제 후 신규 멱등 키로 재결제가 가능하다")
	void allowsNewIdempotencyKeyAfterFailedPayment() {
		Payment failed = failedPayment(
				UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"), "old-failed-idem");
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of(failed));
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenReturn(new CheckoutSessionResult(
						"cs_after_fail", "https://checkout.stripe.com/c/pay/cs_after_fail", "open", null));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(any()))
				.thenAnswer(invocation -> Optional.of(readyPayment(invocation.getArgument(0))));
		when(paymentRepositoryPort.findByPaymentUuid(any())).thenAnswer(invocation -> {
			Payment payment = readyPayment(invocation.getArgument(0));
			payment.attachCheckoutSession("cs_after_fail", PaymentChangeSource.SYSTEM);
			return Optional.of(payment);
		});

		CreatePaymentResult result = service.createPayment(command());

		assertThat(result.reused()).isFalse();
		assertThat(result.checkoutUrl()).contains("cs_after_fail");
		verify(paymentRepositoryPort).insert(any(), any());
	}

	@Test
	@DisplayName("동시 요청으로 Session이 이미 연결되면 확정 실패여도 FAILED로 덮지 않는다")
	void doesNotMarkFailedWhenSessionAlreadyAttached() {
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of());
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenThrow(new CheckoutSessionCreationRejectedException(
						"parameter_invalid", "Invalid success_url"));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(any())).thenAnswer(invocation -> {
			Payment attached = readyPayment(invocation.getArgument(0));
			attached.attachCheckoutSession("cs_peer", PaymentChangeSource.SYSTEM);
			return Optional.of(attached);
		});

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.BAD_GATEWAY);

		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("만료된 Session 재요청은 CANCELED 저장 후 CHECKOUT_SESSION_UNAVAILABLE이다")
	void expiredSessionCancelsPaymentThenRejects() {
		Payment existing = processingPaymentWithSession();
		AtomicInteger updateCount = new AtomicInteger();
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(existing));
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(stripeCheckoutPort.retrieveCheckoutSession("cs_test_1"))
				.thenReturn(Optional.of(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "expired", null)));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(existing.getPaymentUuid()))
				.thenReturn(Optional.of(processingPaymentWithSession()));
		org.mockito.Mockito.doAnswer(invocation -> {
					updateCount.incrementAndGet();
					return null;
				})
				.when(paymentRepositoryPort)
				.update(any(), any());

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.CHECKOUT_SESSION_UNAVAILABLE);

		assertThat(updateCount.get()).isEqualTo(1);
		verify(paymentRepositoryPort).update(any(), any());
	}

	@Test
	@DisplayName("termsAgreed=false 는 거절한다")
	void rejectsTermsNotAgreed() {
		CreatePaymentCommand denied = new CreatePaymentCommand(
				BUYER,
				INTERNAL_TOKEN,
				IDEMPOTENCY,
				TRADE,
				PaymentMethod.CARD,
				"PAYMENT",
				"2026-01",
				false);

		assertThatThrownBy(() -> service.createPayment(denied))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.INVALID_INPUT_VALUE);
		verify(paymentRepositoryPort, never()).findByIdempotencyKey(any());
	}

	@Test
	@DisplayName("CARD 이외 결제 수단은 원장·Stripe 호출 없이 INVALID_PAYMENT_REQUEST다")
	void rejectsUnsupportedPaymentMethod() {
		CreatePaymentCommand paypal = new CreatePaymentCommand(
				BUYER,
				INTERNAL_TOKEN,
				IDEMPOTENCY,
				TRADE,
				PaymentMethod.PAYPAL,
				"PAYMENT",
				"2026-01",
				true);

		assertThatThrownBy(() -> service.createPayment(paypal))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.INVALID_PAYMENT_REQUEST);

		verify(paymentRepositoryPort, never()).findByIdempotencyKey(any());
		verify(paymentRepositoryPort, never()).insert(any(), any());
		verify(stripeCheckoutPort, never()).createCheckoutSession(any());
		verify(tradeQueryPort, never()).findPayableTrade(any(), any(), any());
	}

	@Test
	@DisplayName("PROCESSING + Intent만 있는 결제는 신규 Checkout Session을 만들지 않는다")
	void rejectsCheckoutSessionWhenProcessingWithIntentOnly() {
		Payment existing = processingPaymentWithIntentOnly();
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(existing));
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.INVALID_PAYMENT_STATE);

		verify(tradeQueryPort).findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN);
		verify(stripeCheckoutPort, never()).createCheckoutSession(any());
		verify(stripeCheckoutPort, never()).retrieveCheckoutSession(any());
	}

	@Test
	@DisplayName("멱등 INSERT 충돌 후 동일 키 결제를 재사용한다")
	void reclaimsAfterIdempotencyInsertConflict() {
		Payment existing = readyPayment(UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"));
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY))
				.thenReturn(Optional.empty())
				.thenReturn(Optional.of(existing));
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of());
		org.mockito.Mockito.doThrow(new IdempotencyKeyConflictException("duplicate key"))
				.when(paymentRepositoryPort)
				.insert(any(), any());
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenReturn(new CheckoutSessionResult(
						"cs_test_reclaim", "https://checkout.stripe.com/c/pay/cs_test_reclaim", "open", null));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(existing.getPaymentUuid()))
				.thenReturn(Optional.of(existing));
		when(paymentRepositoryPort.findByPaymentUuid(existing.getPaymentUuid()))
				.thenAnswer(invocation -> {
					Payment payment = readyPayment(existing.getPaymentUuid());
					payment.attachCheckoutSession("cs_test_reclaim", PaymentChangeSource.SYSTEM);
					return Optional.of(payment);
				});

		CreatePaymentResult result = service.createPayment(command());

		assertThat(result.reused()).isTrue();
		assertThat(result.paymentUuid()).isEqualTo(existing.getPaymentUuid());
		assertThat(result.checkoutUrl()).contains("cs_test_reclaim");
		verify(stripeCheckoutPort).createCheckoutSession(any());
		verify(tradeQueryPort, times(3)).findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN);
	}

	@Test
	@DisplayName("활성 결제 검사에서 동일 멱등 키를 발견하면 재사용한다")
	void reusesWhenActivePaymentHasSameIdempotencyKey() {
		Payment existing = readyPayment(UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc"));
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of(existing));
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenReturn(new CheckoutSessionResult(
						"cs_test_active", "https://checkout.stripe.com/c/pay/cs_test_active", "open", null));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(existing.getPaymentUuid()))
				.thenReturn(Optional.of(existing));
		when(paymentRepositoryPort.findByPaymentUuid(existing.getPaymentUuid()))
				.thenAnswer(invocation -> {
					Payment payment = readyPayment(existing.getPaymentUuid());
					payment.attachCheckoutSession("cs_test_active", PaymentChangeSource.SYSTEM);
					return Optional.of(payment);
				});

		CreatePaymentResult result = service.createPayment(command());

		assertThat(result.reused()).isTrue();
		assertThat(result.paymentUuid()).isEqualTo(existing.getPaymentUuid());
		verify(paymentRepositoryPort, never()).insert(any(), any());
		verify(tradeQueryPort, times(3)).findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN);
	}

	@Test
	@DisplayName("Stripe Session 조회 장애 시 상태를 유지하고 신규 Session을 만들지 않는다")
	void doesNotCreateSessionWhenRetrieveFails() {
		Payment existing = processingPaymentWithSession();
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(existing));
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(stripeCheckoutPort.retrieveCheckoutSession("cs_test_1"))
				.thenThrow(new BusinessException(ErrorCode.BAD_GATEWAY));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.BAD_GATEWAY);

		verify(stripeCheckoutPort, never()).createCheckoutSession(any());
		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("Session complete 상태면 신규 결제를 막고 원장을 취소하지 않는다")
	void blocksNewPaymentWhenExistingSessionComplete() {
		Payment existing = processingPaymentWithSession("other-idem");
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of(existing));
		when(stripeCheckoutPort.retrieveCheckoutSession("cs_test_1"))
				.thenReturn(Optional.of(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "complete", null)));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(ActivePaymentExistsException.class);

		verify(paymentRepositoryPort, never()).update(any(), any());
		verify(paymentRepositoryPort, never()).insert(any(), any());
	}

	@Test
	@DisplayName("신규 멱등 키는 만료된 활성 결제를 해제한 뒤 재결제한다")
	void createsNewPaymentAfterReleasingExpiredActivePayment() {
		Payment expiredActive = processingPaymentWithSession("old-idem");
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of(expiredActive));
		when(stripeCheckoutPort.retrieveCheckoutSession("cs_test_1"))
				.thenReturn(Optional.of(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "expired", null)));
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenReturn(new CheckoutSessionResult(
						"cs_new", "https://checkout.stripe.com/c/pay/cs_new", "open", null));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(any())).thenAnswer(invocation -> {
			UUID uuid = invocation.getArgument(0);
			if (uuid.equals(expiredActive.getPaymentUuid())) {
				return Optional.of(processingPaymentWithSession("old-idem"));
			}
			return Optional.of(readyPayment(uuid));
		});
		when(paymentRepositoryPort.findByPaymentUuid(any())).thenAnswer(invocation -> {
			UUID uuid = invocation.getArgument(0);
			if (uuid.equals(expiredActive.getPaymentUuid())) {
				return Optional.of(canceledPayment(uuid, "old-idem", "cs_test_1"));
			}
			Payment payment = readyPayment(uuid);
			payment.attachCheckoutSession("cs_new", PaymentChangeSource.SYSTEM);
			return Optional.of(payment);
		});

		CreatePaymentResult result = service.createPayment(command());

		assertThat(result.reused()).isFalse();
		assertThat(result.checkoutUrl()).contains("cs_new");

		ArgumentCaptor<PaymentStatusChange> changeCaptor =
				ArgumentCaptor.forClass(PaymentStatusChange.class);
		verify(paymentRepositoryPort, times(2)).update(any(), changeCaptor.capture());
		assertThat(changeCaptor.getAllValues().get(0).currentStatus()).isEqualTo(PaymentStatus.CANCELED);
		assertThat(changeCaptor.getAllValues().get(0).previousStatus()).isEqualTo(PaymentStatus.PROCESSING);
		assertThat(changeCaptor.getAllValues().get(1).currentStatus()).isEqualTo(PaymentStatus.PROCESSING);
		assertThat(changeCaptor.getAllValues().get(1).previousStatus()).isEqualTo(PaymentStatus.READY);
		verify(paymentRepositoryPort).insert(any(), any());
		verify(stripeCheckoutPort).createCheckoutSession(any());
	}

	@Test
	@DisplayName("CANCELED 상태의 동일 멱등 키 재요청은 PAYMENT_RETRY_WITH_NEW_KEY다")
	void rejectsSameIdempotencyKeyAfterExpiredCancel() {
		Payment canceled = canceledPayment(
				UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"), IDEMPOTENCY, "cs_test_1");
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(canceled));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.PAYMENT_RETRY_WITH_NEW_KEY);

		verify(tradeQueryPort, never()).findPayableTrade(any(), any(), any());
		verify(stripeCheckoutPort, never()).createCheckoutSession(any());
		verify(paymentRepositoryPort, never()).insert(any(), any());
		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("productPriceAmount 가 null 이면 INVALID_PAYMENT_REQUEST다")
	void rejectsNullProductPriceAmount() {
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(new TradeSnapshot(
						TRADE,
						BUYER,
						PRODUCT,
						"상품",
						null,
						new BigDecimal("5.00"),
						"AWAITING_PAYMENT",
						"PENDING",
						null,
						null)));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.INVALID_PAYMENT_REQUEST);
	}

	@Test
	@DisplayName("합산 금액 0.49 USD 는 Stripe 최소 금액 미만으로 거절한다")
	void rejectsAmountBelowStripeMinimum() {
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(new TradeSnapshot(
						TRADE,
						BUYER,
						PRODUCT,
						"상품",
						new BigDecimal("0.40"),
						new BigDecimal("0.09"),
						"AWAITING_PAYMENT",
						"PENDING",
						null,
						null)));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.INVALID_PAYMENT_REQUEST);
	}

	@Test
	@DisplayName("합산 금액 0.50 USD 는 결제 요청을 허용한다")
	void acceptsStripeMinimumAmount() {
		Money minimumAmount = Money.of(new BigDecimal("0.50"), CurrencyCode.USD);
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(new TradeSnapshot(
						TRADE,
						BUYER,
						PRODUCT,
						"상품",
						new BigDecimal("0.40"),
						new BigDecimal("0.10"),
						"AWAITING_PAYMENT",
						"PENDING",
						null,
						null)));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of());
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenReturn(new CheckoutSessionResult(
						"cs_min", "https://checkout.stripe.com/c/pay/cs_min", "open", null));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(any()))
				.thenAnswer(invocation ->
						Optional.of(readyPayment(invocation.getArgument(0), minimumAmount)));
		when(paymentRepositoryPort.findByPaymentUuid(any())).thenAnswer(invocation -> {
			Payment payment = readyPayment(invocation.getArgument(0), minimumAmount);
			payment.attachCheckoutSession("cs_min", PaymentChangeSource.SYSTEM);
			return Optional.of(payment);
		});

		CreatePaymentResult result = service.createPayment(command());

		assertThat(result.amount()).isEqualByComparingTo("0.50");
		assertThat(result.reused()).isFalse();
		ArgumentCaptor<CreateCheckoutSessionCommand> captor =
				ArgumentCaptor.forClass(CreateCheckoutSessionCommand.class);
		verify(stripeCheckoutPort).createCheckoutSession(captor.capture());
		assertThat(captor.getValue().amount().getAmount()).isEqualByComparingTo("0.50");
	}

	@Test
	@DisplayName("동시 만료 복구 시 CAS 충돌 후 이미 CANCELED면 이력 중복 없이 통과한다")
	void concurrentExpireRecoveryDoesNotDuplicateHistory() {
		Payment existing = processingPaymentWithSession();
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(existing));
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(stripeCheckoutPort.retrieveCheckoutSession("cs_test_1"))
				.thenReturn(Optional.of(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "expired", null)));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(existing.getPaymentUuid()))
				.thenReturn(Optional.of(processingPaymentWithSession()));
		org.mockito.Mockito.doThrow(new ConcurrentPaymentUpdateException("cas"))
				.when(paymentRepositoryPort)
				.update(any(), any());
		when(paymentRepositoryPort.findByPaymentUuid(existing.getPaymentUuid()))
				.thenReturn(Optional.of(canceledPayment(
						existing.getPaymentUuid(), IDEMPOTENCY, "cs_test_1")));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.CHECKOUT_SESSION_UNAVAILABLE);

		verify(paymentRepositoryPort, times(1)).update(any(), any());
	}

	@Test
	@DisplayName("Stripe 멱등 키 처리 중 충돌 후 선행 Session을 재조회해 재사용한다")
	void recoversCheckoutSessionAfterStripeIdempotencyInProgress() {
		Payment existing = readyPayment(UUID.fromString("eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee"));
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(existing));
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenThrow(new CheckoutSessionCreationInProgressException("in progress"));
		when(paymentRepositoryPort.findByPaymentUuid(existing.getPaymentUuid()))
				.thenReturn(Optional.of(existing))
				.thenAnswer(invocation -> {
					Payment attached = readyPayment(existing.getPaymentUuid());
					attached.attachCheckoutSession("cs_peer", PaymentChangeSource.SYSTEM);
					return Optional.of(attached);
				});
		when(stripeCheckoutPort.retrieveCheckoutSession("cs_peer"))
				.thenReturn(Optional.of(new CheckoutSessionResult(
						"cs_peer", "https://checkout.stripe.com/c/pay/cs_peer", "open", null)));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(existing.getPaymentUuid()))
				.thenAnswer(invocation -> {
					Payment attached = readyPayment(existing.getPaymentUuid());
					attached.attachCheckoutSession("cs_peer", PaymentChangeSource.SYSTEM);
					return Optional.of(attached);
				});

		CreatePaymentResult result = service.createPayment(command());

		assertThat(result.reused()).isTrue();
		assertThat(result.checkoutUrl()).contains("cs_peer");
		verify(stripeCheckoutPort, times(1)).createCheckoutSession(any());
		verify(stripeCheckoutPort).retrieveCheckoutSession("cs_peer");
	}

	@Test
	@DisplayName("Stripe 멱등 충돌 후 Session 연결 대기 시간을 초과하면 BAD_GATEWAY다")
	void failsWhenPeerSessionWaitTimesOut() {
		Payment existing = readyPayment(UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff"));
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(existing));
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenThrow(new CheckoutSessionCreationInProgressException("in progress"));
		when(paymentRepositoryPort.findByPaymentUuid(existing.getPaymentUuid()))
				.thenReturn(Optional.of(existing));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.BAD_GATEWAY);

		verify(stripeCheckoutPort, times(1)).createCheckoutSession(any());
		verify(stripeCheckoutPort, never()).retrieveCheckoutSession(any());
		verify(paymentRepositoryPort, times(CreatePaymentService.SESSION_WAIT_MAX_ATTEMPTS))
				.findByPaymentUuid(existing.getPaymentUuid());
	}

	@Test
	@DisplayName("재조회 중 선행 결제가 FAILED면 PAYMENT_RETRY_WITH_NEW_KEY다")
	void failsWhenPeerPaymentBecomesFailedDuringWait() {
		Payment existing = readyPayment(UUID.fromString("12121212-1212-1212-1212-121212121212"));
		Payment failed = Payment.restore(
				existing.getPaymentUuid(),
				TRADE,
				BUYER,
				PRODUCT,
				Money.of(new BigDecimal("125.00"), CurrencyCode.USD),
				PaymentMethod.CARD,
				PaymentProvider.STRIPE,
				"Nike Dunk Low",
				"PAYMENT",
				"2026-01",
				Instant.parse("2026-01-01T00:00:00Z"),
				IDEMPOTENCY,
				PaymentStatus.FAILED,
				null,
				null,
				null,
				null,
				null,
				null,
				null,
				null);
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(existing));
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenThrow(new CheckoutSessionCreationInProgressException("in progress"));
		when(paymentRepositoryPort.findByPaymentUuid(existing.getPaymentUuid()))
				.thenReturn(Optional.of(failed));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.PAYMENT_RETRY_WITH_NEW_KEY);

		verify(stripeCheckoutPort, never()).retrieveCheckoutSession(any());
		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("동일 멱등 키 Stripe Session 생성 충돌 시 두 요청이 한 Session을 재사용한다")
	void concurrentRequestsShareSingleCheckoutSessionAfterStripeInProgress() throws Exception {
		AtomicReference<Payment> ledger = new AtomicReference<>();
		AtomicInteger createCalls = new AtomicInteger();
		AtomicInteger statusHistoryWrites = new AtomicInteger();
		AtomicInteger successfulCreates = new AtomicInteger();

		CountDownLatch firstStripeEntered = new CountDownLatch(1);
		CountDownLatch releaseFirstStripe = new CountDownLatch(1);
		CountDownLatch secondEnteredWait = new CountDownLatch(1);
		CountDownLatch firstAttachedSession = new CountDownLatch(1);

		CreatePaymentService concurrentService = new CreatePaymentService(
				paymentRepositoryPort,
				tradeQueryPort,
				tradePaymentBoundPort,
				stripeCheckoutPort,
				testStripeProperties(),
				transactionTemplate,
				millis -> {
					secondEnteredWait.countDown();
					if (!firstAttachedSession.await(TEST_WAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
						throw new InterruptedException("peer session attach wait timed out");
					}
				});

		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenAnswer(invocation -> {
			Payment current = ledger.get();
			return current == null ? Optional.empty() : Optional.of(copyPayment(current));
		});
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenAnswer(invocation -> {
			Payment current = ledger.get();
			return current == null ? List.of() : List.of(copyPayment(current));
		});
		org.mockito.Mockito.doAnswer(invocation -> {
					Payment payment = invocation.getArgument(0);
					ledger.compareAndSet(null, copyPayment(payment));
					return null;
				})
				.when(paymentRepositoryPort)
				.insert(any(), any());

		when(stripeCheckoutPort.createCheckoutSession(any())).thenAnswer(invocation -> {
			int call = createCalls.incrementAndGet();
			if (call == 1) {
				firstStripeEntered.countDown();
				if (!releaseFirstStripe.await(TEST_WAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
					throw new IllegalStateException("first stripe release timed out");
				}
				successfulCreates.incrementAndGet();
				return new CheckoutSessionResult(
						"cs_shared", "https://checkout.stripe.com/c/pay/cs_shared", "open", null);
			}
			throw new CheckoutSessionCreationInProgressException("idempotency key in use");
		});

		when(paymentRepositoryPort.findByPaymentUuidForUpdate(any())).thenAnswer(invocation -> {
			UUID uuid = invocation.getArgument(0);
			Payment current = ledger.get();
			if (current == null || !current.getPaymentUuid().equals(uuid)) {
				return Optional.empty();
			}
			return Optional.of(copyPayment(current));
		});
		when(paymentRepositoryPort.findByPaymentUuid(any())).thenAnswer(invocation -> {
			UUID uuid = invocation.getArgument(0);
			Payment current = ledger.get();
			if (current == null || !current.getPaymentUuid().equals(uuid)) {
				return Optional.empty();
			}
			return Optional.of(copyPayment(current));
		});
		org.mockito.Mockito.doAnswer(invocation -> {
					Payment updated = invocation.getArgument(0);
					PaymentStatusChange change = invocation.getArgument(1);
					ledger.set(copyPayment(updated));
					if (change != null) {
						statusHistoryWrites.incrementAndGet();
					}
					firstAttachedSession.countDown();
					return null;
				})
				.when(paymentRepositoryPort)
				.update(any(), any());
		when(stripeCheckoutPort.retrieveCheckoutSession("cs_shared"))
				.thenReturn(Optional.of(new CheckoutSessionResult(
						"cs_shared", "https://checkout.stripe.com/c/pay/cs_shared", "open", null)));

		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			Future<CreatePaymentResult> firstFuture =
					executor.submit(() -> concurrentService.createPayment(command()));

			if (!firstStripeEntered.await(TEST_WAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
				throw new IllegalStateException("first stripe call did not start");
			}

			Future<CreatePaymentResult> secondFuture =
					executor.submit(() -> concurrentService.createPayment(command()));

			if (!secondEnteredWait.await(TEST_WAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
				throw new IllegalStateException("second request did not enter wait loop");
			}

			releaseFirstStripe.countDown();

			CreatePaymentResult first = firstFuture.get(TEST_WAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
			CreatePaymentResult second = secondFuture.get(TEST_WAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS);

			assertThat(first.reused()).isFalse();
			assertThat(second.reused()).isTrue();
			assertThat(first.paymentUuid()).isEqualTo(second.paymentUuid());
			assertThat(first.checkoutUrl()).isEqualTo(second.checkoutUrl());
			assertThat(first.checkoutUrl()).contains("cs_shared");

			assertThat(createCalls.get()).isEqualTo(2);
			assertThat(successfulCreates.get()).isEqualTo(1);
			assertThat(statusHistoryWrites.get()).isEqualTo(1);
			assertThat(ledger.get().getStatus()).isEqualTo(PaymentStatus.PROCESSING);
			assertThat(ledger.get().getProviderSessionId()).isEqualTo("cs_shared");
		} finally {
			executor.shutdownNow();
		}
	}

	@Test
	@DisplayName("동시 요청 대기 중 동일 키 결제가 CANCELED면 PAYMENT_RETRY_WITH_NEW_KEY다")
	void failsWhenPeerPaymentBecomesCanceledDuringWait() {
		Payment existing = readyPayment(UUID.fromString("13131313-1313-1313-1313-131313131313"));
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(existing));
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenThrow(new CheckoutSessionCreationInProgressException("in progress"));
		when(paymentRepositoryPort.findByPaymentUuid(existing.getPaymentUuid()))
				.thenReturn(Optional.of(canceledPayment(existing.getPaymentUuid(), IDEMPOTENCY, null)));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.PAYMENT_RETRY_WITH_NEW_KEY);

		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("멱등 키 UNIQUE 충돌 후 기존 결제가 FAILED면 PAYMENT_RETRY_WITH_NEW_KEY다")
	void returnsRetryCodeWhenIdempotencyConflictFindsFailedPayment() {
		Payment failed = failedPayment(
				UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"), IDEMPOTENCY);
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY))
				.thenReturn(Optional.empty())
				.thenReturn(Optional.of(failed));
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of());
		org.mockito.Mockito.doThrow(new IdempotencyKeyConflictException("duplicate key"))
				.when(paymentRepositoryPort)
				.insert(any(), any());

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.PAYMENT_RETRY_WITH_NEW_KEY);

		verify(stripeCheckoutPort, never()).createCheckoutSession(any());
		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("멱등 키 UNIQUE 충돌 후 기존 결제가 CANCELED면 PAYMENT_RETRY_WITH_NEW_KEY다")
	void returnsRetryCodeWhenIdempotencyConflictFindsCanceledPayment() {
		Payment canceled = canceledPayment(
				UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"), IDEMPOTENCY, "cs_old");
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY))
				.thenReturn(Optional.empty())
				.thenReturn(Optional.of(canceled));
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of());
		org.mockito.Mockito.doThrow(new IdempotencyKeyConflictException("duplicate key"))
				.when(paymentRepositoryPort)
				.insert(any(), any());

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.PAYMENT_RETRY_WITH_NEW_KEY);

		verify(stripeCheckoutPort, never()).createCheckoutSession(any());
	}

	@Test
	@DisplayName("활성 결제 충돌 복구에서 동일 키 결제가 FAILED면 PAYMENT_RETRY_WITH_NEW_KEY다")
	void returnsRetryCodeWhenActiveConflictFindsFailedPayment() {
		Payment failed = failedPayment(
				UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"), IDEMPOTENCY);
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY))
				.thenReturn(Optional.empty())
				.thenReturn(Optional.of(failed));
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of());
		org.mockito.Mockito.doThrow(new ActivePaymentExistsException("active"))
				.when(paymentRepositoryPort)
				.insert(any(), any());

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.PAYMENT_RETRY_WITH_NEW_KEY);
	}

	@Test
	@DisplayName("Session 연결 직전 결제가 FAILED로 확정되면 PAYMENT_RETRY_WITH_NEW_KEY다")
	void returnsRetryCodeWhenAttachFindsFailedPayment() {
		Payment existing = readyPayment(UUID.fromString("14141414-1414-1414-1414-141414141414"));
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(existing));
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenReturn(new CheckoutSessionResult(
						"cs_late", "https://checkout.stripe.com/c/pay/cs_late", "open", null));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(existing.getPaymentUuid()))
				.thenReturn(Optional.of(failedPayment(existing.getPaymentUuid(), IDEMPOTENCY)));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.PAYMENT_RETRY_WITH_NEW_KEY);

		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("동시 갱신 이후 기존 결제가 FAILED면 PAYMENT_RETRY_WITH_NEW_KEY다")
	void returnsRetryCodeAfterConcurrentUpdateFindsFailedPayment() {
		Payment existing = readyPayment(UUID.fromString("15151515-1515-1515-1515-151515151515"));
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(existing));
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenReturn(new CheckoutSessionResult(
						"cs_cas", "https://checkout.stripe.com/c/pay/cs_cas", "open", null));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(existing.getPaymentUuid()))
				.thenReturn(Optional.of(readyPayment(existing.getPaymentUuid())));
		org.mockito.Mockito.doThrow(new ConcurrentPaymentUpdateException("cas"))
				.when(paymentRepositoryPort)
				.update(any(), any());
		when(paymentRepositoryPort.findByPaymentUuid(existing.getPaymentUuid()))
				.thenReturn(Optional.of(failedPayment(existing.getPaymentUuid(), IDEMPOTENCY)));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.PAYMENT_RETRY_WITH_NEW_KEY);
	}

	@Test
	@DisplayName("동시 갱신 이후 종료 상태가 저장되지 않았으면 기존 동시성 예외를 유지한다")
	void keepsConcurrentUpdateWhenTerminalStateWasNotSaved() {
		Payment existing = readyPayment(UUID.fromString("16161616-1616-1616-1616-161616161616"));
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(existing));
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenReturn(new CheckoutSessionResult(
						"cs_cas", "https://checkout.stripe.com/c/pay/cs_cas", "open", null));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(existing.getPaymentUuid()))
				.thenReturn(Optional.of(readyPayment(existing.getPaymentUuid())));
		org.mockito.Mockito.doThrow(new ConcurrentPaymentUpdateException("cas"))
				.when(paymentRepositoryPort)
				.update(any(), any());
		when(paymentRepositoryPort.findByPaymentUuid(existing.getPaymentUuid()))
				.thenReturn(Optional.of(readyPayment(existing.getPaymentUuid())));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(ConcurrentPaymentUpdateException.class);
	}

	@Test
	@DisplayName("Session 복구 후 재조회 결과가 CANCELED면 PAYMENT_RETRY_WITH_NEW_KEY다")
	void returnsRetryCodeWhenRefreshedPaymentIsCanceled() {
		Payment existing = processingPaymentWithSession();
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(existing));
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(stripeCheckoutPort.retrieveCheckoutSession("cs_test_1"))
				.thenReturn(Optional.of(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "open", null)));
		when(paymentRepositoryPort.findByPaymentUuid(existing.getPaymentUuid()))
				.thenReturn(Optional.of(canceledPayment(
						existing.getPaymentUuid(), IDEMPOTENCY, "cs_test_1")));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.PAYMENT_RETRY_WITH_NEW_KEY);

		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("4905 이후 신규 멱등 키로는 기존 검증을 거쳐 결제를 생성한다")
	void createsPaymentWithNewKeyAfterRetrySignal() {
		Payment failed = failedPayment(
				UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"), "old-failed-idem");
		when(paymentRepositoryPort.findByIdempotencyKey("old-failed-idem"))
				.thenReturn(Optional.of(failed));

		CreatePaymentCommand sameKey = new CreatePaymentCommand(
				BUYER,
				INTERNAL_TOKEN,
				"old-failed-idem",
				TRADE,
				PaymentMethod.CARD,
				"PAYMENT",
				"2026-01",
				true);
		assertThatThrownBy(() -> service.createPayment(sameKey))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.PAYMENT_RETRY_WITH_NEW_KEY);

		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of(failed));
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenReturn(new CheckoutSessionResult(
						"cs_retry", "https://checkout.stripe.com/c/pay/cs_retry", "open", null));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(any()))
				.thenAnswer(invocation -> Optional.of(readyPayment(invocation.getArgument(0))));
		when(paymentRepositoryPort.findByPaymentUuid(any())).thenAnswer(invocation -> {
			Payment payment = readyPayment(invocation.getArgument(0));
			payment.attachCheckoutSession("cs_retry", PaymentChangeSource.SYSTEM);
			return Optional.of(payment);
		});

		CreatePaymentResult result = service.createPayment(command());

		assertThat(result.reused()).isFalse();
		assertThat(result.checkoutUrl()).contains("cs_retry");
		verify(paymentRepositoryPort).insert(any(), any());
	}

	@Test
	@DisplayName("불확실 실패로 READY가 유지된 동일 키 재요청은 Session을 복구한다")
	void recoversReadyPaymentAfterUncertainFailure() {
		Payment existing = readyPayment(UUID.fromString("17171717-1717-1717-1717-171717171717"));
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(existing));
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenReturn(new CheckoutSessionResult(
						"cs_recover", "https://checkout.stripe.com/c/pay/cs_recover", "open", null));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(existing.getPaymentUuid()))
				.thenReturn(Optional.of(existing));
		when(paymentRepositoryPort.findByPaymentUuid(existing.getPaymentUuid()))
				.thenAnswer(invocation -> {
					Payment payment = readyPayment(existing.getPaymentUuid());
					payment.attachCheckoutSession("cs_recover", PaymentChangeSource.SYSTEM);
					return Optional.of(payment);
				});

		CreatePaymentResult result = service.createPayment(command());

		assertThat(result.reused()).isTrue();
		assertThat(result.checkoutUrl()).contains("cs_recover");
		verify(stripeCheckoutPort).createCheckoutSession(any());
	}

	@Test
	@DisplayName("다른 구매자의 동일 키 FAILED 재요청은 기존 접근 거부를 유지한다")
	void rejectsOtherBuyerRetryOnFailedPayment() {
		Payment failed = Payment.restore(
				UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"),
				TRADE,
				UUID.fromString("99999999-9999-9999-9999-999999999999"),
				PRODUCT,
				Money.of(new BigDecimal("125.00"), CurrencyCode.USD),
				PaymentMethod.CARD,
				PaymentProvider.STRIPE,
				"Nike Dunk Low",
				"PAYMENT",
				"2026-01",
				Instant.parse("2026-01-01T00:00:00Z"),
				IDEMPOTENCY,
				PaymentStatus.FAILED,
				null,
				null,
				null,
				null,
				Instant.parse("2026-01-01T01:00:00Z"),
				null,
				"parameter_invalid",
				"Invalid success_url");
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(failed));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(com.spark.backend_payment.domain.exception.PaymentAccessDeniedException.class);

		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("종료 상태여도 동일 키 요청 데이터가 다르면 IDEMPOTENCY_KEY_CONFLICT다")
	void rejectsMismatchedPayloadOnEndedPayment() {
		Payment failed = failedPayment(
				UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"), IDEMPOTENCY);
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(failed));

		CreatePaymentCommand otherTrade = new CreatePaymentCommand(
				BUYER,
				INTERNAL_TOKEN,
				IDEMPOTENCY,
				UUID.randomUUID(),
				PaymentMethod.CARD,
				"PAYMENT",
				"2026-01",
				true);

		assertThatThrownBy(() -> service.createPayment(otherTrade))
				.isInstanceOf(IdempotencyKeyConflictException.class);
	}

	@Test
	@DisplayName("SUCCEEDED 상태의 동일 키 재요청은 ACTIVE_PAYMENT_EXISTS를 유지한다")
	void rejectsSucceededSameKeyRetry() {
		Payment succeeded = restoredPayment(
				UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"),
				IDEMPOTENCY,
				PaymentStatus.SUCCEEDED,
				"cs_test_1");
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(succeeded));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.ACTIVE_PAYMENT_EXISTS);
	}

	@Test
	@DisplayName("REFUNDED 결제가 있으면 다른 멱등 키의 동일 거래 신규 결제를 거절한다")
	void blocksNewPaymentWhenTradeAlreadyRefunded() {
		Payment refunded = restoredPayment(
				UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"),
				"refunded-idem-key",
				PaymentStatus.REFUNDED,
				"cs_test_1");
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of(refunded));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(ActivePaymentExistsException.class);
		verify(stripeCheckoutPort, never()).createCheckoutSession(any());
		verify(paymentRepositoryPort, never()).insert(any(), any());
		verify(paymentRepositoryPort, never()).update(any(), any());
		assertThat(refunded.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
		assertThat(refunded.blocksNewAttempt()).isTrue();
	}

	@Test
	@DisplayName("REFUNDED 상태의 동일 키 재요청은 ACTIVE_PAYMENT_EXISTS를 유지한다")
	void rejectsRefundedSameKeyRetry() {
		Payment refunded = restoredPayment(
				UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"),
				IDEMPOTENCY,
				PaymentStatus.REFUNDED,
				"cs_test_1");
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(refunded));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.ACTIVE_PAYMENT_EXISTS);
	}

	@Test
	@DisplayName("신규 키 재시도 시 다른 활성 결제가 있으면 ACTIVE_PAYMENT_EXISTS를 유지한다")
	void keepsActivePaymentGuardOnNewKeyRetry() {
		Payment failed = failedPayment(
				UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"), "old-failed-idem");
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE))
				.thenReturn(List.of(failed, processingPaymentWithSession("other-active-key")));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(ActivePaymentExistsException.class);
		verify(paymentRepositoryPort, never()).insert(any(), any());
	}

	@Test
	@DisplayName("신규 키 요청은 결제 완료 거래면 활성 결제 조회 전에 TRADE_NOT_PAYABLE이다")
	void prefersTradeNotPayableOverActivePaymentOnNewKey() {
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(new TradeSnapshot(
						TRADE,
						BUYER,
						PRODUCT,
						"Nike Dunk Low",
						new BigDecimal("120.00"),
						new BigDecimal("5.00"),
						"AWAITING_PAYMENT",
						"PENDING",
						LocalDateTime.parse("2026-01-01T00:00:00"),
						null)));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.TRADE_NOT_PAYABLE);

		verify(paymentRepositoryPort, never()).findByTradeUuid(any());
		verify(paymentRepositoryPort, never()).insert(any(), any());
		verify(stripeCheckoutPort, never()).createCheckoutSession(any());
	}

	@Test
	@DisplayName("신규 키 재시도 시 SUCCEEDED 결제가 있으면 신규 생성을 제한한다")
	void keepsSucceededBlockOnNewKeyRetry() {
		Payment succeeded = restoredPayment(
				UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"),
				"old-succeeded",
				PaymentStatus.SUCCEEDED,
				"cs_test_1");
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of(succeeded));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(ActivePaymentExistsException.class);
		verify(stripeCheckoutPort, never()).createCheckoutSession(any());
	}

	@Test
	@DisplayName("Checkout URL 반환 전에 Payment Bound를 호출한다")
	void bindsPaymentBeforeReturningCheckoutUrl() {
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of());
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenReturn(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "open", null));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(any()))
				.thenAnswer(invocation -> Optional.of(readyPayment(invocation.getArgument(0))));
		when(paymentRepositoryPort.findByPaymentUuid(any())).thenAnswer(invocation -> {
			Payment payment = readyPayment(invocation.getArgument(0));
			payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
			return Optional.of(payment);
		});

		CreatePaymentResult result = service.createPayment(command());

		assertThat(result.checkoutUrl()).contains("cs_test_1");
		verify(tradePaymentBoundPort)
				.bindPayment(eq(TRADE), eq(BUYER), eq(INTERNAL_TOKEN), eq(result.paymentUuid()), isNull());
	}

	@Test
	@DisplayName("동일 멱등 키 재요청은 같은 paymentUuid로 Bound를 다시 호출한다")
	void rebindsSamePaymentUuidOnIdempotentRetry() {
		Payment existing = processingPaymentWithSession();
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(existing));
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(stripeCheckoutPort.retrieveCheckoutSession("cs_test_1"))
				.thenReturn(Optional.of(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "open", null)));
		when(paymentRepositoryPort.findByPaymentUuid(existing.getPaymentUuid()))
				.thenReturn(Optional.of(existing));

		CreatePaymentResult result = service.createPayment(command());

		assertThat(result.reused()).isTrue();
		verify(tradePaymentBoundPort)
				.bindPayment(
						eq(TRADE),
						eq(BUYER),
						eq(INTERNAL_TOKEN),
						eq(existing.getPaymentUuid()),
						isNull());
	}

	@Test
	@DisplayName("Payment Bound 실패 시 Session을 만료하고 checkoutUrl을 반환하지 않는다")
	void expiresSessionWhenPaymentBoundFails() {
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of());
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenReturn(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "open", null));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(any()))
				.thenAnswer(invocation -> {
					Payment payment = readyPayment(invocation.getArgument(0));
					payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
					return Optional.of(payment);
				});
		when(paymentRepositoryPort.findByPaymentUuid(any())).thenAnswer(invocation -> {
			Payment payment = readyPayment(invocation.getArgument(0));
			payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
			return Optional.of(payment);
		});
		doThrow(new BusinessException(ErrorCode.TRADE_NOT_PAYABLE))
				.when(tradePaymentBoundPort)
				.bindPayment(any(), any(), any(), any(), any());
		when(stripeCheckoutPort.expireCheckoutSession("cs_test_1"))
				.thenReturn(Optional.of(new CheckoutSessionResult("cs_test_1", null, "expired", null)));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.TRADE_NOT_PAYABLE);

		verify(stripeCheckoutPort).expireCheckoutSession("cs_test_1");
		verify(paymentRepositoryPort).update(any(), any());
	}

	@Test
	@DisplayName("배송지 누락으로 Bound가 거절되면 Session을 정리하고 배송지 오류를 반환한다")
	void expiresSessionWhenBuyerAddressIsRequired() {
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of());
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenReturn(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "open", null));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(any()))
				.thenAnswer(invocation -> {
					Payment payment = readyPayment(invocation.getArgument(0));
					payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
					return Optional.of(payment);
				});
		when(paymentRepositoryPort.findByPaymentUuid(any())).thenAnswer(invocation -> {
			Payment payment = readyPayment(invocation.getArgument(0));
			payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
			return Optional.of(payment);
		});
		doThrow(new BusinessException(ErrorCode.TRADE_BUYER_ADDRESS_REQUIRED))
				.when(tradePaymentBoundPort)
				.bindPayment(any(), any(), any(), any(), any());
		when(stripeCheckoutPort.expireCheckoutSession("cs_test_1"))
				.thenReturn(Optional.of(new CheckoutSessionResult("cs_test_1", null, "expired", null)));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.TRADE_BUYER_ADDRESS_REQUIRED);

		verify(stripeCheckoutPort).expireCheckoutSession("cs_test_1");
		verify(paymentRepositoryPort).update(any(), any());
	}

	@Test
	@DisplayName("Payment Bound 타임아웃은 같은 paymentUuid로 재시도한다")
	void retriesSamePaymentUuidAfterBoundTimeout() {
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of());
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenReturn(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "open", null));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(any()))
				.thenAnswer(invocation -> Optional.of(readyPayment(invocation.getArgument(0))));
		when(paymentRepositoryPort.findByPaymentUuid(any())).thenAnswer(invocation -> {
			Payment payment = readyPayment(invocation.getArgument(0));
			payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
			return Optional.of(payment);
		});
		doThrow(new BusinessException(ErrorCode.PURCHASE_SERVICE_UNAVAILABLE))
				.doNothing()
				.when(tradePaymentBoundPort)
				.bindPayment(any(), any(), any(), any(), any());

		CreatePaymentResult result = service.createPayment(command());

		assertThat(result.checkoutUrl()).contains("cs_test_1");
		verify(tradePaymentBoundPort, times(2))
				.bindPayment(eq(TRADE), eq(BUYER), eq(INTERNAL_TOKEN), eq(result.paymentUuid()), isNull());
		verify(stripeCheckoutPort, never()).expireCheckoutSession(any());
	}

	@Test
	@DisplayName("Payment Bound 응답 유실 후 거래에 같은 UUID가 있으면 checkoutUrl을 반환한다")
	void returnsCheckoutUrlWhenTimedOutBoundAlreadyApplied() {
		AtomicReference<UUID> created = new AtomicReference<>();
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN)).thenAnswer(invocation -> {
			UUID bound = created.get();
			return Optional.of(new TradeSnapshot(
					TRADE,
					BUYER,
					PRODUCT,
					"Nike Dunk Low",
					new BigDecimal("120.00"),
					new BigDecimal("5.00"),
					"AWAITING_PAYMENT",
					"PENDING",
					null,
					bound));
		});
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of());
		when(stripeCheckoutPort.createCheckoutSession(any())).thenAnswer(invocation -> {
			CreateCheckoutSessionCommand createdCommand = invocation.getArgument(0);
			created.set(createdCommand.paymentUuid());
			return new CheckoutSessionResult(
					"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "open", null);
		});
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(any()))
				.thenAnswer(invocation -> Optional.of(readyPayment(invocation.getArgument(0))));
		when(paymentRepositoryPort.findByPaymentUuid(any())).thenAnswer(invocation -> {
			Payment payment = readyPayment(invocation.getArgument(0));
			payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
			return Optional.of(payment);
		});
		doThrow(new BusinessException(ErrorCode.PURCHASE_SERVICE_UNAVAILABLE))
				.when(tradePaymentBoundPort)
				.bindPayment(any(), any(), any(), any(), any());

		CreatePaymentResult result = service.createPayment(command());

		assertThat(result.checkoutUrl()).contains("cs_test_1");
		verify(tradePaymentBoundPort, times(CreatePaymentService.BIND_RETRY_MAX_ATTEMPTS))
				.bindPayment(any(), any(), any(), any(), any());
		verify(stripeCheckoutPort, never()).expireCheckoutSession(any());
	}

	@Test
	@DisplayName("FAILED 결제 이후 재결제는 previousPaymentUuid를 전달한다")
	void rebindsNewPaymentAfterFailedPayment() {
		UUID previous = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
		Payment failed = failedPayment(previous, "old-failed-idem");
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(new TradeSnapshot(
						TRADE,
						BUYER,
						PRODUCT,
						"Nike Dunk Low",
						new BigDecimal("120.00"),
						new BigDecimal("5.00"),
						"AWAITING_PAYMENT",
						"FAILED",
						null,
						previous)));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of(failed));
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenReturn(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "open", null));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(any()))
				.thenAnswer(invocation -> Optional.of(readyPayment(invocation.getArgument(0))));
		when(paymentRepositoryPort.findByPaymentUuid(any())).thenAnswer(invocation -> {
			UUID paymentUuid = invocation.getArgument(0);
			if (previous.equals(paymentUuid)) {
				return Optional.of(failed);
			}
			Payment payment = readyPayment(paymentUuid);
			payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
			return Optional.of(payment);
		});

		CreatePaymentResult result = service.createPayment(command());

		assertThat(result.checkoutUrl()).contains("cs_test_1");
		verify(tradePaymentBoundPort)
				.bindPayment(eq(TRADE), eq(BUYER), eq(INTERNAL_TOKEN), eq(result.paymentUuid()), eq(previous));
	}

	@Test
	@DisplayName("CANCELED 결제 이후 재결제는 previousPaymentUuid를 전달한다")
	void rebindsNewPaymentAfterCanceledPayment() {
		UUID previous = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
		Payment canceled = canceledPayment(previous, "old-canceled-idem", "cs_old");
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(new TradeSnapshot(
						TRADE,
						BUYER,
						PRODUCT,
						"Nike Dunk Low",
						new BigDecimal("120.00"),
						new BigDecimal("5.00"),
						"AWAITING_PAYMENT",
						"CANCELED",
						null,
						previous)));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of(canceled));
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenReturn(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "open", null));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(any()))
				.thenAnswer(invocation -> Optional.of(readyPayment(invocation.getArgument(0))));
		when(paymentRepositoryPort.findByPaymentUuid(any())).thenAnswer(invocation -> {
			UUID paymentUuid = invocation.getArgument(0);
			if (previous.equals(paymentUuid)) {
				return Optional.of(canceled);
			}
			Payment payment = readyPayment(paymentUuid);
			payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
			return Optional.of(payment);
		});

		CreatePaymentResult result = service.createPayment(command());

		verify(tradePaymentBoundPort)
				.bindPayment(eq(TRADE), eq(BUYER), eq(INTERNAL_TOKEN), eq(result.paymentUuid()), eq(previous));
	}

	@Test
	@DisplayName("이전 결제가 SUCCEEDED면 새 paymentUuid 연결을 거절한다")
	void rejectsRebindWhenPreviousPaymentSucceeded() {
		UUID previous = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
		Payment succeeded = restoredPayment(previous, "old-succeeded", PaymentStatus.SUCCEEDED, "cs_old");
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(new TradeSnapshot(
						TRADE,
						BUYER,
						PRODUCT,
						"Nike Dunk Low",
						new BigDecimal("120.00"),
						new BigDecimal("5.00"),
						"AWAITING_PAYMENT",
						"PENDING",
						null,
						previous)));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of());
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenReturn(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "open", null));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(any()))
				.thenAnswer(invocation -> {
					Payment payment = readyPayment(invocation.getArgument(0));
					if (!previous.equals(invocation.getArgument(0))) {
						payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
					}
					return Optional.of(payment);
				});
		when(paymentRepositoryPort.findByPaymentUuid(any())).thenAnswer(invocation -> {
			UUID paymentUuid = invocation.getArgument(0);
			if (previous.equals(paymentUuid)) {
				return Optional.of(succeeded);
			}
			Payment payment = readyPayment(paymentUuid);
			payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
			return Optional.of(payment);
		});
		when(stripeCheckoutPort.expireCheckoutSession("cs_test_1"))
				.thenReturn(Optional.of(new CheckoutSessionResult("cs_test_1", null, "expired", null)));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.TRADE_NOT_PAYABLE);

		verify(tradePaymentBoundPort, never()).bindPayment(any(), any(), any(), any(), any());
		verify(stripeCheckoutPort).expireCheckoutSession("cs_test_1");
	}

	@Test
	@DisplayName("동일 멱등 키 재요청 중 바인딩 직전 거래 재조회가 실패하면 Session을 만료하지 않는다")
	void keepsSessionWhenBoundTradeReloadFailsOnIdempotentRetry() {
		Payment existing = processingPaymentWithSession();
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(existing));
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()))
				.thenThrow(new BusinessException(ErrorCode.PURCHASE_SERVICE_UNAVAILABLE));
		when(stripeCheckoutPort.retrieveCheckoutSession("cs_test_1"))
				.thenReturn(Optional.of(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "open", null)));
		when(paymentRepositoryPort.findByPaymentUuid(existing.getPaymentUuid()))
				.thenReturn(Optional.of(existing));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.PURCHASE_SERVICE_UNAVAILABLE);

		assertThat(existing.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
		assertThat(existing.getProviderSessionId()).isEqualTo("cs_test_1");
		verify(stripeCheckoutPort, never()).expireCheckoutSession(any());
		verify(paymentRepositoryPort, never()).update(any(), any());
		verify(tradePaymentBoundPort, never()).bindPayment(any(), any(), any(), any(), any());
	}

	@Test
	@DisplayName("Payment Bound 응답 유실 후 최종 확인 조회가 실패하면 Session을 만료하지 않는다")
	void keepsSessionWhenBoundConfirmationQueryFails() {
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()))
				.thenReturn(Optional.of(payableTrade()))
				.thenThrow(new BusinessException(ErrorCode.PURCHASE_SERVICE_UNAVAILABLE));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of());
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenReturn(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "open", null));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(any()))
				.thenAnswer(invocation -> Optional.of(readyPayment(invocation.getArgument(0))));
		when(paymentRepositoryPort.findByPaymentUuid(any())).thenAnswer(invocation -> {
			Payment payment = readyPayment(invocation.getArgument(0));
			payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
			return Optional.of(payment);
		});
		doThrow(new BusinessException(ErrorCode.PURCHASE_SERVICE_UNAVAILABLE))
				.when(tradePaymentBoundPort)
				.bindPayment(any(), any(), any(), any(), any());

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.PURCHASE_SERVICE_UNAVAILABLE);

		verify(tradePaymentBoundPort, times(CreatePaymentService.BIND_RETRY_MAX_ATTEMPTS))
				.bindPayment(any(), any(), any(), any(), any());
		verify(stripeCheckoutPort, never()).expireCheckoutSession(any());
		verify(paymentRepositoryPort, times(1)).update(any(), any());
	}

	@Test
	@DisplayName("통신 장애 이후 동일 멱등 키 재요청은 기존 Session으로 복구한다")
	void recoversSameIdempotencyKeyAfterBoundCommunicationFailure() {
		Payment existing = processingPaymentWithSession();
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(existing));
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()))
				.thenThrow(new BusinessException(ErrorCode.PURCHASE_SERVICE_UNAVAILABLE))
				.thenReturn(Optional.of(payableTrade()));
		when(stripeCheckoutPort.retrieveCheckoutSession("cs_test_1"))
				.thenReturn(Optional.of(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "open", null)));
		when(paymentRepositoryPort.findByPaymentUuid(existing.getPaymentUuid()))
				.thenReturn(Optional.of(existing));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.PURCHASE_SERVICE_UNAVAILABLE);

		assertThat(existing.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
		assertThat(existing.getProviderSessionId()).isEqualTo("cs_test_1");
		verify(stripeCheckoutPort, never()).expireCheckoutSession(any());
		verify(paymentRepositoryPort, never()).update(any(), any());

		CreatePaymentResult recovered = service.createPayment(command());

		assertThat(recovered.reused()).isTrue();
		assertThat(recovered.paymentUuid()).isEqualTo(existing.getPaymentUuid());
		assertThat(recovered.checkoutUrl()).contains("cs_test_1");
		assertThat(recovered.status()).isEqualTo("PROCESSING");
		verify(tradePaymentBoundPort)
				.bindPayment(
						eq(TRADE),
						eq(BUYER),
						eq(INTERNAL_TOKEN),
						eq(existing.getPaymentUuid()),
						isNull());
		verify(stripeCheckoutPort, never()).expireCheckoutSession(any());
	}

	@Test
	@DisplayName("재시도 후 거래에 같은 paymentUuid가 없으면 Session을 유지하고 UNAVAILABLE을 반환한다")
	void keepsSessionWhenBoundResultIsNotConfirmed() {
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of());
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenReturn(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "open", null));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(any()))
				.thenAnswer(invocation -> Optional.of(readyPayment(invocation.getArgument(0))));
		when(paymentRepositoryPort.findByPaymentUuid(any())).thenAnswer(invocation -> {
			Payment payment = readyPayment(invocation.getArgument(0));
			payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
			return Optional.of(payment);
		});
		doThrow(new BusinessException(ErrorCode.PURCHASE_SERVICE_UNAVAILABLE))
				.when(tradePaymentBoundPort)
				.bindPayment(any(), any(), any(), any(), any());

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.PURCHASE_SERVICE_UNAVAILABLE);

		verify(tradePaymentBoundPort, times(CreatePaymentService.BIND_RETRY_MAX_ATTEMPTS))
				.bindPayment(any(), any(), any(), any(), any());
		verify(stripeCheckoutPort, never()).expireCheckoutSession(any());
	}

	@Test
	@DisplayName("동일 멱등 키 재요청 중 구매 서비스 인증 실패는 기존 Session을 만료하지 않는다")
	void keepsSessionWhenIdempotentRetryTradeReloadUnauthorized() {
		assertKeepsExistingSessionWhenBoundReloadFails(ErrorCode.UNAUTHORIZED);
	}

	@Test
	@DisplayName("동일 멱등 키 재요청 중 구매 서비스 권한 오류는 기존 Session을 만료하지 않는다")
	void keepsSessionWhenIdempotentRetryTradeReloadForbidden() {
		assertKeepsExistingSessionWhenBoundReloadFails(ErrorCode.FORBIDDEN);
	}

	@Test
	@DisplayName("Payment Bound 인증 실패는 Session을 만료하지 않고 checkoutUrl을 반환하지 않는다")
	void keepsSessionWhenPaymentBoundUnauthorized() {
		stubNewPaymentReadyForBound();
		doThrow(new BusinessException(ErrorCode.UNAUTHORIZED))
				.when(tradePaymentBoundPort)
				.bindPayment(any(), any(), any(), any(), any());

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.UNAUTHORIZED);

		verify(stripeCheckoutPort, never()).expireCheckoutSession(any());
		verify(paymentRepositoryPort, times(1)).update(any(), any());
	}

	@Test
	@DisplayName("Payment Bound 권한 오류는 Session을 만료하지 않고 checkoutUrl을 반환하지 않는다")
	void keepsSessionWhenPaymentBoundForbidden() {
		stubNewPaymentReadyForBound();
		doThrow(new BusinessException(ErrorCode.FORBIDDEN))
				.when(tradePaymentBoundPort)
				.bindPayment(any(), any(), any(), any(), any());

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.FORBIDDEN);

		verify(stripeCheckoutPort, never()).expireCheckoutSession(any());
		verify(paymentRepositoryPort, times(1)).update(any(), any());
	}

	@Test
	@DisplayName("Bound 재시도 소진 후 같은 paymentUuid여도 결제 불가 거래면 checkoutUrl을 반환하지 않는다")
	void rejectsCheckoutUrlWhenTimedOutBoundTradeIsNoLongerPayable() {
		AtomicReference<UUID> created = new AtomicReference<>();
		AtomicInteger queries = new AtomicInteger();
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN)).thenAnswer(invocation -> {
			int query = queries.incrementAndGet();
			UUID bound = created.get();
			if (query < 3) {
				return Optional.of(payableTrade(bound));
			}
			return Optional.of(new TradeSnapshot(
					TRADE,
					BUYER,
					PRODUCT,
					"Nike Dunk Low",
					new BigDecimal("120.00"),
					new BigDecimal("5.00"),
					"CANCELED",
					"CANCELED",
					null,
					bound));
		});
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of());
		when(stripeCheckoutPort.createCheckoutSession(any())).thenAnswer(invocation -> {
			CreateCheckoutSessionCommand createdCommand = invocation.getArgument(0);
			created.set(createdCommand.paymentUuid());
			return new CheckoutSessionResult(
					"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "open", null);
		});
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(any()))
				.thenAnswer(invocation -> {
					Payment payment = readyPayment(invocation.getArgument(0));
					payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
					return Optional.of(payment);
				});
		when(paymentRepositoryPort.findByPaymentUuid(any())).thenAnswer(invocation -> {
			Payment payment = readyPayment(invocation.getArgument(0));
			payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
			return Optional.of(payment);
		});
		doThrow(new BusinessException(ErrorCode.PURCHASE_SERVICE_UNAVAILABLE))
				.when(tradePaymentBoundPort)
				.bindPayment(any(), any(), any(), any(), any());
		when(stripeCheckoutPort.expireCheckoutSession("cs_test_1"))
				.thenReturn(Optional.of(new CheckoutSessionResult("cs_test_1", null, "expired", null)));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.TRADE_NOT_PAYABLE);

		verify(tradePaymentBoundPort, times(CreatePaymentService.BIND_RETRY_MAX_ATTEMPTS))
				.bindPayment(any(), any(), any(), any(), any());
		verify(stripeCheckoutPort).expireCheckoutSession("cs_test_1");
	}

	@Test
	@DisplayName("Bound 재시도 소진 후 paidAt이 있으면 checkoutUrl을 반환하지 않는다")
	void rejectsCheckoutUrlWhenTimedOutBoundTradeAlreadyPaid() {
		AtomicReference<UUID> created = new AtomicReference<>();
		AtomicInteger queries = new AtomicInteger();
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN)).thenAnswer(invocation -> {
			int query = queries.incrementAndGet();
			UUID bound = created.get();
			if (query < 3) {
				return Optional.of(payableTrade(bound));
			}
			return Optional.of(new TradeSnapshot(
					TRADE,
					BUYER,
					PRODUCT,
					"Nike Dunk Low",
					new BigDecimal("120.00"),
					new BigDecimal("5.00"),
					"AWAITING_PAYMENT",
					"PENDING",
					LocalDateTime.parse("2026-03-01T00:00:00"),
					bound));
		});
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of());
		when(stripeCheckoutPort.createCheckoutSession(any())).thenAnswer(invocation -> {
			CreateCheckoutSessionCommand createdCommand = invocation.getArgument(0);
			created.set(createdCommand.paymentUuid());
			return new CheckoutSessionResult(
					"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "open", null);
		});
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(any()))
				.thenAnswer(invocation -> {
					Payment payment = readyPayment(invocation.getArgument(0));
					payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
					return Optional.of(payment);
				});
		when(paymentRepositoryPort.findByPaymentUuid(any())).thenAnswer(invocation -> {
			Payment payment = readyPayment(invocation.getArgument(0));
			payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
			return Optional.of(payment);
		});
		doThrow(new BusinessException(ErrorCode.PURCHASE_SERVICE_UNAVAILABLE))
				.when(tradePaymentBoundPort)
				.bindPayment(any(), any(), any(), any(), any());
		when(stripeCheckoutPort.expireCheckoutSession("cs_test_1"))
				.thenReturn(Optional.of(new CheckoutSessionResult("cs_test_1", null, "expired", null)));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.TRADE_NOT_PAYABLE);

		verify(stripeCheckoutPort).expireCheckoutSession("cs_test_1");
	}

	@Test
	@DisplayName("Bound 재시도 소진 후 확인 조회 인증 실패는 Session을 유지한다")
	void keepsSessionWhenBoundConfirmationUnauthorized() {
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()))
				.thenReturn(Optional.of(payableTrade()))
				.thenThrow(new BusinessException(ErrorCode.UNAUTHORIZED));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of());
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenReturn(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "open", null));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(any()))
				.thenAnswer(invocation -> Optional.of(readyPayment(invocation.getArgument(0))));
		when(paymentRepositoryPort.findByPaymentUuid(any())).thenAnswer(invocation -> {
			Payment payment = readyPayment(invocation.getArgument(0));
			payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
			return Optional.of(payment);
		});
		doThrow(new BusinessException(ErrorCode.PURCHASE_SERVICE_UNAVAILABLE))
				.when(tradePaymentBoundPort)
				.bindPayment(any(), any(), any(), any(), any());

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.UNAUTHORIZED);

		verify(stripeCheckoutPort, never()).expireCheckoutSession(any());
		verify(paymentRepositoryPort, times(1)).update(any(), any());
	}

	@Test
	@DisplayName("Bound 재시도 소진 후 paymentStatus가 결제 불가면 checkoutUrl을 반환하지 않는다")
	void rejectsCheckoutUrlWhenTimedOutBoundPaymentStatusIsNotPayable() {
		assertRejectsTimedOutBoundRecovery(new TradeSnapshot(
				TRADE,
				BUYER,
				PRODUCT,
				"Nike Dunk Low",
				new BigDecimal("120.00"),
				new BigDecimal("5.00"),
				"AWAITING_PAYMENT",
				"SUCCEEDED",
				null,
				null), ErrorCode.TRADE_NOT_PAYABLE, true);
	}

	@Test
	@DisplayName("Bound 재시도 소진 후 buyerUuid가 다르면 checkoutUrl을 반환하지 않고 Session을 유지한다")
	void keepsSessionWhenTimedOutBoundBuyerDoesNotMatch() {
		assertRejectsTimedOutBoundRecovery(new TradeSnapshot(
				TRADE,
				UUID.fromString("99999999-9999-9999-9999-999999999999"),
				PRODUCT,
				"Nike Dunk Low",
				new BigDecimal("120.00"),
				new BigDecimal("5.00"),
				"AWAITING_PAYMENT",
				"PENDING",
				null,
				null), ErrorCode.FORBIDDEN, false);
	}

	@Test
	@DisplayName("REFUNDED 거래는 재결제를 허용하지 않는다")
	void rejectsRepaymentAfterRefundedTrade() {
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(new TradeSnapshot(
						TRADE,
						BUYER,
						PRODUCT,
						"Nike Dunk Low",
						new BigDecimal("120.00"),
						new BigDecimal("5.00"),
						"AWAITING_PAYMENT",
						"REFUNDED",
						null,
						UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"))));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.TRADE_NOT_PAYABLE);

		verify(stripeCheckoutPort, never()).createCheckoutSession(any());
		verify(tradePaymentBoundPort, never()).bindPayment(any(), any(), any(), any(), any());
	}

	private static Payment restoredPayment(
			UUID paymentUuid, String idempotencyKey, PaymentStatus status, String sessionId) {
		return Payment.restore(
				paymentUuid,
				TRADE,
				BUYER,
				PRODUCT,
				Money.of(new BigDecimal("125.00"), CurrencyCode.USD),
				PaymentMethod.CARD,
				PaymentProvider.STRIPE,
				"Nike Dunk Low",
				"PAYMENT",
				"2026-01",
				Instant.parse("2026-01-01T00:00:00Z"),
				idempotencyKey,
				status,
				sessionId,
				null,
				null,
				status == PaymentStatus.SUCCEEDED || status == PaymentStatus.REFUNDED
						? Instant.parse("2026-01-01T01:00:00Z")
						: null,
				null,
				null,
				null,
				null);
	}

	private static Payment copyPayment(Payment source) {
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
				source.getStatus(),
				source.getProviderSessionId(),
				source.getProviderIntentId(),
				source.getProviderChargeId(),
				source.getApprovedAt(),
				source.getFailedAt(),
				source.getCanceledAt(),
				source.getFailureCode(),
				source.getFailureReason());
	}

	private static CreatePaymentCommand command() {
		return new CreatePaymentCommand(
				BUYER,
				INTERNAL_TOKEN,
				IDEMPOTENCY,
				TRADE,
				PaymentMethod.CARD,
				"PAYMENT",
				"2026-01",
				true);
	}

	private void assertKeepsExistingSessionWhenBoundReloadFails(ErrorCode errorCode) {
		Payment existing = processingPaymentWithSession();
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(existing));
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()))
				.thenThrow(new BusinessException(errorCode));
		when(stripeCheckoutPort.retrieveCheckoutSession("cs_test_1"))
				.thenReturn(Optional.of(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "open", null)));
		when(paymentRepositoryPort.findByPaymentUuid(existing.getPaymentUuid()))
				.thenReturn(Optional.of(existing));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(errorCode);

		assertThat(existing.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
		assertThat(existing.getProviderSessionId()).isEqualTo("cs_test_1");
		verify(stripeCheckoutPort, never()).expireCheckoutSession(any());
		verify(paymentRepositoryPort, never()).update(any(), any());
		verify(tradePaymentBoundPort, never()).bindPayment(any(), any(), any(), any(), any());
	}

	private void assertRejectsTimedOutBoundRecovery(
			TradeSnapshot recoveredTrade, ErrorCode errorCode, boolean expectCleanup) {
		AtomicReference<UUID> created = new AtomicReference<>();
		AtomicInteger queries = new AtomicInteger();
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN)).thenAnswer(invocation -> {
			int query = queries.incrementAndGet();
			UUID bound = created.get();
			if (query < 3) {
				return Optional.of(payableTrade(bound));
			}
			return Optional.of(new TradeSnapshot(
					recoveredTrade.tradeUuid(),
					recoveredTrade.buyerUuid(),
					recoveredTrade.productUuid(),
					recoveredTrade.productTitle(),
					recoveredTrade.productPriceAmount(),
					recoveredTrade.deliveryFeeAmount(),
					recoveredTrade.phase(),
					recoveredTrade.paymentStatus(),
					recoveredTrade.paidAt(),
					bound));
		});
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of());
		when(stripeCheckoutPort.createCheckoutSession(any())).thenAnswer(invocation -> {
			CreateCheckoutSessionCommand createdCommand = invocation.getArgument(0);
			created.set(createdCommand.paymentUuid());
			return new CheckoutSessionResult(
					"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "open", null);
		});
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(any()))
				.thenAnswer(invocation -> {
					Payment payment = readyPayment(invocation.getArgument(0));
					payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
					return Optional.of(payment);
				});
		when(paymentRepositoryPort.findByPaymentUuid(any())).thenAnswer(invocation -> {
			Payment payment = readyPayment(invocation.getArgument(0));
			payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
			return Optional.of(payment);
		});
		doThrow(new BusinessException(ErrorCode.PURCHASE_SERVICE_UNAVAILABLE))
				.when(tradePaymentBoundPort)
				.bindPayment(any(), any(), any(), any(), any());
		if (expectCleanup) {
			when(stripeCheckoutPort.expireCheckoutSession("cs_test_1"))
					.thenReturn(Optional.of(new CheckoutSessionResult("cs_test_1", null, "expired", null)));
		}

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(errorCode);

		if (expectCleanup) {
			verify(stripeCheckoutPort).expireCheckoutSession("cs_test_1");
		} else {
			verify(stripeCheckoutPort, never()).expireCheckoutSession(any());
		}
	}

	private void stubNewPaymentReadyForBound() {
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE)).thenReturn(List.of());
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenReturn(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "open", null));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(any()))
				.thenAnswer(invocation -> Optional.of(readyPayment(invocation.getArgument(0))));
		when(paymentRepositoryPort.findByPaymentUuid(any())).thenAnswer(invocation -> {
			Payment payment = readyPayment(invocation.getArgument(0));
			payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
			return Optional.of(payment);
		});
	}

	private static TradeSnapshot payableTrade() {
		return payableTrade(null);
	}

	private static TradeSnapshot payableTrade(UUID paymentUuid) {
		return new TradeSnapshot(
				TRADE,
				BUYER,
				PRODUCT,
				"Nike Dunk Low",
				new BigDecimal("120.00"),
				new BigDecimal("5.00"),
				"AWAITING_PAYMENT",
				"PENDING",
				null,
				paymentUuid);
	}

	private static TradeSnapshot canceledTrade() {
		return new TradeSnapshot(
				TRADE,
				BUYER,
				PRODUCT,
				"Nike Dunk Low",
				new BigDecimal("120.00"),
				new BigDecimal("5.00"),
				"CANCELED",
				"CANCELED",
				null,
				null);
	}

	private static Payment canceledPayment(UUID paymentUuid, String idempotencyKey, String sessionId) {
		return Payment.restore(
				paymentUuid,
				TRADE,
				BUYER,
				PRODUCT,
				Money.of(new BigDecimal("125.00"), CurrencyCode.USD),
				PaymentMethod.CARD,
				PaymentProvider.STRIPE,
				"Nike Dunk Low",
				"PAYMENT",
				"2026-01",
				Instant.parse("2026-01-01T00:00:00Z"),
				idempotencyKey,
				PaymentStatus.CANCELED,
				sessionId,
				null,
				null,
				null,
				null,
				Instant.parse("2026-01-01T01:00:00Z"),
				null,
				null);
	}

	private static Payment failedPayment(UUID paymentUuid, String idempotencyKey) {
		return Payment.restore(
				paymentUuid,
				TRADE,
				BUYER,
				PRODUCT,
				Money.of(new BigDecimal("125.00"), CurrencyCode.USD),
				PaymentMethod.CARD,
				PaymentProvider.STRIPE,
				"Nike Dunk Low",
				"PAYMENT",
				"2026-01",
				Instant.parse("2026-01-01T00:00:00Z"),
				idempotencyKey,
				PaymentStatus.FAILED,
				null,
				null,
				null,
				null,
				Instant.parse("2026-01-01T01:00:00Z"),
				null,
				"parameter_invalid",
				"Invalid success_url");
	}

	private static Payment readyPayment(UUID paymentUuid) {
		return readyPayment(paymentUuid, Money.of(new BigDecimal("125.00"), CurrencyCode.USD));
	}

	private static Payment readyPayment(UUID paymentUuid, Money amount) {
		return Payment.create(
						paymentUuid,
						TRADE,
						BUYER,
						PRODUCT,
						amount,
						PaymentMethod.CARD,
						PaymentProvider.STRIPE,
						"Nike Dunk Low",
						"PAYMENT",
						"2026-01",
						Instant.parse("2026-01-01T00:00:00Z"),
						IDEMPOTENCY,
						PaymentChangeSource.USER)
				.payment();
	}

	private static Payment processingPaymentWithSession() {
		return processingPaymentWithSession(IDEMPOTENCY);
	}

	private static Payment processingPaymentWithSession(String idempotencyKey) {
		Payment payment = Payment.create(
						UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"),
						TRADE,
						BUYER,
						PRODUCT,
						Money.of(new BigDecimal("125.00"), CurrencyCode.USD),
						PaymentMethod.CARD,
						PaymentProvider.STRIPE,
						"Nike Dunk Low",
						"PAYMENT",
						"2026-01",
						Instant.parse("2026-01-01T00:00:00Z"),
						idempotencyKey,
						PaymentChangeSource.USER)
				.payment();
		payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
		return payment;
	}

	private static Payment processingPaymentWithIntentOnly() {
		return Payment.restore(
				UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd"),
				TRADE,
				BUYER,
				PRODUCT,
				Money.of(new BigDecimal("125.00"), CurrencyCode.USD),
				PaymentMethod.CARD,
				PaymentProvider.STRIPE,
				"Nike Dunk Low",
				"PAYMENT",
				"2026-01",
				Instant.parse("2026-01-01T00:00:00Z"),
				IDEMPOTENCY,
				com.spark.backend_payment.domain.model.PaymentStatus.PROCESSING,
				null,
				"pi_existing_1",
				null,
				null,
				null,
				null,
				null,
				null);
	}

}
