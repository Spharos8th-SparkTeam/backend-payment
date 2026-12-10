package com.spark.backend_payment.adaptor.in.web.controller;

import com.spark.backend_payment.application.port.in.HandleStripeWebhookUseCase;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Payment Webhooks", description = "Stripe 웹훅 API")
@RestController
@RequestMapping("/api/v1/payments/webhooks")
public class StripeWebhookController {

	public static final String STRIPE_SIGNATURE_HEADER = "Stripe-Signature";

	private final HandleStripeWebhookUseCase handleStripeWebhookUseCase;

	public StripeWebhookController(HandleStripeWebhookUseCase handleStripeWebhookUseCase) {
		this.handleStripeWebhookUseCase = handleStripeWebhookUseCase;
	}

	@Operation(
			summary = "Stripe 웹훅 수신",
			description = "Stripe-Signature로 서명 검증 후 결제 결과를 반영한다. 사용자 Access Token이 필요 없다.")
	@PostMapping("/stripe")
	public ResponseEntity<Void> handleStripeWebhook(
			@RequestHeader(STRIPE_SIGNATURE_HEADER) String stripeSignature,
			@RequestBody byte[] payload) {
		String body = payload == null ? "" : new String(payload, java.nio.charset.StandardCharsets.UTF_8);
		handleStripeWebhookUseCase.handleWebhook(body, stripeSignature);
		return ResponseEntity.ok().build();
	}
}
