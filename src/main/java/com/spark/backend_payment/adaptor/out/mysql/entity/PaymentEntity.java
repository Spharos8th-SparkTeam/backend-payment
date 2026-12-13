package com.spark.backend_payment.adaptor.out.mysql.entity;

import com.spark.backend_payment.domain.model.PaymentMethod;
import com.spark.backend_payment.domain.model.PaymentProvider;
import com.spark.backend_payment.domain.model.PaymentStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@Entity
@Table(
		name = "payment",
		uniqueConstraints = {
			@UniqueConstraint(
					name = "uk_payment_provider_session",
					columnNames = {"provider_name", "provider_session_id"}),
			@UniqueConstraint(
					name = "uk_payment_provider_intent",
					columnNames = {"provider_name", "provider_intent_id"})
		})
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentEntity extends BaseEntity {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@Column(name = "payment_uuid", nullable = false, unique = true, length = 36, columnDefinition = "char(36)")
	private String paymentUuid;

	@Column(name = "trade_uuid", nullable = false, length = 36, columnDefinition = "char(36)")
	private String tradeUuid;

	@Column(name = "buyer_uuid", nullable = false, length = 36, columnDefinition = "char(36)")
	private String buyerUuid;

	@Column(name = "product_uuid", nullable = false, length = 36, columnDefinition = "char(36)")
	private String productUuid;

	@Column(name = "amount", nullable = false, precision = 12, scale = 2)
	private BigDecimal amount;

	@Column(name = "currency_code", nullable = false, length = 3, columnDefinition = "char(3)")
	private String currencyCode;

	@Enumerated(EnumType.STRING)
	@Column(name = "method_code", nullable = false, length = 20)
	private PaymentMethod methodCode;

	@Enumerated(EnumType.STRING)
	@Column(name = "status", nullable = false, length = 20)
	private PaymentStatus status;

	@Enumerated(EnumType.STRING)
	@Column(name = "provider_name", nullable = false, length = 20)
	private PaymentProvider providerName;

	@Column(name = "provider_session_id", length = 255)
	private String providerSessionId;

	@Column(name = "provider_intent_id", length = 255)
	private String providerIntentId;

	@Column(name = "provider_charge_id", length = 255)
	private String providerChargeId;

	@Column(name = "product_name_snapshot", nullable = false, length = 100)
	private String productNameSnapshot;

	@Column(name = "terms_code", nullable = false, length = 40)
	private String termsCode;

	@Column(name = "terms_version", nullable = false, length = 40)
	private String termsVersion;

	@Column(name = "terms_agreed_at", nullable = false)
	private Instant termsAgreedAt;

	@Column(name = "idempotency_key", nullable = false, unique = true, length = 120)
	private String idempotencyKey;

	@Column(name = "approved_at")
	private Instant approvedAt;

	@Column(name = "failed_at")
	private Instant failedAt;

	@Column(name = "canceled_at")
	private Instant canceledAt;

	@Column(name = "failure_code", length = 100)
	private String failureCode;

	@Column(name = "failure_reason", length = 500)
	private String failureReason;

	@Version
	@Column(name = "version", nullable = false)
	private Long version;

	public PaymentEntity(
			String paymentUuid,
			String tradeUuid,
			String buyerUuid,
			String productUuid,
			BigDecimal amount,
			String currencyCode,
			PaymentMethod methodCode,
			PaymentStatus status,
			PaymentProvider providerName,
			String providerSessionId,
			String providerIntentId,
			String providerChargeId,
			String productNameSnapshot,
			String termsCode,
			String termsVersion,
			Instant termsAgreedAt,
			String idempotencyKey,
			Instant approvedAt,
			Instant failedAt,
			Instant canceledAt,
			String failureCode,
			String failureReason) {
		this.paymentUuid = paymentUuid;
		this.tradeUuid = tradeUuid;
		this.buyerUuid = buyerUuid;
		this.productUuid = productUuid;
		this.amount = amount;
		this.currencyCode = currencyCode;
		this.methodCode = methodCode;
		this.status = status;
		this.providerName = providerName;
		this.providerSessionId = providerSessionId;
		this.providerIntentId = providerIntentId;
		this.providerChargeId = providerChargeId;
		this.productNameSnapshot = productNameSnapshot;
		this.termsCode = termsCode;
		this.termsVersion = termsVersion;
		this.termsAgreedAt = termsAgreedAt;
		this.idempotencyKey = idempotencyKey;
		this.approvedAt = approvedAt;
		this.failedAt = failedAt;
		this.canceledAt = canceledAt;
		this.failureCode = failureCode;
		this.failureReason = failureReason;
	}

	// 결제 처리 결과(상태·PG 식별자·완료/실패 시각·사유)만 반영한다.
	// id·version·createdAt·식별자·금액·멱등키 등은 변경하지 않는다.
	public void updatePaymentResult(
			PaymentStatus status,
			String providerSessionId,
			String providerIntentId,
			String providerChargeId,
			Instant approvedAt,
			Instant failedAt,
			Instant canceledAt,
			String failureCode,
			String failureReason) {
		this.status = status;
		this.providerSessionId = providerSessionId;
		this.providerIntentId = providerIntentId;
		this.providerChargeId = providerChargeId;
		this.approvedAt = approvedAt;
		this.failedAt = failedAt;
		this.canceledAt = canceledAt;
		this.failureCode = failureCode;
		this.failureReason = failureReason;
	}

	@PrePersist
	void initializeVersion() {
		if (version == null) {
			version = 0L;
		}
	}
}
