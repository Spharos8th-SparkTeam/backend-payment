package com.spark.backend_payment.domain.model;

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

// 상태 전이 메서드는 이력이 필요한 변경이면 PaymentStatusChange를, 이미 반영된 변경의 재처리면 empty를 반환
public class Payment {

	private static final int MAX_PRODUCT_NAME_LENGTH = 100;
	private static final int MAX_TERMS_LENGTH = 40;
	private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 120;
	private static final int MAX_PROVIDER_ID_LENGTH = 255;
	private static final int MAX_FAILURE_CODE_LENGTH = 100;
	private static final int MAX_REASON_LENGTH = 500;

	private final UUID paymentUuid;
	private final UUID tradeUuid;
	private final UUID buyerUuid;
	private final UUID productUuid;
	private final Money amount;
	private final PaymentMethod method;
	private final PaymentProvider provider;
	private final String productNameSnapshot;
	private final String termsCode;
	private final String termsVersion;
	private final Instant termsAgreedAt;
	private final String idempotencyKey;

	private PaymentStatus status;
	private String providerSessionId;
	private String providerIntentId;
	private String providerChargeId;
	private Instant approvedAt;
	private Instant failedAt;
	private Instant canceledAt;
	private String failureCode;
	private String failureReason;

	private Payment(
			UUID paymentUuid,
			UUID tradeUuid,
			UUID buyerUuid,
			UUID productUuid,
			Money amount,
			PaymentMethod method,
			PaymentProvider provider,
			String productNameSnapshot,
			String termsCode,
			String termsVersion,
			Instant termsAgreedAt,
			String idempotencyKey) {
		this.paymentUuid = paymentUuid;
		this.tradeUuid = tradeUuid;
		this.buyerUuid = buyerUuid;
		this.productUuid = productUuid;
		this.amount = amount;
		this.method = method;
		this.provider = provider;
		this.productNameSnapshot = productNameSnapshot;
		this.termsCode = termsCode;
		this.termsVersion = termsVersion;
		this.termsAgreedAt = termsAgreedAt;
		this.idempotencyKey = idempotencyKey;
		this.status = PaymentStatus.READY;
	}

	// 생성한 결제와 최초 이력(null -> READY)
	public record Creation(Payment payment, PaymentStatusChange statusChange) {}

	public static Creation create(
			UUID paymentUuid,
			UUID tradeUuid,
			UUID buyerUuid,
			UUID productUuid,
			Money amount,
			PaymentMethod method,
			PaymentProvider provider,
			String productNameSnapshot,
			String termsCode,
			String termsVersion,
			Instant termsAgreedAt,
			String idempotencyKey,
			PaymentChangeSource source) {
		requireNonNull(paymentUuid, "결제 식별자");
		requireNonNull(tradeUuid, "거래 식별자");
		requireNonNull(buyerUuid, "구매자 식별자");
		requireNonNull(productUuid, "상품 식별자");
		requireNonNull(amount, "결제 금액");
		requireNonNull(method, "결제 수단");
		requireNonNull(provider, "결제 제공자");
		requireNonNull(termsAgreedAt, "약관 동의 시각");
		requireNonNull(source, "변경 주체");
		requireText(productNameSnapshot, MAX_PRODUCT_NAME_LENGTH, "상품명");
		requireText(termsCode, MAX_TERMS_LENGTH, "약관 코드");
		requireText(termsVersion, MAX_TERMS_LENGTH, "약관 버전");
		requireText(idempotencyKey, MAX_IDEMPOTENCY_KEY_LENGTH, "멱등 키");

		Payment payment =
				new Payment(
						paymentUuid,
						tradeUuid,
						buyerUuid,
						productUuid,
						amount,
						method,
						provider,
						productNameSnapshot,
						termsCode,
						termsVersion,
						termsAgreedAt,
						idempotencyKey);
		PaymentStatusChange statusChange =
				new PaymentStatusChange(null, PaymentStatus.READY, source, null);
		return new Creation(payment, statusChange);
	}

