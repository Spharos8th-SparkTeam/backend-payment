package com.spark.backend_payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.spark.backend_payment.application.StripeRefundIdempotencyKeys;
import com.spark.backend_payment.application.port.in.RefundPaymentResult;
import com.spark.backend_payment.application.port.out.PaymentRefundRepositoryPort;
import com.spark.backend_payment.application.port.out.PaymentRepositoryPort;
import com.spark.backend_payment.application.port.out.StripeRefundPort;
import com.spark.backend_payment.application.port.out.StripeRefundPort.CreateRefundCommand;
import com.spark.backend_payment.application.port.out.StripeRefundPort.RefundResult;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.config.StripeProperties;
import com.spark.backend_payment.domain.exception.IdempotencyKeyConflictException;
import com.spark.backend_payment.domain.exception.PaymentAccessDeniedException;
import com.spark.backend_payment.domain.model.CurrencyCode;
import com.spark.backend_payment.domain.model.Money;
import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentChangeSource;
import com.spark.backend_payment.domain.model.PaymentMethod;
import com.spark.backend_payment.domain.model.PaymentProvider;
import com.spark.backend_payment.domain.model.PaymentRefund;
import com.spark.backend_payment.domain.model.PaymentStatus;
import com.spark.backend_payment.domain.model.RefundStatus;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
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
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

@ExtendWith(MockitoExtension.class)
class RefundPaymentServiceTest {

	private static final UUID PAYMENT_UUID = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
	private static final UUID REFUND_UUID = UUID.fromString("eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee");
	private static final UUID TRADE = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
	private static final UUID BUYER = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
	private static final UUID OTHER_BUYER = UUID.fromString("99999999-9999-9999-9999-999999999999");
	private static final UUID PRODUCT = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd");
	private static final String IDEMPOTENCY_KEY = "refund-idem-1";
	private static final String REASON = "단순 변심";
	private static final String PROVIDER_REFUND_ID = "re_test_1";
	private static final String INTENT_ID = "pi_test_1";
	private static final String CHARGE_ID = "ch_test_1";
	private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");
	private static final Instant CREATED_AT = Instant.parse("2026-01-01T11:00:00Z");

	@Mock
	private PaymentRepositoryPort paymentRepositoryPort;

	@Mock
	private PaymentRefundRepositoryPort paymentRefundRepositoryPort;

	@Mock
	private StripeRefundPort stripeRefundPort;

	@Mock
	private StripeProperties stripeProperties;

	@Mock
	private TransactionTemplate transactionTemplate;

	@Mock
	private PaymentEventOutboxRecorder paymentEventOutboxRecorder;

	private RefundPaymentService service;

	@BeforeEach
	void setUp() {
		Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
		service = new RefundPaymentService(
				paymentRepositoryPort,
				paymentRefundRepositoryPort,
				stripeRefundPort,
				stripeProperties,
				transactionTemplate,
				paymentEventOutboxRecorder,
				clock);
		org.mockito.Mockito.lenient()
				.doAnswer(invocation -> {
					Consumer<TransactionStatus> callback = invocation.getArgument(0);
					callback.accept(null);
					return null;
				})
				.when(transactionTemplate)
				.executeWithoutResult(any());
		org.mockito.Mockito.lenient()
				.when(transactionTemplate.execute(any()))
				.thenAnswer(invocation -> {
					TransactionCallback<?> callback = invocation.getArgument(0);
					return callback.doInTransaction(null);
				});
		org.mockito.Mockito.lenient().when(stripeProperties.getEnvironment()).thenReturn("local");
	}

