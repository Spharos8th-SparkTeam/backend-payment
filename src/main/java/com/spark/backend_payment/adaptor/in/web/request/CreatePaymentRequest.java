package com.spark.backend_payment.adaptor.in.web.request;

import com.spark.backend_payment.domain.model.PaymentMethod;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;

public record CreatePaymentRequest(
		@NotNull UUID tradeUuid,
		@NotNull PaymentMethod methodCode,
		@NotBlank String termsCode,
		@NotBlank String termsVersion,
		@NotNull Boolean termsAgreed) {

	@AssertTrue(message = "약관 동의가 필요합니다.")
	public boolean isTermsAgreedTrue() {
		return Boolean.TRUE.equals(termsAgreed);
	}
}