	// DB에서 읽은 값을 도메인으로 복원한다. 상태 변경 이력을 새로 만들지 않는다.
	public static Payment restore(
			UUID paymentUuid,
			UUID tradeUuid,
			UUID buyerUuid,
			UUID productUuid,
			Money amount,
			PaymentMethod method,
			PaymentProvider provider,
			String productNameSnapshot,
			String termsCode,
			String termsVersion,
			Instant termsAgreedAt,
			String idempotencyKey,
			PaymentStatus status,
			String providerSessionId,
			String providerIntentId,
			String providerChargeId,
			Instant approvedAt,
			Instant failedAt,
			Instant canceledAt,
			String failureCode,
			String failureReason) {
		requireNonNull(paymentUuid, "결제 식별자");
		requireNonNull(tradeUuid, "거래 식별자");
		requireNonNull(buyerUuid, "구매자 식별자");
		requireNonNull(productUuid, "상품 식별자");
		requireNonNull(amount, "결제 금액");
		requireNonNull(method, "결제 수단");
		requireNonNull(provider, "결제 제공자");
		requireNonNull(termsAgreedAt, "약관 동의 시각");
		requireNonNull(status, "결제 상태");
		requireText(productNameSnapshot, MAX_PRODUCT_NAME_LENGTH, "상품명");
		requireText(termsCode, MAX_TERMS_LENGTH, "약관 코드");
		requireText(termsVersion, MAX_TERMS_LENGTH, "약관 버전");
		requireText(idempotencyKey, MAX_IDEMPOTENCY_KEY_LENGTH, "멱등 키");
		if (providerSessionId != null) {
			requireText(providerSessionId, MAX_PROVIDER_ID_LENGTH, "PG 결제 세션 식별자");
		}
		if (providerIntentId != null) {
			requireText(providerIntentId, MAX_PROVIDER_ID_LENGTH, "PG 결제 의도 식별자");
		}
		if (providerChargeId != null) {
			requireText(providerChargeId, MAX_PROVIDER_ID_LENGTH, "PG 결제 승인 식별자");
		}
		if (failureCode != null) {
			requireText(failureCode, MAX_FAILURE_CODE_LENGTH, "실패 코드");
		}
		if (failureReason != null) {
			requireText(failureReason, MAX_REASON_LENGTH, "실패 사유");
		}

		Payment payment =
				new Payment(
						paymentUuid,
						tradeUuid,
						buyerUuid,
						productUuid,
						amount,
						method,
						provider,
						productNameSnapshot,
						termsCode,
						termsVersion,
						termsAgreedAt,
						idempotencyKey);
		payment.status = status;
		payment.providerSessionId = providerSessionId;
		payment.providerIntentId = providerIntentId;
		payment.providerChargeId = providerChargeId;
		payment.approvedAt = approvedAt;
		payment.failedAt = failedAt;
		payment.canceledAt = canceledAt;
		payment.failureCode = failureCode;
		payment.failureReason = failureReason;
		return payment;
	}

	// Checkout Session 연결. PaymentIntent ID 없이 READY → PROCESSING.
	public Optional<PaymentStatusChange> attachCheckoutSession(
			String providerSessionId, PaymentChangeSource source) {
		requireText(providerSessionId, MAX_PROVIDER_ID_LENGTH, "PG 결제 세션 식별자");
		requireNonNull(source, "변경 주체");

		if (providerSessionId.equals(this.providerSessionId)) {
			return Optional.empty();
		}
		if (this.providerSessionId != null) {
			throw new InvalidPaymentStateTransitionException("이미 다른 PG 결제 세션이 연결된 결제입니다.");
		}
		if (status != PaymentStatus.READY) {
			throw new InvalidPaymentStateTransitionException(
					"허용되지 않는 결제 상태 전이입니다. from=" + status + ", to=" + PaymentStatus.PROCESSING);
		}

		PaymentStatusChange statusChange = changeStatus(PaymentStatus.PROCESSING, source, null);
		this.providerSessionId = providerSessionId;
		return Optional.of(statusChange);
	}

