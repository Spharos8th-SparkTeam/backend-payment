package com.spark.backend_payment.domain.model;

import java.util.Objects;

// payment_status_log에 같은 트랜잭션으로 기록할 상태 변경 내용 (최초 생성은 previousStatus가 null)
public record PaymentStatusChange(
		PaymentStatus previousStatus,
		PaymentStatus currentStatus,
		PaymentChangeSource changeSource,
		String reason) {

	public PaymentStatusChange {
		Objects.requireNonNull(currentStatus, "currentStatus");
		Objects.requireNonNull(changeSource, "changeSource");
	}
}
