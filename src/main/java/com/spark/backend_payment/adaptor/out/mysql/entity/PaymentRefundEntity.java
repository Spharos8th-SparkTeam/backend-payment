package com.spark.backend_payment.adaptor.out.mysql.entity;

import com.spark.backend_payment.domain.model.RefundStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@Entity
@Table(name = "payment_refund")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentRefundEntity {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@Column(name = "refund_uuid", nullable = false, unique = true, length = 36, columnDefinition = "char(36)")
	private String refundUuid;

	@Column(name = "payment_uuid", nullable = false, length = 36, columnDefinition = "char(36)")
	private String paymentUuid;

	@Column(name = "amount", nullable = false, precision = 12, scale = 2)
	private BigDecimal amount;

	@Column(name = "currency_code", nullable = false, length = 3, columnDefinition = "char(3)")
	private String currencyCode;

	@Enumerated(EnumType.STRING)
	@Column(name = "status", nullable = false, length = 20)
	private RefundStatus status;

	@Column(name = "reason", nullable = false, length = 500)
	private String reason;

	@Column(name = "provider_refund_id", unique = true, length = 255)
	private String providerRefundId;

	@Column(name = "idempotency_key", nullable = false, unique = true, length = 120)
	private String idempotencyKey;

	@Column(name = "failure_reason", length = 500)
	private String failureReason;

	@Column(name = "completed_at")
	private Instant completedAt;

	@Column(name = "created_at", nullable = false)
	private Instant createdAt;

	@Column(name = "updated_at", nullable = false)
	private Instant updatedAt;

	public PaymentRefundEntity(
			String refundUuid,
			String paymentUuid,
			BigDecimal amount,
			String currencyCode,
			RefundStatus status,
			String reason,
			String providerRefundId,
			String idempotencyKey,
			String failureReason,
			Instant completedAt) {
		this.refundUuid = refundUuid;
		this.paymentUuid = paymentUuid;
		this.amount = amount;
		this.currencyCode = currencyCode;
		this.status = status;
		this.reason = reason;
		this.providerRefundId = providerRefundId;
		this.idempotencyKey = idempotencyKey;
		this.failureReason = failureReason;
		this.completedAt = completedAt;
	}

	// 환불 처리 결과(상태·PG 환불 식별자·실패 사유·완료 시각)만 반영한다.
	// id·createdAt·식별자·금액·사유·멱등키는 변경하지 않는다.
	public void updateRefundResult(
			RefundStatus status, String providerRefundId, String failureReason, Instant completedAt) {
		this.status = status;
		this.providerRefundId = providerRefundId;
		this.failureReason = failureReason;
		this.completedAt = completedAt;
	}

	@PrePersist
	void onCreate() {
		Instant now = Instant.now();
		if (createdAt == null) {
			createdAt = now;
		}
		updatedAt = now;
	}

	@PreUpdate
	void onUpdate() {
		updatedAt = Instant.now();
	}
}