	// PaymentIntent ID 연결. Checkout Session 경로와 역할을 분리한다.
	public Optional<PaymentStatusChange> markProcessing(
			String providerIntentId, PaymentChangeSource source) {
		requireText(providerIntentId, MAX_PROVIDER_ID_LENGTH, "PG 결제 의도 식별자");
		requireNonNull(source, "변경 주체");

		// 이미 연결된 의도의 재전달은 이후 상태(SUCCEEDED 등)와 무관하게 전이 검사 없이 무시
		if (providerIntentId.equals(this.providerIntentId)) {
			return Optional.empty();
		}
		if (status == PaymentStatus.PROCESSING) {
			throw new InvalidPaymentStateTransitionException("이미 다른 PG 결제 의도가 연결된 결제입니다.");
		}

		PaymentStatusChange statusChange = changeStatus(PaymentStatus.PROCESSING, source, null);
		this.providerIntentId = providerIntentId;
		return Optional.of(statusChange);
	}

	/**
	 * Checkout Session으로 이미 PROCESSING인 결제에 PaymentIntent ID만 연결한다.
	 * 상태 전이는 하지 않으며, 동일 ID 재연결은 무시하고 다른 ID 덮어쓰기는 거절한다.
	 */
	public void attachProviderIntentId(String providerIntentId) {
		requireText(providerIntentId, MAX_PROVIDER_ID_LENGTH, "PG 결제 의도 식별자");

		if (providerIntentId.equals(this.providerIntentId)) {
			return;
		}
		if (this.providerIntentId != null) {
			throw new InvalidPaymentStateTransitionException("이미 다른 PG 결제 의도가 연결된 결제입니다.");
		}
		if (status != PaymentStatus.PROCESSING) {
			throw new InvalidPaymentStateTransitionException(
					"PaymentIntent는 PROCESSING 상태에서만 새로 연결할 수 있습니다. status=" + status);
		}
		this.providerIntentId = providerIntentId;
	}

	public Optional<PaymentStatusChange> succeed(
			String providerChargeId,
			BigDecimal providerAmount,
			String providerCurrencyCode,
			PaymentChangeSource source,
			Instant now) {
		requireText(providerChargeId, MAX_PROVIDER_ID_LENGTH, "PG 결제 승인 식별자");
		requireNonNull(source, "변경 주체");
		requireNonNull(now, "처리 시각");

		// 환불 이후에도 같은 승인 결과가 다시 전달될 수 있어 REFUNDED도 재전달로 판단
		if (status == PaymentStatus.SUCCEEDED || status == PaymentStatus.REFUNDED) {
			if (!providerChargeId.equals(this.providerChargeId)) {
				throw new InvalidPaymentStateTransitionException("이미 다른 PG 승인 정보로 처리된 결제입니다.");
			}
			assertProviderAmountMatches(providerAmount, providerCurrencyCode);
			return Optional.empty();
		}
		assertCanTransitionTo(PaymentStatus.SUCCEEDED);
		// PG가 보고한 금액·통화가 다르면 상태를 바꾸지 않음
		assertProviderAmountMatches(providerAmount, providerCurrencyCode);

		PaymentStatusChange statusChange = changeStatus(PaymentStatus.SUCCEEDED, source, null);
		this.providerChargeId = providerChargeId;
		this.approvedAt = now;
		return Optional.of(statusChange);
	}

	public Optional<PaymentStatusChange> fail(
			String failureCode, String failureReason, PaymentChangeSource source, Instant now) {
		requireNonNull(source, "변경 주체");
		requireNonNull(now, "처리 시각");
		requireText(failureReason, MAX_REASON_LENGTH, "실패 사유");
		if (failureCode != null) {
			requireText(failureCode, MAX_FAILURE_CODE_LENGTH, "실패 코드");
		}

		if (status == PaymentStatus.FAILED) {
			return Optional.empty();
		}

		PaymentStatusChange statusChange = changeStatus(PaymentStatus.FAILED, source, failureReason);
		this.failureCode = failureCode;
		this.failureReason = failureReason;
		this.failedAt = now;
		return Optional.of(statusChange);
	}

	public Optional<PaymentStatusChange> cancel(
			String reason, PaymentChangeSource source, Instant now) {
		requireText(reason, MAX_REASON_LENGTH, "취소 사유");
		requireNonNull(source, "변경 주체");
		requireNonNull(now, "처리 시각");

		if (status == PaymentStatus.CANCELED) {
			return Optional.empty();
		}

		PaymentStatusChange statusChange = changeStatus(PaymentStatus.CANCELED, source, reason);
		this.canceledAt = now;
		return Optional.of(statusChange);
	}

