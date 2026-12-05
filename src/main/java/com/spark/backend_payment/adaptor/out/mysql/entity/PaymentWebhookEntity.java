package com.spark.backend_payment.adaptor.out.mysql.entity;

import com.spark.backend_payment.domain.model.PaymentWebhookStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import java.time.Instant;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

// 웹훅 처리 Port는 추후 구현. 이번 단계에서는 테이블 매핑만 둔다.
@Getter
@Entity
@Table(name = "payment_webhook")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentWebhookEntity {

	@Id
	@Column(name = "provider_event_id", length = 255)
	private String providerEventId;

	@Column(name = "payment_uuid", length = 36, columnDefinition = "char(36)")
	private String paymentUuid;

	@Column(name = "event_type", nullable = false, length = 100)
	private String eventType;

	@Enumerated(EnumType.STRING)
	@Column(name = "status", nullable = false, length = 20)
	private PaymentWebhookStatus status;

	@Column(name = "error_message", length = 500)
	private String errorMessage;

	@Column(name = "received_at", nullable = false)
	private Instant receivedAt;

	@Column(name = "processed_at")
	private Instant processedAt;

	public PaymentWebhookEntity(
			String providerEventId,
			String paymentUuid,
			String eventType,
			PaymentWebhookStatus status,
			String errorMessage,
			Instant receivedAt,
			Instant processedAt) {
		this.providerEventId = providerEventId;
		this.paymentUuid = paymentUuid;
		this.eventType = eventType;
		this.status = status;
		this.errorMessage = errorMessage;
		this.receivedAt = receivedAt;
		this.processedAt = processedAt;
	}

	@PrePersist
	void onCreate() {
		if (receivedAt == null) {
			receivedAt = Instant.now();
		}
		if (status == null) {
			status = PaymentWebhookStatus.RECEIVED;
		}
	}
}
