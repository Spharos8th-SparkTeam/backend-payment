package com.spark.backend_payment.adaptor.out.mysql.entity;

import com.spark.backend_payment.domain.model.PaymentChangeSource;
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
import java.time.Instant;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@Entity
@Table(name = "payment_status_log")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentStatusLogEntity {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@Column(name = "payment_uuid", nullable = false, length = 36, columnDefinition = "char(36)")
	private String paymentUuid;

	@Enumerated(EnumType.STRING)
	@Column(name = "previous_status", length = 20)
	private PaymentStatus previousStatus;

	@Enumerated(EnumType.STRING)
	@Column(name = "current_status", nullable = false, length = 20)
	private PaymentStatus currentStatus;

	@Enumerated(EnumType.STRING)
	@Column(name = "change_source", nullable = false, length = 30)
	private PaymentChangeSource changeSource;

	@Column(name = "reason", length = 500)
	private String reason;

	@Column(name = "created_at", nullable = false)
	private Instant createdAt;

	public PaymentStatusLogEntity(
			String paymentUuid,
			PaymentStatus previousStatus,
			PaymentStatus currentStatus,
			PaymentChangeSource changeSource,
			String reason) {
		this.paymentUuid = paymentUuid;
		this.previousStatus = previousStatus;
		this.currentStatus = currentStatus;
		this.changeSource = changeSource;
		this.reason = reason;
	}

	@PrePersist
	void onCreate() {
		if (createdAt == null) {
			createdAt = Instant.now();
		}
	}
}