	/**
	 * Session 미연결 READY 복구 취소: Stripe Session ID를 기록한 뒤 READY → CANCELED 한다.
	 * PROCESSING 이력을 남기지 않고, 만료 Webhook이 Session ID로 결제를 찾을 수 있게 한다.
	 */
	public Optional<PaymentStatusChange> cancelWithProviderSession(
			String providerSessionId, String reason, PaymentChangeSource source, Instant now) {
		requireText(providerSessionId, MAX_PROVIDER_ID_LENGTH, "PG 결제 세션 식별자");
		requireText(reason, MAX_REASON_LENGTH, "취소 사유");
		requireNonNull(source, "변경 주체");
		requireNonNull(now, "처리 시각");

		if (status == PaymentStatus.CANCELED) {
			if (providerSessionId.equals(this.providerSessionId)) {
				return Optional.empty();
			}
			throw new InvalidPaymentStateTransitionException("이미 다른 PG 결제 세션으로 취소된 결제입니다.");
		}
		if (this.providerSessionId != null && !providerSessionId.equals(this.providerSessionId)) {
			throw new InvalidPaymentStateTransitionException("이미 다른 PG 결제 세션이 연결된 결제입니다.");
		}
		if (status != PaymentStatus.READY && status != PaymentStatus.PROCESSING) {
			throw new InvalidPaymentStateTransitionException(
					"허용되지 않는 결제 상태 전이입니다. from=" + status + ", to=" + PaymentStatus.CANCELED);
		}

		this.providerSessionId = providerSessionId;
		return cancel(reason, source, now);
	}

	// 전액 환불만 허용
	public Optional<PaymentStatusChange> refund(
			Money refundedAmount, String reason, PaymentChangeSource source) {
		requireNonNull(refundedAmount, "환불 금액");
		requireText(reason, MAX_REASON_LENGTH, "환불 사유");
		requireNonNull(source, "변경 주체");

		if (status == PaymentStatus.REFUNDED) {
			if (amount.equals(refundedAmount)) {
				return Optional.empty();
			}
			throw new RefundNotAllowedException("환불 금액은 결제 금액과 같아야 합니다.");
		}
		assertCanTransitionTo(PaymentStatus.REFUNDED);
		if (!amount.equals(refundedAmount)) {
			throw new RefundNotAllowedException("환불 금액은 결제 금액과 같아야 합니다.");
		}

		return Optional.of(changeStatus(PaymentStatus.REFUNDED, source, reason));
	}

	/**
	 * 전액 환불 성공 이후 Stripe가 환불 실패를 확정했을 때 Payment를 SUCCEEDED로 복구한다.
	 * 일반 상태 전이와 구분하며, 승인 시각·Intent/Charge 식별자는 유지한다.
	 */
	public Optional<PaymentStatusChange> restoreSucceededAfterRefundFailure(
			String reason, PaymentChangeSource source) {
		requireText(reason, MAX_REASON_LENGTH, "복구 사유");
		requireNonNull(source, "변경 주체");

		if (status == PaymentStatus.SUCCEEDED) {
			return Optional.empty();
		}
		if (status != PaymentStatus.REFUNDED) {
			throw new InvalidPaymentStateTransitionException(
					"환불 실패 복구는 REFUNDED에서만 허용됩니다. status=" + status);
		}

		PaymentStatus previous = status;
		status = PaymentStatus.SUCCEEDED;
		return Optional.of(new PaymentStatusChange(previous, PaymentStatus.SUCCEEDED, source, reason));
	}

	// 결제 존재 여부가 드러나지 않도록 메시지에 결제 정보를 담지 않음
	public void verifyBuyer(UUID authenticatedBuyerUuid) {
		if (authenticatedBuyerUuid == null || !buyerUuid.equals(authenticatedBuyerUuid)) {
			throw new PaymentAccessDeniedException("해당 결제에 접근할 수 없습니다.");
		}
	}