	@Test
	@DisplayName("SUCCEEDED 결제 환불 성공 시 Payment를 REFUNDED로 바꾼다")
	void refundsSucceededPayment() {
		Payment payment = succeededPayment();
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(payment), Optional.of(refundedPayment(payment)));
		when(paymentRefundRepositoryPort.findByIdempotencyKey(IDEMPOTENCY_KEY))
				.thenReturn(Optional.empty());
		when(paymentRefundRepositoryPort.findByPaymentUuid(PAYMENT_UUID)).thenReturn(List.of());
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(PAYMENT_UUID))
				.thenAnswer(invocation -> Optional.of(copySucceeded(payment)));
		when(stripeRefundPort.createRefund(any()))
				.thenReturn(succeededStripeResult());
		when(paymentRefundRepositoryPort.findByRefundUuidForUpdate(any()))
				.thenAnswer(invocation -> Optional.of(readyRefund(invocation.getArgument(0))));
		when(paymentRefundRepositoryPort.findByRefundUuid(any()))
				.thenAnswer(invocation -> Optional.of(succeededRefund(invocation.getArgument(0))));

		RefundPaymentResult result =
				service.refundPayment(PAYMENT_UUID, BUYER, REASON, IDEMPOTENCY_KEY);

		assertThat(result.paymentStatus()).isEqualTo("REFUNDED");
		assertThat(result.refundStatus()).isEqualTo("SUCCEEDED");
		ArgumentCaptor<CreateRefundCommand> commandCaptor =
				ArgumentCaptor.forClass(CreateRefundCommand.class);
		verify(stripeRefundPort).createRefund(commandCaptor.capture());
		assertThat(commandCaptor.getValue().paymentIntentId()).isEqualTo(INTENT_ID);
		assertThat(commandCaptor.getValue().stripeIdempotencyKey())
				.isEqualTo(StripeRefundIdempotencyKeys.forRefund(commandCaptor.getValue().refundUuid()))
				.isNotEqualTo(IDEMPOTENCY_KEY);
		verify(paymentRepositoryPort).update(any(Payment.class), any());
		verify(paymentEventOutboxRecorder).recordPaymentRefunded(any(Payment.class), any());
	}

	@Test
	@DisplayName("READY 환불 재시도는 동일 refundUuid 기반 Stripe 멱등 키를 재사용한다")
	void retriesReadyRefundWithSameStripeIdempotencyKey() {
		Payment payment = succeededPayment();
		PaymentRefund ready = readyRefund(REFUND_UUID);
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(
						Optional.of(payment),
						Optional.of(payment),
						Optional.of(refundedPayment(payment)));
		when(paymentRefundRepositoryPort.findByIdempotencyKey(IDEMPOTENCY_KEY))
				.thenReturn(Optional.of(ready));
		when(stripeRefundPort.createRefund(any())).thenReturn(succeededStripeResult());
		when(paymentRefundRepositoryPort.findByRefundUuidForUpdate(REFUND_UUID))
				.thenReturn(Optional.of(readyRefund(REFUND_UUID)));
		when(paymentRefundRepositoryPort.findByRefundUuid(REFUND_UUID))
				.thenReturn(Optional.of(succeededRefund(REFUND_UUID)));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(PAYMENT_UUID))
				.thenAnswer(invocation -> Optional.of(copySucceeded(payment)));

		RefundPaymentResult result =
				service.refundPayment(PAYMENT_UUID, BUYER, REASON, IDEMPOTENCY_KEY);

		assertThat(result.refundStatus()).isEqualTo("SUCCEEDED");
		ArgumentCaptor<CreateRefundCommand> commandCaptor =
				ArgumentCaptor.forClass(CreateRefundCommand.class);
		verify(stripeRefundPort).createRefund(commandCaptor.capture());
		assertThat(commandCaptor.getValue().stripeIdempotencyKey())
				.isEqualTo(StripeRefundIdempotencyKeys.forRefund(REFUND_UUID));
		assertThat(commandCaptor.getValue().stripeIdempotencyKey()).isNotEqualTo(IDEMPOTENCY_KEY);
	}

	@Test
	@DisplayName("Stripe pending 응답은 refundStatus=PROCESSING 과 Payment SUCCEEDED를 유지한다")
	void pendingStripeResultKeepsPaymentSucceeded() {
		Payment payment = succeededPayment();
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID)).thenReturn(Optional.of(payment));
		when(paymentRefundRepositoryPort.findByIdempotencyKey(IDEMPOTENCY_KEY))
				.thenReturn(Optional.empty());
		when(paymentRefundRepositoryPort.findByPaymentUuid(PAYMENT_UUID)).thenReturn(List.of());
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(PAYMENT_UUID))
				.thenReturn(Optional.of(copySucceeded(payment)));
		when(stripeRefundPort.createRefund(any()))
				.thenReturn(pendingStripeResult());
		when(paymentRefundRepositoryPort.findByRefundUuidForUpdate(any()))
				.thenAnswer(invocation -> Optional.of(readyRefund(invocation.getArgument(0))));
		when(paymentRefundRepositoryPort.findByRefundUuid(any()))
				.thenAnswer(invocation -> Optional.of(processingRefund(invocation.getArgument(0))));

		RefundPaymentResult result =
				service.refundPayment(PAYMENT_UUID, BUYER, REASON, IDEMPOTENCY_KEY);

		assertThat(result.paymentStatus()).isEqualTo("SUCCEEDED");
		assertThat(result.refundStatus()).isEqualTo("PROCESSING");
		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("동일 멱등 키 재요청은 기존 SUCCEEDED 결과를 반환한다")
	void reusesSucceededRefundByIdempotencyKey() {
		Payment payment = refundedPayment(succeededPayment());
		PaymentRefund existing = succeededRefund(REFUND_UUID);
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID)).thenReturn(Optional.of(payment));
		when(paymentRefundRepositoryPort.findByIdempotencyKey(IDEMPOTENCY_KEY))
				.thenReturn(Optional.of(existing));

		RefundPaymentResult result =
				service.refundPayment(PAYMENT_UUID, BUYER, REASON, IDEMPOTENCY_KEY);

		assertThat(result.refundUuid()).isEqualTo(REFUND_UUID);
		assertThat(result.refundStatus()).isEqualTo("SUCCEEDED");
		assertThat(result.paymentStatus()).isEqualTo("REFUNDED");
		verify(stripeRefundPort, never()).createRefund(any());
	}

	@Test
	@DisplayName("동일 멱등 키에 다른 reason이면 IDEMPOTENCY_KEY_CONFLICT 이다")
	void rejectsIdempotencyKeyConflictOnReason() {
		Payment payment = succeededPayment();
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID)).thenReturn(Optional.of(payment));
		when(paymentRefundRepositoryPort.findByIdempotencyKey(IDEMPOTENCY_KEY))
				.thenReturn(Optional.of(succeededRefund(REFUND_UUID)));

		assertThatThrownBy(
						() -> service.refundPayment(PAYMENT_UUID, BUYER, "다른 사유", IDEMPOTENCY_KEY))
				.isInstanceOf(IdempotencyKeyConflictException.class);
		verify(stripeRefundPort, never()).createRefund(any());
	}

	@Test
	@DisplayName("활성 환불이 있으면 다른 멱등 키 신규 환불을 거절한다")
	void rejectsDuplicateRefundWithDifferentKey() {
		Payment payment = succeededPayment();
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID)).thenReturn(Optional.of(payment));
		when(paymentRefundRepositoryPort.findByIdempotencyKey("other-key"))
				.thenReturn(Optional.empty());
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(PAYMENT_UUID))
				.thenReturn(Optional.of(copySucceeded(payment)));
		when(paymentRefundRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(List.of(processingRefund(REFUND_UUID)));

		assertThatThrownBy(() -> service.refundPayment(PAYMENT_UUID, BUYER, REASON, "other-key"))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.INVALID_PAYMENT_STATE);
	}

	@Test
	@DisplayName("FAILED 환불만 확정된 경우 신규 환불을 허용한다")
	void allowsNewRefundAfterFailed() {
		Payment payment = succeededPayment();
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(payment), Optional.of(refundedPayment(payment)));
		when(paymentRefundRepositoryPort.findByIdempotencyKey(IDEMPOTENCY_KEY))
				.thenReturn(Optional.empty());
		when(paymentRefundRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(List.of(failedRefund()));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(PAYMENT_UUID))
				.thenAnswer(invocation -> Optional.of(copySucceeded(payment)));
		when(stripeRefundPort.createRefund(any())).thenReturn(succeededStripeResult());
		when(paymentRefundRepositoryPort.findByRefundUuidForUpdate(any()))
				.thenAnswer(invocation -> Optional.of(readyRefund(invocation.getArgument(0))));
		when(paymentRefundRepositoryPort.findByRefundUuid(any()))
				.thenAnswer(invocation -> Optional.of(succeededRefund(invocation.getArgument(0))));

		RefundPaymentResult result =
				service.refundPayment(PAYMENT_UUID, BUYER, REASON, IDEMPOTENCY_KEY);

		assertThat(result.refundStatus()).isEqualTo("SUCCEEDED");
		verify(stripeRefundPort).createRefund(any());
	}

	@Test
	@DisplayName("READY 환불의 Stripe 멱등 키 보존 기간 경과 시 재요청하지 않는다")
	void rejectsReadyRefundRecreateAfterIdempotencyRetention() {
		Payment payment = succeededPayment();
		PaymentRefund ready = PaymentRefund.restore(
				REFUND_UUID,
				PAYMENT_UUID,
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				REASON,
				IDEMPOTENCY_KEY,
				RefundStatus.READY,
				null,
				null,
				null,
				NOW.minus(RefundPaymentService.STRIPE_IDEMPOTENCY_RETENTION).minusSeconds(1));
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID)).thenReturn(Optional.of(payment));
		when(paymentRefundRepositoryPort.findByIdempotencyKey(IDEMPOTENCY_KEY))
				.thenReturn(Optional.of(ready));

		assertThatThrownBy(
						() -> service.refundPayment(PAYMENT_UUID, BUYER, REASON, IDEMPOTENCY_KEY))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.INVALID_PAYMENT_STATE);
		verify(stripeRefundPort, never()).createRefund(any());
	}

	@Test
	@DisplayName("구매자가 아니면 접근을 거부한다")
	void rejectsNonBuyer() {
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(succeededPayment()));

		assertThatThrownBy(
						() -> service.refundPayment(PAYMENT_UUID, OTHER_BUYER, REASON, IDEMPOTENCY_KEY))
				.isInstanceOf(PaymentAccessDeniedException.class);
	}

	@Test
	@DisplayName("SUCCEEDED가 아닌 결제는 환불을 거절한다")
	void rejectsNonSucceededPayment() {
		Payment processing = processingPayment();
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID)).thenReturn(Optional.of(processing));
		when(paymentRefundRepositoryPort.findByIdempotencyKey(IDEMPOTENCY_KEY))
				.thenReturn(Optional.empty());
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(PAYMENT_UUID))
				.thenReturn(Optional.of(processingPayment()));

		assertThatThrownBy(
						() -> service.refundPayment(PAYMENT_UUID, BUYER, REASON, IDEMPOTENCY_KEY))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.INVALID_PAYMENT_STATE);
	}

	@Test
	@DisplayName("잠금 이후 동일 키 race는 요청 일치 검증 후 기존 환불을 재사용한다")
	void reusesRacedExistingRefundAfterLock() {
		Payment payment = succeededPayment();
		PaymentRefund existing = processingRefund(REFUND_UUID);
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID)).thenReturn(Optional.of(payment));
		when(paymentRefundRepositoryPort.findByIdempotencyKey(IDEMPOTENCY_KEY))
				.thenReturn(Optional.empty(), Optional.of(existing));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(PAYMENT_UUID))
				.thenReturn(Optional.of(copySucceeded(payment)));

		RefundPaymentResult result =
				service.refundPayment(PAYMENT_UUID, BUYER, REASON, IDEMPOTENCY_KEY);

		assertThat(result.refundUuid()).isEqualTo(REFUND_UUID);
		assertThat(result.refundStatus()).isEqualTo("PROCESSING");
		verify(stripeRefundPort, never()).createRefund(any());
		verify(paymentRefundRepositoryPort, never()).insert(any());
	}

	@Test
	@DisplayName("UNIQUE 충돌 이후 다른 paymentUuid면 멱등 키 충돌로 거절한다")
	void rejectsAfterUniqueConflictWhenPaymentUuidDiffers() {
		Payment payment = succeededPayment();
		UUID otherPayment = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
		PaymentRefund other = PaymentRefund.restore(
				REFUND_UUID,
				otherPayment,
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				REASON,
				IDEMPOTENCY_KEY,
				RefundStatus.PROCESSING,
				PROVIDER_REFUND_ID,
				null,
				null,
				CREATED_AT);
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID)).thenReturn(Optional.of(payment));
		when(paymentRefundRepositoryPort.findByIdempotencyKey(IDEMPOTENCY_KEY))
				.thenReturn(Optional.empty())
				.thenReturn(Optional.empty())
				.thenReturn(Optional.of(other));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(PAYMENT_UUID))
				.thenReturn(Optional.of(copySucceeded(payment)));
		when(paymentRefundRepositoryPort.findByPaymentUuid(PAYMENT_UUID)).thenReturn(List.of());
		org.mockito.Mockito.doThrow(new IdempotencyKeyConflictException("duplicate"))
				.when(paymentRefundRepositoryPort)
				.insert(any());

		assertThatThrownBy(
						() -> service.refundPayment(PAYMENT_UUID, BUYER, REASON, IDEMPOTENCY_KEY))
				.isInstanceOf(IdempotencyKeyConflictException.class);
		verify(stripeRefundPort, never()).createRefund(any());
	}

	@Test
	@DisplayName("분쟁 실패 환불이 있으면 신규 환불을 거절한다")
	void rejectsNewRefundWhenDisputeFailureExists() {
		Payment payment = succeededPayment();
		PaymentRefund disputed = PaymentRefund.restore(
				UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff"),
				PAYMENT_UUID,
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				REASON,
				"old-disputed-key",
				RefundStatus.FAILED,
				"re_old",
				"charge_for_pending_refund_disputed",
				null,
				CREATED_AT);
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID)).thenReturn(Optional.of(payment));
		when(paymentRefundRepositoryPort.findByIdempotencyKey(IDEMPOTENCY_KEY))
				.thenReturn(Optional.empty());
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(PAYMENT_UUID))
				.thenReturn(Optional.of(copySucceeded(payment)));
		when(paymentRefundRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(List.of(disputed));

		assertThatThrownBy(
						() -> service.refundPayment(PAYMENT_UUID, BUYER, REASON, IDEMPOTENCY_KEY))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.INVALID_PAYMENT_STATE);
		verify(stripeRefundPort, never()).createRefund(any());
	}

	private static Payment processingPayment() {
		Payment payment = Payment.create(
						PAYMENT_UUID,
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
						"pay-idem-1",
						PaymentChangeSource.USER)
				.payment();
		payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
		return payment;
	}

	private static Payment succeededPayment() {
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

	private static Payment refundedPayment(Payment source) {
		Payment payment = copySucceeded(source);
		payment.refund(
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				"사용자 결제 환불",
				PaymentChangeSource.USER);
		return payment;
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

	private static PaymentRefund readyRefund(UUID refundUuid) {
		return PaymentRefund.restore(
				refundUuid,
				PAYMENT_UUID,
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				REASON,
				IDEMPOTENCY_KEY,
				RefundStatus.READY,
				null,
				null,
				null,
				CREATED_AT);
	}

	private static PaymentRefund processingRefund(UUID refundUuid) {
		return PaymentRefund.restore(
				refundUuid,
				PAYMENT_UUID,
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				REASON,
				IDEMPOTENCY_KEY,
				RefundStatus.PROCESSING,
				PROVIDER_REFUND_ID,
				null,
				null,
				CREATED_AT);
	}

	private static PaymentRefund succeededRefund(UUID refundUuid) {
		return PaymentRefund.restore(
				refundUuid,
				PAYMENT_UUID,
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				REASON,
				IDEMPOTENCY_KEY,
				RefundStatus.SUCCEEDED,
				PROVIDER_REFUND_ID,
				null,
				NOW,
				CREATED_AT);
	}

	private static PaymentRefund failedRefund() {
		return PaymentRefund.restore(
				UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff"),
				PAYMENT_UUID,
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				REASON,
				"old-failed-key",
				RefundStatus.FAILED,
				"re_old",
				"failed",
				NOW,
				CREATED_AT);
	}

	private static RefundResult succeededStripeResult() {
		return new RefundResult(
				PROVIDER_REFUND_ID,
				"succeeded",
				new BigDecimal("25.00"),
				"usd",
				null,
				INTENT_ID,
				CHARGE_ID,
				PAYMENT_UUID.toString(),
				REFUND_UUID.toString(),
				"local");
	}

	private static RefundResult pendingStripeResult() {
		return new RefundResult(
				PROVIDER_REFUND_ID,
				"pending",
				new BigDecimal("25.00"),
				"usd",
				null,
				INTENT_ID,
				CHARGE_ID,
				PAYMENT_UUID.toString(),
				REFUND_UUID.toString(),
				"local");
	}
}
