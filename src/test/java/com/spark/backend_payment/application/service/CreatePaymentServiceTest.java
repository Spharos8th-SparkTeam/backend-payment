package com.spark.backend_payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.spark.backend_payment.application.port.in.CreatePaymentResult;
import com.spark.backend_payment.application.port.in.CreatePaymentUseCase.CreatePaymentCommand;
import com.spark.backend_payment.application.port.out.PaymentRepositoryPort;
import com.spark.backend_payment.application.port.out.StripeCheckoutPort;
import com.spark.backend_payment.application.port.out.StripeCheckoutPort.CheckoutSessionResult;
import com.spark.backend_payment.application.port.out.StripeCheckoutPort.CreateCheckoutSessionCommand;
import com.spark.backend_payment.application.port.out.TradeQueryPort;
import com.spark.backend_payment.application.port.out.TradeQueryPort.TradeSnapshot;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.domain.exception.ActivePaymentExistsException;
import com.spark.backend_payment.domain.exception.IdempotencyKeyConflictException;
import com.spark.backend_payment.domain.model.CurrencyCode;
import com.spark.backend_payment.domain.model.Money;
import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentChangeSource;
import com.spark.backend_payment.domain.model.PaymentMethod;
import com.spark.backend_payment.domain.model.PaymentProvider;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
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
class CreatePaymentServiceTest {

	private static final UUID BUYER = UUID.fromString("11111111-1111-1111-1111-111111111111");
	private static final UUID TRADE = UUID.fromString("22222222-2222-2222-2222-222222222222");
	private static final UUID PRODUCT = UUID.fromString("33333333-3333-3333-3333-333333333333");
	private static final String IDEMPOTENCY = "idem-create-1";
	private static final String INTERNAL_TOKEN = "internal-token";

	@Mock
	private PaymentRepositoryPort paymentRepositoryPort;

	@Mock
	private TradeQueryPort tradeQueryPort;

	@Mock
	private StripeCheckoutPort stripeCheckoutPort;

	@Mock
	private TransactionTemplate transactionTemplate;

	private CreatePaymentService service;

	@BeforeEach
	void setUp() {
		service = new CreatePaymentService(
				paymentRepositoryPort, tradeQueryPort, stripeCheckoutPort, transactionTemplate);
		lenient()
				.doAnswer(invocation -> {
					Consumer<TransactionStatus> callback = invocation.getArgument(0);
					callback.accept(null);
					return null;
				})
				.when(transactionTemplate)
				.executeWithoutResult(any());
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
				.startsWith("checkout-session:");
	}

	@Test
	@DisplayName("동일 멱등키 재요청은 기존 open Session의 checkoutUrl을 재사용한다")
	void reusesOpenSessionForSameIdempotencyKey() {
		Payment existing = processingPaymentWithSession();
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(existing));
		when(stripeCheckoutPort.retrieveCheckoutSession("cs_test_1"))
				.thenReturn(Optional.of(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "open", null)));
		when(paymentRepositoryPort.findByPaymentUuid(existing.getPaymentUuid()))
				.thenReturn(Optional.of(existing));

		CreatePaymentResult result = service.createPayment(command());

		assertThat(result.reused()).isTrue();
		assertThat(result.checkoutUrl()).contains("cs_test_1");
		verify(tradeQueryPort, never()).findPayableTrade(any(), any(), any());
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
						null)));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.FORBIDDEN);
	}

	@Test
	@DisplayName("활성 결제가 있으면 신규 생성을 거절한다")
	void blocksActivePayment() {
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.empty());
		when(tradeQueryPort.findPayableTrade(TRADE, BUYER, INTERNAL_TOKEN))
				.thenReturn(Optional.of(payableTrade()));
		when(paymentRepositoryPort.findByTradeUuid(TRADE))
				.thenReturn(List.of(processingPaymentWithSession()));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(ActivePaymentExistsException.class);
	}

	@Test
	@DisplayName("Stripe API 실패는 BAD_GATEWAY로 전파한다")
	void stripeFailure() {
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
	}

	@Test
	@DisplayName("만료된 Session 재요청은 CHECKOUT_SESSION_UNAVAILABLE이다")
	void expiredSession() {
		Payment existing = processingPaymentWithSession();
		when(paymentRepositoryPort.findByIdempotencyKey(IDEMPOTENCY)).thenReturn(Optional.of(existing));
		when(stripeCheckoutPort.retrieveCheckoutSession("cs_test_1"))
				.thenReturn(Optional.of(new CheckoutSessionResult(
						"cs_test_1", "https://checkout.stripe.com/c/pay/cs_test_1", "expired", null)));

		assertThatThrownBy(() -> service.createPayment(command()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.CHECKOUT_SESSION_UNAVAILABLE);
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

	private static TradeSnapshot payableTrade() {
		return new TradeSnapshot(
				TRADE,
				BUYER,
				PRODUCT,
				"Nike Dunk Low",
				new BigDecimal("120.00"),
				new BigDecimal("5.00"),
				"AWAITING_PAYMENT",
				"PENDING",
				null);
	}

	private static Payment readyPayment(UUID paymentUuid) {
		return Payment.create(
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
						IDEMPOTENCY,
						PaymentChangeSource.USER)
				.payment();
	}

	private static Payment processingPaymentWithSession() {
		Payment payment = readyPayment(UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"));
		payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
		return payment;
	}

}