	// 같은 멱등 키로 들어온 요청이 기존 결제와 같은 내용인지 확인 (금액은 Body에 없어 스냅샷 기준으로 유지)
	public void assertSameRequest(
			UUID requestedTradeUuid,
			UUID requestedBuyerUuid,
			PaymentMethod requestedMethod,
			String requestedTermsCode,
			String requestedTermsVersion) {
		if (!tradeUuid.equals(requestedTradeUuid)
				|| !buyerUuid.equals(requestedBuyerUuid)
				|| method != requestedMethod
				|| !termsCode.equals(requestedTermsCode)
				|| !termsVersion.equals(requestedTermsVersion)) {
			throw new IdempotencyKeyConflictException("동일한 멱등 키에 다른 요청 내용이 전달되었습니다.");
		}
	}

	public boolean blocksNewAttempt() {
		return status.blocksNewAttempt();
	}

	/**
	 * Checkout Session을 새로 만들 수 있는 상태인지.
	 * READY 이고 Session/Intent 식별자가 모두 없을 때만 true.
	 */
	public boolean canCreateCheckoutSession() {
		return status == PaymentStatus.READY
				&& providerSessionId == null
				&& providerIntentId == null;
	}

	private void assertProviderAmountMatches(BigDecimal providerAmount, String providerCurrencyCode) {
		if (!amount.matchesProvider(providerAmount, providerCurrencyCode)) {
			throw new PaymentAmountMismatchException("PG 결제 금액 또는 통화가 요청 정보와 일치하지 않습니다.");
		}
	}

	private void assertCanTransitionTo(PaymentStatus target) {
		if (!status.canTransitionTo(target)) {
			throw new InvalidPaymentStateTransitionException(
					"허용되지 않는 결제 상태 전이입니다. from=" + status + ", to=" + target);
		}
	}

	private PaymentStatusChange changeStatus(
			PaymentStatus target, PaymentChangeSource source, String reason) {
		assertCanTransitionTo(target);
		PaymentStatus previous = status;
		status = target;
		return new PaymentStatusChange(previous, target, source, reason);
	}

	static void requireNonNull(Object value, String name) {
		if (value == null) {
			throw new InvalidPaymentValueException(name + "은(는) 필수입니다.");
		}
	}

	static void requireText(String value, int maxLength, String name) {
		if (value == null || value.isBlank()) {
			throw new InvalidPaymentValueException(name + "은(는) 필수입니다.");
		}
		// DB(utf8mb4)는 UTF-16 길이가 아닌 문자(코드포인트) 수로 제한하므로 같은 기준으로 검증
		if (value.codePointCount(0, value.length()) > maxLength) {
			throw new InvalidPaymentValueException(name + "은(는) " + maxLength + "자를 초과할 수 없습니다.");
		}
	}

	public UUID getPaymentUuid() {
		return paymentUuid;
	}

	public UUID getTradeUuid() {
		return tradeUuid;
	}

	public UUID getBuyerUuid() {
		return buyerUuid;
	}

	public UUID getProductUuid() {
		return productUuid;
	}

	public Money getAmount() {
		return amount;
	}

	public PaymentMethod getMethod() {
		return method;
	}

	public PaymentProvider getProvider() {
		return provider;
	}

	public String getProductNameSnapshot() {
		return productNameSnapshot;
	}

	public String getTermsCode() {
		return termsCode;
	}

	public String getTermsVersion() {
		return termsVersion;
	}

	public Instant getTermsAgreedAt() {
		return termsAgreedAt;
	}

	public String getIdempotencyKey() {
		return idempotencyKey;
	}

	public PaymentStatus getStatus() {
		return status;
	}

	public String getProviderSessionId() {
		return providerSessionId;
	}

	public String getProviderIntentId() {
		return providerIntentId;
	}

	public String getProviderChargeId() {
		return providerChargeId;
	}

	public Instant getApprovedAt() {
		return approvedAt;
	}

	public Instant getFailedAt() {
		return failedAt;
	}

	public Instant getCanceledAt() {
		return canceledAt;
	}

	public String getFailureCode() {
		return failureCode;
	}

	public String getFailureReason() {
		return failureReason;
	}
}
