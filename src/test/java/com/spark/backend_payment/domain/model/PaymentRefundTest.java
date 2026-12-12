package com.spark.backend_payment.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.spark.backend_payment.domain.exception.InvalidPaymentValueException;
import com.spark.backend_payment.domain.exception.InvalidRefundStateTransitionException;
import com.spark.backend_payment.domain.exception.PaymentAmountMismatchException;
import com.spark.backend_payment.domain.exception.RefundNotAllowedException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class PaymentRefundTest {

	private static final UUID REFUND_UUID = UUID.randomUUID();
	private static final Money AMOUNT = usd("25.00");
	private static final String REASON = "단순 변심";
	private static final String IDEMPOTENCY_KEY = "refund-key-1";
	private static final String PROVIDER_REFUND_ID = "re_test_1";
	private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

	private static final Map<RefundStatus, Set<RefundStatus>> ALLOWED_TRANSITIONS =
			Map.of(
					RefundStatus.READY, EnumSet.of(RefundStatus.PROCESSING, RefundStatus.FAILED),
					RefundStatus.PROCESSING, EnumSet.of(RefundStatus.SUCCEEDED, RefundStatus.FAILED),
					RefundStatus.SUCCEEDED, EnumSet.noneOf(RefundStatus.class),
					RefundStatus.FAILED, EnumSet.noneOf(RefundStatus.class));

	private static Money usd(String amount) {
		return Money.of(new BigDecimal(amount), CurrencyCode.USD);
	}

	private static Payment newPayment() {
		return Payment.create(
						UUID.randomUUID(),
						UUID.randomUUID(),
						UUID.randomUUID(),
						UUID.randomUUID(),
						AMOUNT,
						PaymentMethod.CARD,
						PaymentProvider.STRIPE,
						"상품",
						"PURCHASE_TERMS",
						"v1",
						NOW,
						"payment-key-1",
						PaymentChangeSource.USER)
				.payment();
	}

	private static Payment succeededPayment() {
		Payment payment = newPayment();
		payment.markProcessing("pi_test_1", PaymentChangeSource.SYSTEM);
		payment.succeed("ch_test_1", AMOUNT.getAmount(), "USD", PaymentChangeSource.WEBHOOK, NOW);
		return payment;
	}

	private static void succeedWith(
			PaymentRefund refund, String refundId, BigDecimal providerAmount, String currency) {
		refund.succeed(refundId, providerAmount, currency, NOW);
	}

	private static PaymentRefund newRefund() {
		return PaymentRefund.request(REFUND_UUID, succeededPayment(), REASON, IDEMPOTENCY_KEY);
	}

	private static PaymentRefund refundIn(RefundStatus target) {
		PaymentRefund refund = newRefund();
		switch (target) {
			case READY -> {}
			case PROCESSING -> refund.markProcessing(PROVIDER_REFUND_ID);
			case SUCCEEDED -> {
				refund.markProcessing(PROVIDER_REFUND_ID);
				succeedWith(refund, PROVIDER_REFUND_ID, AMOUNT.getAmount(), "USD");
			}
			case FAILED -> refund.fail("PG 거절");
		}
		return refund;
	}

	@Test
	@DisplayName("SUCCEEDED 결제로 환불을 요청하면 결제 금액 전체로 READY 환불이 생성된다")
	void requestsFullRefundForSucceededPayment() {
		Payment payment = succeededPayment();

		PaymentRefund refund = PaymentRefund.request(REFUND_UUID, payment, REASON, IDEMPOTENCY_KEY);

		assertThat(refund.getStatus()).isEqualTo(RefundStatus.READY);
		assertThat(refund.getRefundUuid()).isEqualTo(REFUND_UUID);
		assertThat(refund.getPaymentUuid()).isEqualTo(payment.getPaymentUuid());
		assertThat(refund.getAmount()).isEqualTo(payment.getAmount());
		assertThat(refund.getReason()).isEqualTo(REASON);
		assertThat(refund.getIdempotencyKey()).isEqualTo(IDEMPOTENCY_KEY);
		assertThat(refund.getProviderRefundId()).isNull();
		assertThat(refund.getCompletedAt()).isNull();
	}

	@Test
	@DisplayName("SUCCEEDED가 아닌 결제는 환불을 요청할 수 없다")
	void rejectsRefundRequestForNonSucceededPayment() {
		Payment readyPayment = newPayment();
		Payment processingPayment = newPayment();
		processingPayment.markProcessing("pi_test_2", PaymentChangeSource.SYSTEM);
		Payment refundedPayment = succeededPayment();
		refundedPayment.refund(AMOUNT, REASON, PaymentChangeSource.ADMIN);

		for (Payment payment : new Payment[] {readyPayment, processingPayment, refundedPayment}) {
			assertThatThrownBy(
							() -> PaymentRefund.request(REFUND_UUID, payment, REASON, IDEMPOTENCY_KEY))
					.isInstanceOf(RefundNotAllowedException.class);
		}
	}

	@Test
	@DisplayName("환불 사유와 멱등 키가 비어 있거나 길이를 넘으면 거절한다")
	void rejectsInvalidRefundRequestValues() {
		Payment payment = succeededPayment();

		assertThatThrownBy(() -> PaymentRefund.request(REFUND_UUID, payment, " ", IDEMPOTENCY_KEY))
				.isInstanceOf(InvalidPaymentValueException.class);
		assertThatThrownBy(
						() ->
								PaymentRefund.request(
										REFUND_UUID, payment, "a".repeat(501), IDEMPOTENCY_KEY))
				.isInstanceOf(InvalidPaymentValueException.class);
		assertThatThrownBy(() -> PaymentRefund.request(REFUND_UUID, payment, REASON, " "))
				.isInstanceOf(InvalidPaymentValueException.class);
		assertThatThrownBy(
						() -> PaymentRefund.request(REFUND_UUID, payment, REASON, "a".repeat(121)))
				.isInstanceOf(InvalidPaymentValueException.class);
		assertThatThrownBy(() -> PaymentRefund.request(null, payment, REASON, IDEMPOTENCY_KEY))
				.isInstanceOf(InvalidPaymentValueException.class);
		assertThatThrownBy(() -> PaymentRefund.request(REFUND_UUID, null, REASON, IDEMPOTENCY_KEY))
				.isInstanceOf(InvalidPaymentValueException.class);
	}

	@Test
	@DisplayName("READY에서 PROCESSING으로 전이하고 재처리는 무시한다")
	void marksProcessingIdempotently() {
		PaymentRefund refund = newRefund();

		refund.markProcessing(PROVIDER_REFUND_ID);
		refund.markProcessing(PROVIDER_REFUND_ID);

		assertThat(refund.getStatus()).isEqualTo(RefundStatus.PROCESSING);
		assertThat(refund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
	}

	@Test
	@DisplayName("처리 중 환불에 다른 PG 환불 식별자가 오면 충돌로 거절한다")
	void rejectsMarkProcessingWithDifferentRefundId() {
		PaymentRefund refund = refundIn(RefundStatus.PROCESSING);

		assertThatThrownBy(() -> refund.markProcessing("re_other"))
				.isInstanceOf(InvalidRefundStateTransitionException.class);
		assertThat(refund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
	}

	@Test
	@DisplayName("PG 환불 식별자가 비어 있으면 거절한다")
	void rejectsBlankRefundIdOnMarkProcessing() {
		PaymentRefund refund = newRefund();

		assertThatThrownBy(() -> refund.markProcessing(" "))
				.isInstanceOf(InvalidPaymentValueException.class);
		assertThat(refund.getStatus()).isEqualTo(RefundStatus.READY);
	}

	@Test
	@DisplayName("처리 시작 전에 실패한 환불에는 어떤 PG 환불 식별자로도 처리를 시작할 수 없다")
	void cannotMarkProcessingFromFailedWithoutProcessing() {
		PaymentRefund refund = refundIn(RefundStatus.FAILED);

		assertThatThrownBy(() -> refund.markProcessing(PROVIDER_REFUND_ID))
				.isInstanceOf(InvalidRefundStateTransitionException.class);
		assertThat(refund.getStatus()).isEqualTo(RefundStatus.FAILED);
		assertThat(refund.getProviderRefundId()).isNull();
	}

	@Test
	@DisplayName("처리 단계를 거쳐 실패한 환불에 같은 알림이 재전달되면 무시하고 FAILED와 최초 실패 사유를 유지한다")
	void ignoresDuplicateMarkProcessingAfterFailure() {
		PaymentRefund refund = refundIn(RefundStatus.PROCESSING);
		refund.fail("PG 거절");

		refund.markProcessing(PROVIDER_REFUND_ID);

		assertThat(refund.getStatus()).isEqualTo(RefundStatus.FAILED);
		assertThat(refund.getFailureReason()).isEqualTo("PG 거절");
		assertThat(refund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
	}

	@Test
	@DisplayName("처리 단계를 거쳐 실패한 환불에 다른 PG 환불 식별자가 오면 거절한다")
	void rejectsMarkProcessingWithDifferentRefundIdAfterFailure() {
		PaymentRefund refund = refundIn(RefundStatus.PROCESSING);
		refund.fail("PG 거절");

		assertThatThrownBy(() -> refund.markProcessing("re_other"))
				.isInstanceOf(InvalidRefundStateTransitionException.class);
		assertThat(refund.getStatus()).isEqualTo(RefundStatus.FAILED);
		assertThat(refund.getFailureReason()).isEqualTo("PG 거절");
	}

	@Test
	@DisplayName("성공 이후 같은 처리 중 알림이 재전달되면 무시하고 SUCCEEDED와 환불 정보를 유지한다")
	void ignoresDuplicateMarkProcessingAfterSuccess() {
		PaymentRefund refund = refundIn(RefundStatus.SUCCEEDED);

		refund.markProcessing(PROVIDER_REFUND_ID);

		assertThat(refund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
		assertThat(refund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
		assertThat(refund.getCompletedAt()).isEqualTo(NOW);
	}

	@Test
	@DisplayName("성공 이후 다른 PG 환불 식별자의 처리 중 알림은 거절한다")
	void rejectsMarkProcessingWithDifferentRefundIdAfterSuccess() {
		PaymentRefund refund = refundIn(RefundStatus.SUCCEEDED);

		assertThatThrownBy(() -> refund.markProcessing("re_other"))
				.isInstanceOf(InvalidRefundStateTransitionException.class);
		assertThat(refund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
		assertThat(refund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
	}

	@Test
	@DisplayName("처리 중에 연결한 PG 환불과 다른 식별자의 성공 통지는 상태를 바꾸지 않고 거절한다")
	void rejectsSuccessWithDifferentRefundIdWhileProcessing() {
		PaymentRefund refund = refundIn(RefundStatus.PROCESSING);

		assertThatThrownBy(() -> succeedWith(refund, "re_other", AMOUNT.getAmount(), "USD"))
				.isInstanceOf(InvalidRefundStateTransitionException.class);
		assertThat(refund.getStatus()).isEqualTo(RefundStatus.PROCESSING);
		assertThat(refund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
		assertThat(refund.getCompletedAt()).isNull();
	}

	@Test
	@DisplayName("PROCESSING에서 금액이 일치하면 SUCCEEDED로 전이하고 완료 정보를 기록한다")
	void succeedsWhenAmountMatches() {
		PaymentRefund refund = refundIn(RefundStatus.PROCESSING);

		succeedWith(refund, PROVIDER_REFUND_ID, AMOUNT.getAmount(), "USD");

		assertThat(refund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
		assertThat(refund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
		assertThat(refund.getCompletedAt()).isEqualTo(NOW);
	}

	@Test
	@DisplayName("READY에서 바로 SUCCEEDED로 전이할 수 없다")
	void cannotSucceedFromReady() {
		PaymentRefund refund = newRefund();

		assertThatThrownBy(
						() -> succeedWith(refund, PROVIDER_REFUND_ID, AMOUNT.getAmount(), "USD"))
				.isInstanceOf(InvalidRefundStateTransitionException.class);
		assertThat(refund.getStatus()).isEqualTo(RefundStatus.READY);
	}

	@Test
	@DisplayName("PG 환불 금액이 다르면 상태를 바꾸지 않고 거절한다")
	void rejectsSuccessWhenProviderAmountDiffers() {
		PaymentRefund refund = refundIn(RefundStatus.PROCESSING);

		assertThatThrownBy(
						() -> succeedWith(refund, PROVIDER_REFUND_ID, new BigDecimal("10.00"), "USD"))
				.isInstanceOf(PaymentAmountMismatchException.class);
		assertThat(refund.getStatus()).isEqualTo(RefundStatus.PROCESSING);
		assertThat(refund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
		assertThat(refund.getCompletedAt()).isNull();
	}

	@ParameterizedTest
	@ValueSource(strings = {"EUR", "KRW", "", " "})
	@DisplayName("PG 환불 통화가 USD가 아니면 상태를 바꾸지 않고 거절한다")
	void rejectsSuccessWhenProviderCurrencyDiffers(String currency) {
		PaymentRefund refund = refundIn(RefundStatus.PROCESSING);

		assertThatThrownBy(
						() -> succeedWith(refund, PROVIDER_REFUND_ID, AMOUNT.getAmount(), currency))
				.isInstanceOf(PaymentAmountMismatchException.class);
		assertThat(refund.getStatus()).isEqualTo(RefundStatus.PROCESSING);
		assertThat(refund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
		assertThat(refund.getCompletedAt()).isNull();
	}

	@Test
	@DisplayName("PG 환불 통화나 금액이 null이면 불일치로 거절한다")
	void rejectsSuccessWhenProviderValuesAreNull() {
		PaymentRefund refund = refundIn(RefundStatus.PROCESSING);

		assertThatThrownBy(
						() -> succeedWith(refund, PROVIDER_REFUND_ID, AMOUNT.getAmount(), null))
				.isInstanceOf(PaymentAmountMismatchException.class);
		assertThatThrownBy(() -> succeedWith(refund, PROVIDER_REFUND_ID, null, "USD"))
				.isInstanceOf(PaymentAmountMismatchException.class);
		assertThat(refund.getStatus()).isEqualTo(RefundStatus.PROCESSING);
	}

	@ParameterizedTest
	@ValueSource(strings = {"usd", "USD"})
	@DisplayName("PG 환불 통화 코드는 대소문자를 구분하지 않는다")
	void acceptsProviderCurrencyRegardlessOfCase(String currency) {
		PaymentRefund refund = refundIn(RefundStatus.PROCESSING);

		succeedWith(refund, PROVIDER_REFUND_ID, AMOUNT.getAmount(), currency);

		assertThat(refund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
	}

	@Test
	@DisplayName("같은 환불 정보를 다시 반영하면 무시하고 다른 정보면 충돌로 거절한다")
	void handlesDuplicateSuccess() {
		PaymentRefund refund = refundIn(RefundStatus.SUCCEEDED);

		refund.succeed(PROVIDER_REFUND_ID, AMOUNT.getAmount(), "USD", NOW.plusSeconds(60));

		assertThat(refund.getCompletedAt()).isEqualTo(NOW);
		assertThatThrownBy(() -> succeedWith(refund, "re_other", AMOUNT.getAmount(), "USD"))
				.isInstanceOf(InvalidRefundStateTransitionException.class);
		assertThatThrownBy(
						() -> succeedWith(refund, PROVIDER_REFUND_ID, new BigDecimal("10.00"), "USD"))
				.isInstanceOf(PaymentAmountMismatchException.class);
		assertThatThrownBy(
						() -> succeedWith(refund, PROVIDER_REFUND_ID, AMOUNT.getAmount(), "EUR"))
				.isInstanceOf(PaymentAmountMismatchException.class);
		assertThat(refund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
		assertThat(refund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
	}

	@ParameterizedTest
	@EnumSource(value = RefundStatus.class, names = {"READY", "PROCESSING"})
	@DisplayName("READY, PROCESSING에서 FAILED로 전이하고 실패 사유를 기록한다")
	void failsFromReadyOrProcessing(RefundStatus from) {
		PaymentRefund refund = refundIn(from);

		refund.fail("PG 거절");

		assertThat(refund.getStatus()).isEqualTo(RefundStatus.FAILED);
		assertThat(refund.getFailureReason()).isEqualTo("PG 거절");
	}

	@Test
	@DisplayName("이미 FAILED인 환불의 실패 재처리는 무시하고 최초 사유를 유지한다")
	void ignoresDuplicateFailure() {
		PaymentRefund refund = refundIn(RefundStatus.FAILED);

		refund.fail("다른 사유");

		assertThat(refund.getFailureReason()).isEqualTo("PG 거절");
	}

	@Test
	@DisplayName("SUCCEEDED 환불은 일반 fail로 FAILED 전이할 수 없다")
	void cannotFailAfterSuccess() {
		PaymentRefund refund = refundIn(RefundStatus.SUCCEEDED);

		assertThatThrownBy(() -> refund.fail("사유"))
				.isInstanceOf(InvalidRefundStateTransitionException.class);
		assertThat(refund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
	}

	@Test
	@DisplayName("SUCCEEDED 환불은 사후 실패 복구로 FAILED가 되고 completedAt을 해제한다")
	void failsAfterSucceededWithMatchingProviderId() {
		PaymentRefund refund = refundIn(RefundStatus.SUCCEEDED);

		refund.failAfterSucceeded("declined", PROVIDER_REFUND_ID);

		assertThat(refund.getStatus()).isEqualTo(RefundStatus.FAILED);
		assertThat(refund.getFailureReason()).isEqualTo("declined");
		assertThat(refund.getCompletedAt()).isNull();
	}

	@Test
	@DisplayName("사후 실패 복구는 다른 PG 환불 ID면 거절한다")
	void rejectsFailAfterSucceededWithOtherProviderId() {
		PaymentRefund refund = refundIn(RefundStatus.SUCCEEDED);

		assertThatThrownBy(() -> refund.failAfterSucceeded("declined", "re_other"))
				.isInstanceOf(InvalidRefundStateTransitionException.class);
		assertThat(refund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
	}

	@Test
	@DisplayName("환불 실패 사유가 비어 있거나 길이를 넘으면 거절한다")
	void rejectsInvalidFailureReason() {
		PaymentRefund refund = refundIn(RefundStatus.PROCESSING);

		assertThatThrownBy(() -> refund.fail(" ")).isInstanceOf(InvalidPaymentValueException.class);
		assertThatThrownBy(() -> refund.fail("a".repeat(501)))
				.isInstanceOf(InvalidPaymentValueException.class);
		assertThat(refund.getStatus()).isEqualTo(RefundStatus.PROCESSING);
	}

	@Test
	@DisplayName("모든 환불 상태 쌍의 전이 가능 여부가 확정된 전이표와 일치한다")
	void matchesConfirmedTransitionTable() {
		for (RefundStatus from : RefundStatus.values()) {
			for (RefundStatus to : RefundStatus.values()) {
				assertThat(from.canTransitionTo(to))
						.as("%s -> %s", from, to)
						.isEqualTo(ALLOWED_TRANSITIONS.get(from).contains(to));
			}
		}
	}

	@ParameterizedTest
	@EnumSource(RefundStatus.class)
	@DisplayName("FAILED일 때만 새 환불 요청을 허용한다")
	void blocksNewRefundUnlessFailed(RefundStatus status) {
		PaymentRefund refund = refundIn(status);

		assertThat(refund.blocksNewRefund()).isEqualTo(status != RefundStatus.FAILED);
	}
}
