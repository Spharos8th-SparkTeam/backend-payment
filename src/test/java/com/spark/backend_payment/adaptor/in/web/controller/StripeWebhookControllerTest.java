package com.spark.backend_payment.adaptor.in.web.controller;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.spark.backend_payment.application.port.in.HandleStripeWebhookUseCase;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.common.error.GlobalExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

@ExtendWith(MockitoExtension.class)
class StripeWebhookControllerTest {

	@Mock
	private HandleStripeWebhookUseCase handleStripeWebhookUseCase;

	private MockMvc mockMvc;

	@BeforeEach
	void setUp() {
		mockMvc = MockMvcBuilders.standaloneSetup(new StripeWebhookController(handleStripeWebhookUseCase))
				.setControllerAdvice(new GlobalExceptionHandler())
				.build();
	}

	@Test
	@DisplayName("웹훅 수신 성공 시 200을 반환한다")
	void returnsOk() throws Exception {
		mockMvc.perform(post("/api/v1/payments/webhooks/stripe")
						.contentType(MediaType.APPLICATION_JSON)
						.header(StripeWebhookController.STRIPE_SIGNATURE_HEADER, "t=1,v1=abc")
						.content("{\"id\":\"evt_1\"}"))
				.andExpect(status().isOk());

		verify(handleStripeWebhookUseCase).handleWebhook(eq("{\"id\":\"evt_1\"}"), eq("t=1,v1=abc"));
	}

	@Test
	@DisplayName("서명 검증 실패 시 400을 반환한다")
	void returnsBadRequestOnInvalidSignature() throws Exception {
		Mockito.doThrow(new BusinessException(ErrorCode.INVALID_STRIPE_WEBHOOK_SIGNATURE))
				.when(handleStripeWebhookUseCase)
				.handleWebhook(Mockito.anyString(), Mockito.anyString());

		mockMvc.perform(post("/api/v1/payments/webhooks/stripe")
						.contentType(MediaType.APPLICATION_JSON)
						.header(StripeWebhookController.STRIPE_SIGNATURE_HEADER, "bad")
						.content("{}"))
				.andExpect(status().isBadRequest());
	}

	@Test
	@DisplayName("Stripe-Signature 헤더 누락 시 4xx 를 반환한다")
	void returnsClientErrorWhenSignatureHeaderMissing() throws Exception {
		mockMvc.perform(post("/api/v1/payments/webhooks/stripe")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"id\":\"evt_1\"}"))
				.andExpect(status().is4xxClientError());

		Mockito.verifyNoInteractions(handleStripeWebhookUseCase);
	}
}
