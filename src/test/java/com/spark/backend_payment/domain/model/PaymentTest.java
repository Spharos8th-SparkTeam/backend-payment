package com.spark.backend_payment.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.spark.backend_payment.domain.exception.IdempotencyKeyConflictException;
import com.spark.backend_payment.domain.exception.InvalidPaymentStateTransitionException;
import com.spark.backend_payment.domain.exception.InvalidPaymentValueException;
import com.spark.backend_payment.domain.exception.PaymentAccessDeniedException;
import com.spark.backend_payment.domain.exception.PaymentAmountMismatchException;
import com.spark.backend_payment.domain.exception.RefundNotAllowedException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class PaymentTest {

	private static final UUID PAYMENT_UUID = UUID.randomUUID();
	private static final UUID TRADE_UUID = UUID.randomUUID();
	private static final UUID BUYER_UUID = UUID.randomUUID();
	private static final UUID PRODUCT_UUID = UUID.randomUUID();
	private static final Money AMOUNT = usd("25.00");
	private static final String IDEMPOTENCY_KEY = "idem-key-1";
	private static final String INTENT_ID = "pi_test_1";
	private static final String CHARGE_ID = "ch_test_1";
	private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

	private static Money usd(String amount) {
		return Money.of(new BigDecimal(amount), CurrencyCode.USD);
	}

	private static Payment.Creation createWith(
			UUID tradeUuid, String productName, String termsCode, String idempotencyKey) {
		return Payment.create(
				PAYMENT_UUID,
				tradeUuid,
				BUYER_UUID,
				PRODUCT_UUID,
				AMOUNT,
				PaymentMethod.CARD,
				PaymentProvider.STRIPE,
				productName,
				termsCode,
				"v1",
				NOW,
				idempotencyKey,
				PaymentChangeSource.USER);
	}

	private static Optional<PaymentStatusChange> succeedWith(
			Payment payment, String chargeId, BigDecimal providerAmount, String currency) {
		return payment.succeed(
				chargeId, providerAmount, currency, PaymentChangeSource.WEBHOOK, NOW);
	}

	private static Payment newPayment() {
		return createWith(TRADE_UUID, "상품", "PURCHASE_TERMS", IDEMPOTENCY_KEY).payment();
	}

	private static Payment paymentIn(PaymentStatus target) {
		Payment payment = newPayment();
		switch (target) {
			case READY -> {}
			case PROCESSING -> payment.markProcessing(INTENT_ID, PaymentChangeSource.SYSTEM);
			case SUCCEEDED -> {
				payment.markProcessing(INTENT_ID, PaymentChangeSource.SYSTEM);
				payment.succeed(CHARGE_ID, AMOUNT.getAmount(), "USD", PaymentChangeSource.WEBHOOK, NOW);
			}
			case FAILED -> payment.fail("card_declined", "카드 거절", PaymentChangeSource.WEBHOOK, NOW);
			case CANCELED -> payment.cancel("사용자 취소", PaymentChangeSource.USER, NOW);
			case REFUNDED -> {
				payment.markProcessing(INTENT_ID, PaymentChangeSource.SYSTEM);
				payment.succeed(CHARGE_ID, AMOUNT.getAmount(), "USD", PaymentChangeSource.WEBHOOK, NOW);
				payment.refund(AMOUNT, "단순 변심", PaymentChangeSource.ADMIN);
			}
		}
		return payment;
	}

	@Test
	@DisplayName("결제를 생성하면 READY 상태이고 최초 이력(null -> READY)을 함께 반환한다")
	void createsReadyPaymentWithInitialStatusChange() {
		Payment.Creation creation = createWith(TRADE_UUID, "상품", "PURCHASE_TERMS", IDEMPOTENCY_KEY);
		Payment payment = creation.payment();

		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.READY);
		assertThat(payment.getPaymentUuid()).isEqualTo(PAYMENT_UUID);
		assertThat(payment.getAmount()).isEqualTo(AMOUNT);
		assertThat(payment.getProviderIntentId()).isNull();
		assertThat(payment.getProviderChargeId()).isNull();
		assertThat(creation.statusChange())
				.isEqualTo(
						new PaymentStatusChange(
								null, PaymentStatus.READY, PaymentChangeSource.USER, null));
	}

	@Test
	@DisplayName("필수 값이 없거나 길이 제한을 넘으면 생성을 거절한다")
	void rejectsInvalidCreationValues() {
		assertThatThrownBy(() -> createWith(null, "상품", "PURCHASE_TERMS", IDEMPOTENCY_KEY))
				.isInstanceOf(InvalidPaymentValueException.class);
		assertThatThrownBy(() -> createWith(TRADE_UUID, " ", "PURCHASE_TERMS", IDEMPOTENCY_KEY))
				.isInstanceOf(InvalidPaymentValueException.class);
		assertThatThrownBy(
						() -> createWith(TRADE_UUID, "a".repeat(101), "PURCHASE_TERMS", IDEMPOTENCY_KEY))
				.isInstanceOf(InvalidPaymentValueException.class);
		assertThatThrownBy(() -> createWith(TRADE_UUID, "상품", "a".repeat(41), IDEMPOTENCY_KEY))
				.isInstanceOf(InvalidPaymentValueException.class);
		assertThatThrownBy(() -> createWith(TRADE_UUID, "상품", "PURCHASE_TERMS", "a".repeat(121)))
				.isInstanceOf(InvalidPaymentValueException.class);
	}

	@Test
	@DisplayName("상품명 길이는 UTF-16 길이가 아닌 코드포인트 수로 100자까지 허용한다")
	void acceptsProductNameUpTo100CodePoints() {
		// 보조 평면 문자(U+1F600)는 UTF-16으로 2칸
		String supplementary = "\uD83D\uDE00";
		String onlySupplementary = supplementary.repeat(100);
		String mixed = "가".repeat(50) + supplementary.repeat(50);

		assertThat(onlySupplementary.length()).isEqualTo(200);
		assertThat(createWith(TRADE_UUID, onlySupplementary, "PURCHASE_TERMS", IDEMPOTENCY_KEY)
						.payment()
						.getProductNameSnapshot())
				.isEqualTo(onlySupplementary);
		assertThat(createWith(TRADE_UUID, mixed, "PURCHASE_TERMS", IDEMPOTENCY_KEY)
						.payment()
						.getProductNameSnapshot())
				.isEqualTo(mixed);
	}

	@Test
	@DisplayName("보조 평면 문자를 포함해 상품명이 101자이면 거절한다")
	void rejectsProductNameOver100CodePoints() {
		String supplementary = "\uD83D\uDE00";
		String onlySupplementary = supplementary.repeat(101);
		String mixed = "a".repeat(51) + supplementary.repeat(50);

		assertThatThrownBy(
						() -> createWith(TRADE_UUID, onlySupplementary, "PURCHASE_TERMS", IDEMPOTENCY_KEY))
				.isInstanceOf(InvalidPaymentValueException.class);
		assertThatThrownBy(() -> createWith(TRADE_UUID, mixed, "PURCHASE_TERMS", IDEMPOTENCY_KEY))
				.isInstanceOf(InvalidPaymentValueException.class);
	}

	@Test
	@DisplayName("READY에서 PROCESSING으로 전이하며 PG 결제 의도를 연결한다")
	void marksProcessingFromReady() {
		Payment payment = newPayment();

		Optional<PaymentStatusChange> change =
				payment.markProcessing(INTENT_ID, PaymentChangeSource.SYSTEM);

		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
		assertThat(payment.getProviderIntentId()).isEqualTo(INTENT_ID);
		assertThat(change)
				.contains(
						new PaymentStatusChange(
								PaymentStatus.READY,
								PaymentStatus.PROCESSING,
								PaymentChangeSource.SYSTEM,
								null));
	}

	@Test
	@DisplayName("Checkout Session 연결 시 READY에서 PROCESSING으로 전이하고 Intent ID는 null이다")
	void attachesCheckoutSessionFromReady() {
		Payment payment = newPayment();

		Optional<PaymentStatusChange> change =
				payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);

		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
		assertThat(payment.getProviderSessionId()).isEqualTo("cs_test_1");
		assertThat(payment.getProviderIntentId()).isNull();
		assertThat(change)
				.contains(
						new PaymentStatusChange(
								PaymentStatus.READY,
								PaymentStatus.PROCESSING,
								PaymentChangeSource.SYSTEM,
								null));
	}

	@Test
	@DisplayName("같은 Checkout Session 재전달은 이력 없이 무시한다")
	void ignoresDuplicateAttachCheckoutSession() {
		Payment payment = newPayment();
		payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);

		Optional<PaymentStatusChange> change =
				payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);

		assertThat(change).isEmpty();
		assertThat(payment.getProviderSessionId()).isEqualTo("cs_test_1");
	}

	@Test
	@DisplayName("PROCESSING 결제에 PaymentIntent ID를 상태 전이 없이 연결한다")
	void attachesProviderIntentIdWhileProcessing() {
		Payment payment = newPayment();
		payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);

		payment.attachProviderIntentId(INTENT_ID);

		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
		assertThat(payment.getProviderIntentId()).isEqualTo(INTENT_ID);
	}

	@Test
	@DisplayName("같은 PaymentIntent ID 재연결은 무시한다")
	void ignoresDuplicateAttachProviderIntentId() {
		Payment payment = newPayment();
		payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
		payment.attachProviderIntentId(INTENT_ID);

		payment.attachProviderIntentId(INTENT_ID);

		assertThat(payment.getProviderIntentId()).isEqualTo(INTENT_ID);
	}

	@Test
	@DisplayName("이미 연결된 PaymentIntent ID를 다른 값으로 덮어쓰지 않는다")
	void rejectsDifferentAttachProviderIntentId() {
		Payment payment = newPayment();
		payment.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
		payment.attachProviderIntentId(INTENT_ID);

		assertThatThrownBy(() -> payment.attachProviderIntentId("pi_other"))
				.isInstanceOf(InvalidPaymentStateTransitionException.class);
	}

	@Test
	@DisplayName("READY 상태에서는 PaymentIntent ID를 새로 연결할 수 없다")
	void rejectsAttachProviderIntentIdFromReady() {
		Payment payment = newPayment();

		assertThatThrownBy(() -> payment.attachProviderIntentId(INTENT_ID))
				.isInstanceOf(InvalidPaymentStateTransitionException.class);
	}

	@Test
	@DisplayName("READY이고 Session/Intent가 없을 때만 Checkout Session 생성이 가능하다")
	void canCreateCheckoutSessionOnlyWhenReadyWithoutIds() {
		Payment ready = newPayment();
		assertThat(ready.canCreateCheckoutSession()).isTrue();

		ready.attachCheckoutSession("cs_test_1", PaymentChangeSource.SYSTEM);
		assertThat(ready.canCreateCheckoutSession()).isFalse();

		Payment intentOnly = Payment.restore(
				PAYMENT_UUID,
				TRADE_UUID,
				BUYER_UUID,
				PRODUCT_UUID,
				AMOUNT,
				PaymentMethod.CARD,
				PaymentProvider.STRIPE,
				"상품",
				"PURCHASE_TERMS",
				"v1",
				Instant.parse("2026-01-01T00:00:00Z"),
				"idem-1",
				PaymentStatus.PROCESSING,
				null,
				INTENT_ID,
				null,
				null,
				null,
				null,
				null,
				null);
		assertThat(intentOnly.canCreateCheckoutSession()).isFalse();
	}

	@Test
	@DisplayName("같은 PG 결제 의도로 다시 PROCESSING 처리하면 이력 없이 무시한다")
	void ignoresDuplicateMarkProcessing() {
		Payment payment = paymentIn(PaymentStatus.PROCESSING);

		Optional<PaymentStatusChange> change =
				payment.markProcessing(INTENT_ID, PaymentChangeSource.SYSTEM);

		assertThat(change).isEmpty();
		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
	}

	@Test
	@DisplayName("승인 이후 같은 PG 결제 의도가 재전달되면 이력 없이 무시하고 SUCCEEDED와 최초 승인 시각을 유지한다")
	void ignoresDuplicateMarkProcessingAfterSuccess() {
		Payment payment = paymentIn(PaymentStatus.SUCCEEDED);

		Optional<PaymentStatusChange> change =
				payment.markProcessing(INTENT_ID, PaymentChangeSource.SYSTEM);

		assertThat(change).isEmpty();
		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
		assertThat(payment.getApprovedAt()).isEqualTo(NOW);
		assertThat(payment.getProviderIntentId()).isEqualTo(INTENT_ID);
		assertThat(payment.getProviderChargeId()).isEqualTo(CHARGE_ID);
	}

	@Test
	@DisplayName("환불 이후 같은 PG 결제 의도가 재전달되면 이력 없이 무시하고 REFUNDED를 유지한다")
	void ignoresDuplicateMarkProcessingAfterRefund() {
		Payment payment = paymentIn(PaymentStatus.REFUNDED);

		Optional<PaymentStatusChange> change =
				payment.markProcessing(INTENT_ID, PaymentChangeSource.SYSTEM);

		assertThat(change).isEmpty();
		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
		assertThat(payment.getApprovedAt()).isEqualTo(NOW);
	}

	@Test
	@DisplayName("의도 연결 후 실패·취소된 결제에 같은 PG 결제 의도가 재전달되면 이력 없이 무시한다")
	void ignoresDuplicateMarkProcessingAfterFailureOrCancel() {
		Payment failed = paymentIn(PaymentStatus.PROCESSING);
		failed.fail("card_declined", "카드 거절", PaymentChangeSource.WEBHOOK, NOW);
		Payment canceled = paymentIn(PaymentStatus.PROCESSING);
		canceled.cancel("사용자 취소", PaymentChangeSource.USER, NOW);

		assertThat(failed.markProcessing(INTENT_ID, PaymentChangeSource.SYSTEM)).isEmpty();
		assertThat(failed.getStatus()).isEqualTo(PaymentStatus.FAILED);
		assertThat(canceled.markProcessing(INTENT_ID, PaymentChangeSource.SYSTEM)).isEmpty();
		assertThat(canceled.getStatus()).isEqualTo(PaymentStatus.CANCELED);
	}

	@Test
	@DisplayName("승인 이후 다른 PG 결제 의도가 전달되면 상태와 연결 정보를 바꾸지 않고 거절한다")
	void rejectsMarkProcessingWithDifferentIntentAfterSuccess() {
		Payment payment = paymentIn(PaymentStatus.SUCCEEDED);

		assertThatThrownBy(() -> payment.markProcessing("pi_other", PaymentChangeSource.SYSTEM))
				.isInstanceOf(InvalidPaymentStateTransitionException.class);
		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
		assertThat(payment.getProviderIntentId()).isEqualTo(INTENT_ID);
	}

	@Test
	@DisplayName("다른 PG 결제 의도로 PROCESSING을 다시 요청하면 충돌로 거절한다")
	void rejectsMarkProcessingWithDifferentIntent() {
		Payment payment = paymentIn(PaymentStatus.PROCESSING);

		assertThatThrownBy(() -> payment.markProcessing("pi_other", PaymentChangeSource.SYSTEM))
				.isInstanceOf(InvalidPaymentStateTransitionException.class);
		assertThat(payment.getProviderIntentId()).isEqualTo(INTENT_ID);
	}

	@Test
	@DisplayName("종료된 결제는 PROCESSING으로 전이할 수 없다")
	void cannotMarkProcessingFromFailed() {
		Payment payment = paymentIn(PaymentStatus.FAILED);

		assertThatThrownBy(() -> payment.markProcessing(INTENT_ID, PaymentChangeSource.SYSTEM))
				.isInstanceOf(InvalidPaymentStateTransitionException.class);
		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
	}

	@Test
	@DisplayName("PROCESSING에서 금액이 일치하면 SUCCEEDED로 전이하고 승인 정보를 기록한다")
	void succeedsWhenAmountMatches() {
		Payment payment = paymentIn(PaymentStatus.PROCESSING);

		Optional<PaymentStatusChange> change =
				payment.succeed(CHARGE_ID, AMOUNT.getAmount(), "USD", PaymentChangeSource.WEBHOOK, NOW);

		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
		assertThat(payment.getProviderChargeId()).isEqualTo(CHARGE_ID);
		assertThat(payment.getApprovedAt()).isEqualTo(NOW);
		assertThat(change)
				.contains(
						new PaymentStatusChange(
								PaymentStatus.PROCESSING,
								PaymentStatus.SUCCEEDED,
								PaymentChangeSource.WEBHOOK,
								null));
	}

	@Test
	@DisplayName("READY에서 바로 SUCCEEDED로 전이할 수 없다")
	void cannotSucceedFromReady() {
		Payment payment = newPayment();

		assertThatThrownBy(() -> payment.succeed(CHARGE_ID, AMOUNT.getAmount(), "USD", PaymentChangeSource.WEBHOOK, NOW))
				.isInstanceOf(InvalidPaymentStateTransitionException.class);
		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.READY);
	}

	@Test
	@DisplayName("PG 금액이 다르면 상태와 승인 정보를 바꾸지 않고 거절한다")
	void rejectsSuccessWhenProviderAmountDiffers() {
		Payment payment = paymentIn(PaymentStatus.PROCESSING);

		assertThatThrownBy(() -> succeedWith(payment, CHARGE_ID, new BigDecimal("24.99"), "USD"))
				.isInstanceOf(PaymentAmountMismatchException.class);
		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
		assertThat(payment.getProviderChargeId()).isNull();
		assertThat(payment.getApprovedAt()).isNull();
	}

	@ParameterizedTest
	@ValueSource(strings = {"EUR", "KRW", "", " "})
	@DisplayName("PG 통화가 USD가 아니면 상태와 승인 정보를 바꾸지 않고 거절한다")
	void rejectsSuccessWhenProviderCurrencyDiffers(String currency) {
		Payment payment = paymentIn(PaymentStatus.PROCESSING);

		assertThatThrownBy(() -> succeedWith(payment, CHARGE_ID, AMOUNT.getAmount(), currency))
				.isInstanceOf(PaymentAmountMismatchException.class);
		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
		assertThat(payment.getProviderChargeId()).isNull();
		assertThat(payment.getApprovedAt()).isNull();
	}

	@Test
	@DisplayName("PG 통화가 null이거나 PG 금액이 null이면 불일치로 거절한다")
	void rejectsSuccessWhenProviderValuesAreNull() {
		Payment payment = paymentIn(PaymentStatus.PROCESSING);

		assertThatThrownBy(() -> succeedWith(payment, CHARGE_ID, AMOUNT.getAmount(), null))
				.isInstanceOf(PaymentAmountMismatchException.class);
		assertThatThrownBy(() -> succeedWith(payment, CHARGE_ID, null, "USD"))
				.isInstanceOf(PaymentAmountMismatchException.class);
		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
	}

	@ParameterizedTest
	@ValueSource(strings = {"usd", "USD", "Usd"})
	@DisplayName("PG 통화 코드는 대소문자를 구분하지 않는다")
	void acceptsProviderCurrencyRegardlessOfCase(String currency) {
		Payment payment = paymentIn(PaymentStatus.PROCESSING);

		succeedWith(payment, CHARGE_ID, AMOUNT.getAmount(), currency);

		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
	}

	@Test
	@DisplayName("PG 금액은 scale이 달라도 값이 같으면 일치한다")
	void acceptsProviderAmountWithDifferentScale() {
		Payment payment = paymentIn(PaymentStatus.PROCESSING);

		succeedWith(payment, CHARGE_ID, new BigDecimal("25"), "USD");

		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
	}

	@Test
	@DisplayName("같은 승인 정보를 다시 반영하면 이력 없이 무시한다")
	void ignoresDuplicateSuccess() {
		Payment payment = paymentIn(PaymentStatus.SUCCEEDED);

		Optional<PaymentStatusChange> change =
				payment.succeed(CHARGE_ID, AMOUNT.getAmount(), "USD", PaymentChangeSource.WEBHOOK, NOW.plusSeconds(60));

		assertThat(change).isEmpty();
		assertThat(payment.getApprovedAt()).isEqualTo(NOW);
	}

	@Test
	@DisplayName("이미 성공한 결제에 다른 승인 정보가 오면 충돌로 거절한다")
	void rejectsSuccessWithDifferentChargeId() {
		Payment payment = paymentIn(PaymentStatus.SUCCEEDED);

		assertThatThrownBy(() -> succeedWith(payment, "ch_other", AMOUNT.getAmount(), "USD"))
				.isInstanceOf(InvalidPaymentStateTransitionException.class);
		assertThat(payment.getProviderChargeId()).isEqualTo(CHARGE_ID);
	}

	@Test
	@DisplayName("이미 성공한 결제에 금액 또는 통화가 다른 재전달이 오면 불일치로 거절한다")
	void rejectsDuplicateSuccessWithDifferentAmountOrCurrency() {
		Payment payment = paymentIn(PaymentStatus.SUCCEEDED);

		assertThatThrownBy(() -> succeedWith(payment, CHARGE_ID, new BigDecimal("24.99"), "USD"))
				.isInstanceOf(PaymentAmountMismatchException.class);
		assertThatThrownBy(() -> succeedWith(payment, CHARGE_ID, AMOUNT.getAmount(), "EUR"))
				.isInstanceOf(PaymentAmountMismatchException.class);
		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
	}

	@Test
	@DisplayName("환불 이후 같은 승인 결과가 재전달되면 무시하고 REFUNDED와 최초 승인 시각을 유지한다")
	void ignoresDuplicateSuccessAfterRefund() {
		Payment payment = paymentIn(PaymentStatus.REFUNDED);

		Optional<PaymentStatusChange> change =
				payment.succeed(
						CHARGE_ID,
						AMOUNT.getAmount(),
						"USD",
						PaymentChangeSource.WEBHOOK,
						NOW.plusSeconds(60));

		assertThat(change).isEmpty();
		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
		assertThat(payment.getApprovedAt()).isEqualTo(NOW);
		assertThat(payment.getProviderChargeId()).isEqualTo(CHARGE_ID);
	}

	@Test
	@DisplayName("환불 이후 승인 정보가 충돌하면 상태를 바꾸지 않고 거절한다")
	void rejectsConflictingSuccessAfterRefund() {
		Payment payment = paymentIn(PaymentStatus.REFUNDED);

		assertThatThrownBy(() -> succeedWith(payment, "ch_other", AMOUNT.getAmount(), "USD"))
				.isInstanceOf(InvalidPaymentStateTransitionException.class);
		assertThatThrownBy(() -> succeedWith(payment, CHARGE_ID, new BigDecimal("24.99"), "USD"))
				.isInstanceOf(PaymentAmountMismatchException.class);
		assertThatThrownBy(() -> succeedWith(payment, CHARGE_ID, AMOUNT.getAmount(), "EUR"))
				.isInstanceOf(PaymentAmountMismatchException.class);
		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
		assertThat(payment.getApprovedAt()).isEqualTo(NOW);
	}

	@ParameterizedTest
	@EnumSource(value = PaymentStatus.class, names = {"READY", "PROCESSING"})
	@DisplayName("READY, PROCESSING에서 FAILED로 전이하고 실패 정보를 기록한다")
	void failsFromReadyOrProcessing(PaymentStatus from) {
		Payment payment = paymentIn(from);

		Optional<PaymentStatusChange> change =
				payment.fail("card_declined", "카드 거절", PaymentChangeSource.WEBHOOK, NOW);

		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
		assertThat(payment.getFailureCode()).isEqualTo("card_declined");
		assertThat(payment.getFailureReason()).isEqualTo("카드 거절");
		assertThat(payment.getFailedAt()).isEqualTo(NOW);
		assertThat(change)
				.contains(
						new PaymentStatusChange(
								from, PaymentStatus.FAILED, PaymentChangeSource.WEBHOOK, "카드 거절"));
	}

	@Test
	@DisplayName("이미 FAILED인 결제의 실패 재처리는 이력 없이 무시하고 최초 실패 정보를 유지한다")
	void ignoresDuplicateFailure() {
		Payment payment = paymentIn(PaymentStatus.FAILED);

		Optional<PaymentStatusChange> change =
				payment.fail("other_code", "다른 사유", PaymentChangeSource.WEBHOOK, NOW.plusSeconds(60));

		assertThat(change).isEmpty();
		assertThat(payment.getFailureCode()).isEqualTo("card_declined");
		assertThat(payment.getFailedAt()).isEqualTo(NOW);
	}

	@Test
	@DisplayName("SUCCEEDED 결제는 FAILED로 전이할 수 없다")
	void cannotFailAfterSuccess() {
		Payment payment = paymentIn(PaymentStatus.SUCCEEDED);

		assertThatThrownBy(() -> payment.fail(null, "사유", PaymentChangeSource.WEBHOOK, NOW))
				.isInstanceOf(InvalidPaymentStateTransitionException.class);
		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
	}

	@Test
	@DisplayName("실패 사유가 비어 있거나 길이를 넘으면 거절한다")
	void rejectsInvalidFailureValues() {
		Payment payment = paymentIn(PaymentStatus.PROCESSING);

		assertThatThrownBy(() -> payment.fail("code", " ", PaymentChangeSource.WEBHOOK, NOW))
				.isInstanceOf(InvalidPaymentValueException.class);
		assertThatThrownBy(
						() -> payment.fail("code", "a".repeat(501), PaymentChangeSource.WEBHOOK, NOW))
				.isInstanceOf(InvalidPaymentValueException.class);
		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
	}

	@ParameterizedTest
	@EnumSource(value = PaymentStatus.class, names = {"READY", "PROCESSING"})
	@DisplayName("READY, PROCESSING에서 CANCELED로 전이하고 취소 시각을 기록한다")
	void cancelsFromReadyOrProcessing(PaymentStatus from) {
		Payment payment = paymentIn(from);

		Optional<PaymentStatusChange> change =
				payment.cancel("사용자 취소", PaymentChangeSource.USER, NOW);

		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CANCELED);
		assertThat(payment.getCanceledAt()).isEqualTo(NOW);
		assertThat(change)
				.contains(
						new PaymentStatusChange(
								from, PaymentStatus.CANCELED, PaymentChangeSource.USER, "사용자 취소"));
	}

	@Test
	@DisplayName("이미 CANCELED인 결제의 취소 재처리는 이력 없이 무시한다")
	void ignoresDuplicateCancel() {
		Payment payment = paymentIn(PaymentStatus.CANCELED);

		Optional<PaymentStatusChange> change =
				payment.cancel("사용자 취소", PaymentChangeSource.USER, NOW.plusSeconds(60));

		assertThat(change).isEmpty();
		assertThat(payment.getCanceledAt()).isEqualTo(NOW);
	}

	@Test
	@DisplayName("READY에서 Session ID를 기록하며 CANCELED로 전이한다")
	void cancelsReadyWithProviderSession() {
		Payment payment = paymentIn(PaymentStatus.READY);

		Optional<PaymentStatusChange> change = payment.cancelWithProviderSession(
				"cs_recovered_1", "사용자 취소", PaymentChangeSource.USER, NOW);

		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CANCELED);
		assertThat(payment.getProviderSessionId()).isEqualTo("cs_recovered_1");
		assertThat(payment.getCanceledAt()).isEqualTo(NOW);
		assertThat(change)
				.contains(
						new PaymentStatusChange(
								PaymentStatus.READY,
								PaymentStatus.CANCELED,
								PaymentChangeSource.USER,
								"사용자 취소"));
	}

	@Test
	@DisplayName("동일 Session으로 이미 CANCELED면 cancelWithProviderSession은 이력을 남기지 않는다")
	void ignoresDuplicateCancelWithSameProviderSession() {
		Payment payment = paymentIn(PaymentStatus.READY);
		payment.cancelWithProviderSession("cs_recovered_1", "사용자 취소", PaymentChangeSource.USER, NOW);

		Optional<PaymentStatusChange> change = payment.cancelWithProviderSession(
				"cs_recovered_1", "사용자 취소", PaymentChangeSource.USER, NOW.plusSeconds(60));

		assertThat(change).isEmpty();
		assertThat(payment.getCanceledAt()).isEqualTo(NOW);
	}

	@Test
	@DisplayName("SUCCEEDED 결제는 취소할 수 없고 환불 절차를 거쳐야 한다")
	void cannotCancelAfterSuccess() {
		Payment payment = paymentIn(PaymentStatus.SUCCEEDED);

		assertThatThrownBy(() -> payment.cancel("사유", PaymentChangeSource.USER, NOW))
				.isInstanceOf(InvalidPaymentStateTransitionException.class);
		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
	}

	@Test
	@DisplayName("SUCCEEDED 결제를 전액 환불하면 REFUNDED로 전이한다")
	void refundsFullAmount() {
		Payment payment = paymentIn(PaymentStatus.SUCCEEDED);

		Optional<PaymentStatusChange> change =
				payment.refund(AMOUNT, "단순 변심", PaymentChangeSource.ADMIN);

		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
		assertThat(change)
				.contains(
						new PaymentStatusChange(
								PaymentStatus.SUCCEEDED,
								PaymentStatus.REFUNDED,
								PaymentChangeSource.ADMIN,
								"단순 변심"));
	}

	@Test
	@DisplayName("환불 금액이 결제 금액과 다르면 부분 환불로 보고 거절한다")
	void rejectsPartialRefund() {
		Payment payment = paymentIn(PaymentStatus.SUCCEEDED);

		assertThatThrownBy(() -> payment.refund(usd("10.00"), "사유", PaymentChangeSource.ADMIN))
				.isInstanceOf(RefundNotAllowedException.class);
		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
	}

	@Test
	@DisplayName("SUCCEEDED가 아닌 결제는 환불할 수 없다")
	void cannotRefundBeforeSuccess() {
		Payment payment = paymentIn(PaymentStatus.PROCESSING);

		assertThatThrownBy(() -> payment.refund(AMOUNT, "사유", PaymentChangeSource.ADMIN))
				.isInstanceOf(InvalidPaymentStateTransitionException.class);
		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
	}

	@Test
	@DisplayName("이미 REFUNDED인 결제의 같은 금액 환불 재처리는 이력 없이 무시한다")
	void ignoresDuplicateRefund() {
		Payment payment = paymentIn(PaymentStatus.REFUNDED);

		Optional<PaymentStatusChange> change =
				payment.refund(AMOUNT, "단순 변심", PaymentChangeSource.ADMIN);

		assertThat(change).isEmpty();
	}

	@Test
	@DisplayName("환불 사후 실패 복구는 REFUNDED를 SUCCEEDED로 되돌리고 승인 정보를 유지한다")
	void restoresSucceededAfterRefundFailure() {
		Payment payment = paymentIn(PaymentStatus.REFUNDED);
		Instant approvedAt = payment.getApprovedAt();
		String chargeId = payment.getProviderChargeId();

		Optional<PaymentStatusChange> change = payment.restoreSucceededAfterRefundFailure(
				"Stripe refund failed after success", PaymentChangeSource.WEBHOOK);

		assertThat(change).isPresent();
		assertThat(change.get().previousStatus()).isEqualTo(PaymentStatus.REFUNDED);
		assertThat(change.get().currentStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
		assertThat(change.get().changeSource()).isEqualTo(PaymentChangeSource.WEBHOOK);
		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
		assertThat(payment.getApprovedAt()).isEqualTo(approvedAt);
		assertThat(payment.getProviderChargeId()).isEqualTo(chargeId);
	}

	@Test
	@DisplayName("구매자 본인이면 통과하고 다른 사용자거나 null이면 접근을 거절한다")
	void verifiesBuyer() {
		Payment payment = newPayment();

		payment.verifyBuyer(BUYER_UUID);

		assertThatThrownBy(() -> payment.verifyBuyer(UUID.randomUUID()))
				.isInstanceOf(PaymentAccessDeniedException.class);
		assertThatThrownBy(() -> payment.verifyBuyer(null))
				.isInstanceOf(PaymentAccessDeniedException.class);
	}

	@Test
	@DisplayName("같은 멱등 키의 요청 내용이 같으면 통과하고 다르면 충돌로 거절한다")
	void assertsSameRequest() {
		Payment payment = newPayment();

		payment.assertSameRequest(
				TRADE_UUID, BUYER_UUID, PaymentMethod.CARD, "PURCHASE_TERMS", "v1");

		assertThatThrownBy(() -> payment.assertSameRequest(
						UUID.randomUUID(), BUYER_UUID, PaymentMethod.CARD, "PURCHASE_TERMS", "v1"))
				.isInstanceOf(IdempotencyKeyConflictException.class);
		assertThatThrownBy(() -> payment.assertSameRequest(
						TRADE_UUID, UUID.randomUUID(), PaymentMethod.CARD, "PURCHASE_TERMS", "v1"))
				.isInstanceOf(IdempotencyKeyConflictException.class);
		assertThatThrownBy(() -> payment.assertSameRequest(
						TRADE_UUID, BUYER_UUID, PaymentMethod.MOBILE, "PURCHASE_TERMS", "v1"))
				.isInstanceOf(IdempotencyKeyConflictException.class);
		assertThatThrownBy(() -> payment.assertSameRequest(
						TRADE_UUID, BUYER_UUID, PaymentMethod.CARD, "OTHER", "v1"))
				.isInstanceOf(IdempotencyKeyConflictException.class);
	}

	@ParameterizedTest
	@EnumSource(PaymentStatus.class)
	@DisplayName("FAILED, CANCELED가 아니면 같은 거래의 새 결제 시도를 막는다")
	void blocksNewAttemptUnlessFailedOrCanceled(PaymentStatus status) {
		Payment payment = paymentIn(status);

		boolean expected = status != PaymentStatus.FAILED && status != PaymentStatus.CANCELED;

		assertThat(payment.blocksNewAttempt()).isEqualTo(expected);
	}
}
