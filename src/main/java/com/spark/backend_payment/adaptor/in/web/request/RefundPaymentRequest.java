package com.spark.backend_payment.adaptor.in.web.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record RefundPaymentRequest(
		@NotBlank(message = "환불 사유는 필수입니다.")
				@Size(max = 500, message = "환불 사유는 500자를 초과할 수 없습니다.")
				String reason) {}
