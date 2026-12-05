package com.spark.backend_payment.application.port.out;

import com.spark.backend_payment.domain.model.Payment;
import java.time.Instant;
import java.util.Objects;

/** 결제 조회 시 도메인과 영속 생성 시각을 함께 전달한다. */
public record PaymentLoad(Payment payment, Instant createdAt) {

	public PaymentLoad {
		Objects.requireNonNull(payment, "payment");
		Objects.requireNonNull(createdAt, "createdAt");
	}
}
