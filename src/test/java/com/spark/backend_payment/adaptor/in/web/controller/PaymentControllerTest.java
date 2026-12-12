package com.spark.backend_payment.adaptor.in.web.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.matchesPattern;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.spark.backend_payment.adaptor.in.web.auth.LoginMember;
import com.spark.backend_payment.adaptor.in.web.exception.PaymentDomainExceptionHandler;
import com.spark.backend_payment.application.port.in.CancelPaymentResult;
import com.spark.backend_payment.application.port.in.CancelPaymentUseCase;
import com.spark.backend_payment.application.port.in.CreatePaymentResult;
import com.spark.backend_payment.application.port.in.CreatePaymentUseCase;
import com.spark.backend_payment.application.port.in.CreatePaymentUseCase.CreatePaymentCommand;
import com.spark.backend_payment.application.port.in.GetPaymentDetailUseCase;
import com.spark.backend_payment.application.port.in.GetRefundDetailUseCase;
import com.spark.backend_payment.application.port.in.PaymentDetailResult;
import com.spark.backend_payment.application.port.in.RefundDetailResult;
import com.spark.backend_payment.application.port.in.RefundPaymentResult;
import com.spark.backend_payment.application.port.in.RefundPaymentUseCase;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.common.error.GlobalExceptionHandler;
import com.spark.backend_payment.domain.exception.ActivePaymentExistsException;
import com.spark.backend_payment.domain.exception.PaymentAccessDeniedException;
import com.spark.backend_payment.domain.model.PaymentMethod;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

@ExtendWith(MockitoExtension.class)
class PaymentControllerTest {

	private static final String TIMESTAMP_PATTERN = "\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3}";
	private static final UUID PAYMENT_UUID = UUID.fromString("11111111-1111-1111-1111-111111111111");
	private static final UUID MEMBER_UUID = UUID.fromString("33333333-3333-3333-3333-333333333333");
	private static final UUID TRADE_UUID = UUID.fromString("22222222-2222-2222-2222-222222222222");
	private static final UUID REFUND_UUID = UUID.fromString("55555555-5555-5555-5555-555555555555");
	private static final String IDEMPOTENCY_KEY = "idem-create-1";
	private static final String REFUND_IDEMPOTENCY_KEY = "idem-refund-1";
	private static final String INTERNAL_TOKEN = "internal-token";
	private static final String CREATE_PAYMENT_BODY =
			"""
			{
			  "tradeUuid": "%s",
			  "methodCode": "CARD",
			  "termsCode": "PURCHASE_TERMS",
			  "termsVersion": "v1",
			  "termsAgreed": true
			}
			"""
					.formatted(TRADE_UUID);
	private static final String REFUND_PAYMENT_BODY =
			"""
			{
			  "reason": "단순 변심"
			}
			""";

	@Mock
	private GetPaymentDetailUseCase getPaymentDetailUseCase;

	@Mock
	private CreatePaymentUseCase createPaymentUseCase;

	@Mock
	private CancelPaymentUseCase cancelPaymentUseCase;

	@Mock
	private RefundPaymentUseCase refundPaymentUseCase;

	@Mock
	private GetRefundDetailUseCase getRefundDetailUseCase;

	@Mock
	private LoginMember loginMember;

	private MockMvc mockMvc;

	@BeforeEach
	void setUp() {
		LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
		validator.afterPropertiesSet();
		mockMvc = MockMvcBuilders.standaloneSetup(
						new PaymentController(
								getPaymentDetailUseCase,
								createPaymentUseCase,
								cancelPaymentUseCase,
								refundPaymentUseCase,
								getRefundDetailUseCase,
								loginMember))
				.setControllerAdvice(new GlobalExceptionHandler(), new PaymentDomainExceptionHandler())
				.setValidator(validator)
				.setMessageConverters(new JacksonJsonHttpMessageConverter())
				.build();
	}

	@Test
	@DisplayName("정상 인증 후 ApiResponse로 결제 상세를 반환한다")
	void returnsWrappedPaymentDetail() throws Exception {
		when(loginMember.requireMatching(MEMBER_UUID)).thenReturn(MEMBER_UUID);
		when(getPaymentDetailUseCase.getPaymentDetail(eq(PAYMENT_UUID), eq(MEMBER_UUID), any(Instant.class)))
				.thenReturn(sampleResult());

		mockMvc.perform(get("/api/v1/payments/{paymentUuid}", PAYMENT_UUID)
						.header(LoginMember.MEMBER_UUID_HEADER, MEMBER_UUID.toString()))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.success").value(true))
				.andExpect(jsonPath("$.timestamp").value(matchesPattern(TIMESTAMP_PATTERN)))
				.andExpect(jsonPath("$.data.paymentUuid").value(PAYMENT_UUID.toString()))
				.andExpect(jsonPath("$.data.productName").value("상품"))
				.andExpect(jsonPath("$.data.amount").value(25.00))
				.andExpect(jsonPath("$.data.currencyCode").value("USD"))
				.andExpect(jsonPath("$.data.methodCode").value("CARD"))
				.andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
				.andExpect(jsonPath("$.data.providerIntentId").doesNotExist())
				.andExpect(jsonPath("$.data.clientSecret").doesNotExist());
	}

	@Test
	@DisplayName("존재하지 않는 결제는 NOT_FOUND를 반환한다")
	void missingPaymentReturnsNotFound() throws Exception {
		when(loginMember.requireMatching(MEMBER_UUID)).thenReturn(MEMBER_UUID);
		when(getPaymentDetailUseCase.getPaymentDetail(eq(PAYMENT_UUID), eq(MEMBER_UUID), any(Instant.class)))
				.thenThrow(new BusinessException(ErrorCode.NOT_FOUND));

		mockMvc.perform(get("/api/v1/payments/{paymentUuid}", PAYMENT_UUID)
						.header(LoginMember.MEMBER_UUID_HEADER, MEMBER_UUID.toString()))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value(ErrorCode.NOT_FOUND.getCode()))
				.andExpect(jsonPath("$.message").value(ErrorCode.NOT_FOUND.getMessage()));
	}

	@Test
	@DisplayName("다른 회원 결제 조회는 PAYMENT_ACCESS_DENIED를 반환한다")
	void accessDeniedReturnsForbidden() throws Exception {
		when(loginMember.requireMatching(MEMBER_UUID)).thenReturn(MEMBER_UUID);
		when(getPaymentDetailUseCase.getPaymentDetail(eq(PAYMENT_UUID), eq(MEMBER_UUID), any(Instant.class)))
				.thenThrow(new PaymentAccessDeniedException("denied"));

		mockMvc.perform(get("/api/v1/payments/{paymentUuid}", PAYMENT_UUID)
						.header(LoginMember.MEMBER_UUID_HEADER, MEMBER_UUID.toString()))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.code").value(ErrorCode.PAYMENT_ACCESS_DENIED.getCode()))
				.andExpect(jsonPath("$.message").value(ErrorCode.PAYMENT_ACCESS_DENIED.getMessage()));
	}

	@Test
	@DisplayName("내부 인증 실패 시 UseCase를 호출하지 않고 UNAUTHORIZED를 반환한다")
	void unauthorizedDoesNotCallUseCase() throws Exception {
		when(loginMember.requireMatching(MEMBER_UUID))
				.thenThrow(new BusinessException(ErrorCode.UNAUTHORIZED));

		mockMvc.perform(get("/api/v1/payments/{paymentUuid}", PAYMENT_UUID)
						.header(LoginMember.MEMBER_UUID_HEADER, MEMBER_UUID.toString()))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));

		verify(getPaymentDetailUseCase, never()).getPaymentDetail(any(), any(), any());
	}

	@Test
	@DisplayName("헤더 UUID와 내부 토큰 불일치 시 UseCase를 호출하지 않고 FORBIDDEN을 반환한다")
	void forbiddenDoesNotCallUseCase() throws Exception {
		when(loginMember.requireMatching(MEMBER_UUID))
				.thenThrow(new BusinessException(ErrorCode.FORBIDDEN));

		mockMvc.perform(get("/api/v1/payments/{paymentUuid}", PAYMENT_UUID)
						.header(LoginMember.MEMBER_UUID_HEADER, MEMBER_UUID.toString()))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));

		verify(getPaymentDetailUseCase, never()).getPaymentDetail(any(), any(), any());
	}

	@Test
	@DisplayName("필수 회원 UUID 헤더가 없으면 400을 반환한다")
	void missingMemberHeaderReturnsBadRequest() throws Exception {
		mockMvc.perform(get("/api/v1/payments/{paymentUuid}", PAYMENT_UUID))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value(ErrorCode.BUSINESS_MALFORMED_DATA.getCode()));

		verify(loginMember, never()).requireMatching(any());
		verify(getPaymentDetailUseCase, never()).getPaymentDetail(any(), any(), any());
	}

	@Test
	@DisplayName("잘못된 결제 UUID는 400을 반환한다")
	void invalidPaymentUuidReturnsBadRequest() throws Exception {
		mockMvc.perform(get("/api/v1/payments/{paymentUuid}", "not-a-uuid")
						.header(LoginMember.MEMBER_UUID_HEADER, MEMBER_UUID.toString()))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value(ErrorCode.INVALID_REQUEST.getCode()));

		verify(loginMember, never()).requireMatching(any());
		verify(getPaymentDetailUseCase, never()).getPaymentDetail(any(), any(), any());
	}

	@Test
	@DisplayName("잘못된 회원 UUID 헤더는 400을 반환한다")
	void invalidMemberUuidReturnsBadRequest() throws Exception {
		mockMvc.perform(get("/api/v1/payments/{paymentUuid}", PAYMENT_UUID)
						.header(LoginMember.MEMBER_UUID_HEADER, "not-a-uuid"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value(ErrorCode.INVALID_REQUEST.getCode()));

		verify(loginMember, never()).requireMatching(any());
		verify(getPaymentDetailUseCase, never()).getPaymentDetail(any(), any(), any());
	}

	@Test
	@DisplayName("결제 요청 생성 성공 시 201과 checkoutUrl을 반환한다")
	void createsPaymentAndReturnsCheckoutUrl() throws Exception {
		when(loginMember.requireMatching(MEMBER_UUID)).thenReturn(MEMBER_UUID);
		when(createPaymentUseCase.createPayment(any(CreatePaymentCommand.class)))
				.thenReturn(sampleCreateResult(false));

		mockMvc.perform(post("/api/v1/payments")
						.header(LoginMember.MEMBER_UUID_HEADER, MEMBER_UUID.toString())
						.header(LoginMember.INTERNAL_TOKEN_HEADER, INTERNAL_TOKEN)
						.header(PaymentController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
						.contentType(MediaType.APPLICATION_JSON)
						.content(CREATE_PAYMENT_BODY))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.success").value(true))
				.andExpect(jsonPath("$.data.paymentUuid").value(PAYMENT_UUID.toString()))
				.andExpect(jsonPath("$.data.tradeUuid").value(TRADE_UUID.toString()))
				.andExpect(jsonPath("$.data.checkoutUrl")
						.value("https://checkout.stripe.com/c/pay/cs_test_1"))
				.andExpect(jsonPath("$.data.status").value("PROCESSING"));

		ArgumentCaptor<CreatePaymentCommand> captor = ArgumentCaptor.forClass(CreatePaymentCommand.class);
		verify(createPaymentUseCase).createPayment(captor.capture());
		CreatePaymentCommand command = captor.getValue();
		assertThatCommand(command);
	}

	@Test
	@DisplayName("멱등 재사용 응답은 200을 반환한다")
	void reusedPaymentReturnsOk() throws Exception {
		when(loginMember.requireMatching(MEMBER_UUID)).thenReturn(MEMBER_UUID);
		when(createPaymentUseCase.createPayment(any(CreatePaymentCommand.class)))
				.thenReturn(sampleCreateResult(true));

		mockMvc.perform(post("/api/v1/payments")
						.header(LoginMember.MEMBER_UUID_HEADER, MEMBER_UUID.toString())
						.header(LoginMember.INTERNAL_TOKEN_HEADER, INTERNAL_TOKEN)
						.header(PaymentController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
						.contentType(MediaType.APPLICATION_JSON)
						.content(CREATE_PAYMENT_BODY))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.checkoutUrl")
						.value("https://checkout.stripe.com/c/pay/cs_test_1"));
	}

	@Test
	@DisplayName("내부 토큰이 없으면 결제 요청 UseCase를 호출하지 않고 UNAUTHORIZED를 반환한다")
	void createPaymentWithoutInternalTokenReturnsUnauthorized() throws Exception {
		when(loginMember.requireMatching(MEMBER_UUID)).thenReturn(MEMBER_UUID);

		mockMvc.perform(post("/api/v1/payments")
						.header(LoginMember.MEMBER_UUID_HEADER, MEMBER_UUID.toString())
						.header(PaymentController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
						.contentType(MediaType.APPLICATION_JSON)
						.content(CREATE_PAYMENT_BODY))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));

		verify(createPaymentUseCase, never()).createPayment(any());
	}

	@Test
	@DisplayName("약관 미동의 요청은 400을 반환한다")
	void createPaymentWithoutTermsAgreementReturnsBadRequest() throws Exception {
		mockMvc.perform(post("/api/v1/payments")
						.header(LoginMember.MEMBER_UUID_HEADER, MEMBER_UUID.toString())
						.header(LoginMember.INTERNAL_TOKEN_HEADER, INTERNAL_TOKEN)
						.header(PaymentController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
						.contentType(MediaType.APPLICATION_JSON)
						.content(
								"""
								{
								  "tradeUuid": "%s",
								  "methodCode": "CARD",
								  "termsCode": "PURCHASE_TERMS",
								  "termsVersion": "v1",
								  "termsAgreed": false
								}
								"""
										.formatted(TRADE_UUID)))
				.andExpect(status().isBadRequest());

		verify(createPaymentUseCase, never()).createPayment(any());
	}

	@Test
	@DisplayName("종료된 동일 키 재요청은 HTTP 409와 PAYMENT_RETRY_WITH_NEW_KEY를 반환한다")
	void createPaymentRetryWithNewKeyReturnsConflict() throws Exception {
		when(loginMember.requireMatching(MEMBER_UUID)).thenReturn(MEMBER_UUID);
		when(createPaymentUseCase.createPayment(any(CreatePaymentCommand.class)))
				.thenThrow(new BusinessException(ErrorCode.PAYMENT_RETRY_WITH_NEW_KEY));

		mockMvc.perform(post("/api/v1/payments")
						.header(LoginMember.MEMBER_UUID_HEADER, MEMBER_UUID.toString())
						.header(LoginMember.INTERNAL_TOKEN_HEADER, INTERNAL_TOKEN)
						.header(PaymentController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
						.contentType(MediaType.APPLICATION_JSON)
						.content(CREATE_PAYMENT_BODY))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.status").value(409))
				.andExpect(jsonPath("$.code").value(4905))
				.andExpect(jsonPath("$.message")
						.value("종료된 결제입니다. 새로운 멱등 키로 다시 시도해 주세요."));
	}

	@Test
	@DisplayName("활성 결제 중복은 ACTIVE_PAYMENT_EXISTS를 반환한다")
	void createPaymentActiveExistsReturnsConflict() throws Exception {
		when(loginMember.requireMatching(MEMBER_UUID)).thenReturn(MEMBER_UUID);
		when(createPaymentUseCase.createPayment(any(CreatePaymentCommand.class)))
				.thenThrow(new ActivePaymentExistsException("active payment exists"));

		mockMvc.perform(post("/api/v1/payments")
						.header(LoginMember.MEMBER_UUID_HEADER, MEMBER_UUID.toString())
						.header(LoginMember.INTERNAL_TOKEN_HEADER, INTERNAL_TOKEN)
						.header(PaymentController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
						.contentType(MediaType.APPLICATION_JSON)
						.content(CREATE_PAYMENT_BODY))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value(ErrorCode.ACTIVE_PAYMENT_EXISTS.getCode()));
	}

	@Test
	@DisplayName("결제 취소 성공 시 200과 CancelPaymentResponse를 반환한다")
	void cancelsPaymentAndReturnsOk() throws Exception {
		when(loginMember.requireMatching(MEMBER_UUID)).thenReturn(MEMBER_UUID);
		when(cancelPaymentUseCase.cancelPayment(PAYMENT_UUID, MEMBER_UUID))
				.thenReturn(new CancelPaymentResult(
						PAYMENT_UUID, "CANCELED", Instant.parse("2026-01-01T01:00:00Z")));

		mockMvc.perform(post("/api/v1/payments/{paymentUuid}/cancel", PAYMENT_UUID)
						.header(LoginMember.MEMBER_UUID_HEADER, MEMBER_UUID.toString()))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.success").value(true))
				.andExpect(jsonPath("$.timestamp").value(matchesPattern(TIMESTAMP_PATTERN)))
				.andExpect(jsonPath("$.data.paymentUuid").value(PAYMENT_UUID.toString()))
				.andExpect(jsonPath("$.data.status").value("CANCELED"))
				.andExpect(jsonPath("$.data.canceledAt").exists());

		verify(cancelPaymentUseCase).cancelPayment(PAYMENT_UUID, MEMBER_UUID);
	}

	@Test
	@DisplayName("결제 취소 접근 거부는 PAYMENT_ACCESS_DENIED를 반환한다")
	void cancelAccessDeniedReturnsForbidden() throws Exception {
		when(loginMember.requireMatching(MEMBER_UUID)).thenReturn(MEMBER_UUID);
		when(cancelPaymentUseCase.cancelPayment(PAYMENT_UUID, MEMBER_UUID))
				.thenThrow(new PaymentAccessDeniedException("denied"));

		mockMvc.perform(post("/api/v1/payments/{paymentUuid}/cancel", PAYMENT_UUID)
						.header(LoginMember.MEMBER_UUID_HEADER, MEMBER_UUID.toString()))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.code").value(ErrorCode.PAYMENT_ACCESS_DENIED.getCode()));
	}

	@Test
	@DisplayName("결제 환불 성공 시 200과 RefundPaymentResponse를 반환한다")
	void refundsPaymentAndReturnsOk() throws Exception {
		when(loginMember.requireMatching(MEMBER_UUID)).thenReturn(MEMBER_UUID);
		when(refundPaymentUseCase.refundPayment(
						PAYMENT_UUID, MEMBER_UUID, "단순 변심", REFUND_IDEMPOTENCY_KEY))
				.thenReturn(new RefundPaymentResult(
						PAYMENT_UUID,
						REFUND_UUID,
						"REFUNDED",
						"SUCCEEDED",
						new BigDecimal("25.00"),
						"USD",
						Instant.parse("2026-01-01T02:00:00Z")));

		mockMvc.perform(post("/api/v1/payments/{paymentUuid}/refund", PAYMENT_UUID)
						.header(LoginMember.MEMBER_UUID_HEADER, MEMBER_UUID.toString())
						.header(PaymentController.IDEMPOTENCY_KEY_HEADER, REFUND_IDEMPOTENCY_KEY)
						.contentType(MediaType.APPLICATION_JSON)
						.content(REFUND_PAYMENT_BODY))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.success").value(true))
				.andExpect(jsonPath("$.data.paymentUuid").value(PAYMENT_UUID.toString()))
				.andExpect(jsonPath("$.data.refundUuid").value(REFUND_UUID.toString()))
				.andExpect(jsonPath("$.data.paymentStatus").value("REFUNDED"))
				.andExpect(jsonPath("$.data.refundStatus").value("SUCCEEDED"))
				.andExpect(jsonPath("$.data.amount").value(25.00))
				.andExpect(jsonPath("$.data.currencyCode").value("USD"));

		verify(refundPaymentUseCase)
				.refundPayment(PAYMENT_UUID, MEMBER_UUID, "단순 변심", REFUND_IDEMPOTENCY_KEY);
	}

	@Test
	@DisplayName("정상 인증 후 ApiResponse로 환불 상세를 반환한다")
	void returnsWrappedRefundDetail() throws Exception {
		when(loginMember.requireMatching(MEMBER_UUID)).thenReturn(MEMBER_UUID);
		when(getRefundDetailUseCase.getRefundDetail(PAYMENT_UUID, MEMBER_UUID))
				.thenReturn(sampleRefundDetailResult());

		mockMvc.perform(get("/api/v1/payments/{paymentUuid}/refund", PAYMENT_UUID)
						.header(LoginMember.MEMBER_UUID_HEADER, MEMBER_UUID.toString()))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.success").value(true))
				.andExpect(jsonPath("$.timestamp").value(matchesPattern(TIMESTAMP_PATTERN)))
				.andExpect(jsonPath("$.data.refundUuid").value(REFUND_UUID.toString()))
				.andExpect(jsonPath("$.data.paymentUuid").value(PAYMENT_UUID.toString()))
				.andExpect(jsonPath("$.data.refundAmount").value(25.00))
				.andExpect(jsonPath("$.data.currencyCode").value("USD"))
				.andExpect(jsonPath("$.data.refundStatus").value("SUCCEEDED"))
				.andExpect(jsonPath("$.data.reason").value("단순 변심"))
				.andExpect(jsonPath("$.data.requestedAt").exists())
				.andExpect(jsonPath("$.data.refundedAt").exists())
				.andExpect(jsonPath("$.data.failureReason").doesNotExist())
				.andExpect(jsonPath("$.data.providerRefundId").doesNotExist())
				.andExpect(jsonPath("$.data.idempotencyKey").doesNotExist())
				.andExpect(jsonPath("$.data.id").doesNotExist());
	}

	@Test
	@DisplayName("환불 상세 조회 시 내부 인증 실패는 UseCase를 호출하지 않는다")
	void refundDetailUnauthorizedDoesNotCallUseCase() throws Exception {
		when(loginMember.requireMatching(MEMBER_UUID))
				.thenThrow(new BusinessException(ErrorCode.UNAUTHORIZED));

		mockMvc.perform(get("/api/v1/payments/{paymentUuid}/refund", PAYMENT_UUID)
						.header(LoginMember.MEMBER_UUID_HEADER, MEMBER_UUID.toString()))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));

		verify(getRefundDetailUseCase, never()).getRefundDetail(any(), any());
	}

	@Test
	@DisplayName("존재하지 않는 환불은 NOT_FOUND를 반환한다")
	void missingRefundDetailReturnsNotFound() throws Exception {
		when(loginMember.requireMatching(MEMBER_UUID)).thenReturn(MEMBER_UUID);
		when(getRefundDetailUseCase.getRefundDetail(PAYMENT_UUID, MEMBER_UUID))
				.thenThrow(new BusinessException(ErrorCode.NOT_FOUND));

		mockMvc.perform(get("/api/v1/payments/{paymentUuid}/refund", PAYMENT_UUID)
						.header(LoginMember.MEMBER_UUID_HEADER, MEMBER_UUID.toString()))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value(ErrorCode.NOT_FOUND.getCode()));
	}

	@Test
	@DisplayName("다른 회원 환불 조회는 PAYMENT_ACCESS_DENIED를 반환한다")
	void refundDetailAccessDeniedReturnsForbidden() throws Exception {
		when(loginMember.requireMatching(MEMBER_UUID)).thenReturn(MEMBER_UUID);
		when(getRefundDetailUseCase.getRefundDetail(PAYMENT_UUID, MEMBER_UUID))
				.thenThrow(new PaymentAccessDeniedException("denied"));

		mockMvc.perform(get("/api/v1/payments/{paymentUuid}/refund", PAYMENT_UUID)
						.header(LoginMember.MEMBER_UUID_HEADER, MEMBER_UUID.toString()))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.code").value(ErrorCode.PAYMENT_ACCESS_DENIED.getCode()));
	}

	@Test
	@DisplayName("환불 reason 누락은 400을 반환한다")
	void refundMissingReasonReturnsBadRequest() throws Exception {
		mockMvc.perform(post("/api/v1/payments/{paymentUuid}/refund", PAYMENT_UUID)
						.header(LoginMember.MEMBER_UUID_HEADER, MEMBER_UUID.toString())
						.header(PaymentController.IDEMPOTENCY_KEY_HEADER, REFUND_IDEMPOTENCY_KEY)
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{ "reason": " " }
								"""))
				.andExpect(status().isBadRequest());

		verify(refundPaymentUseCase, never()).refundPayment(any(), any(), any(), any());
	}

	@Test
	@DisplayName("미지원 결제 수단은 INVALID_PAYMENT_REQUEST(400)를 반환한다")
	void createPaymentUnsupportedMethodReturnsBadRequest() throws Exception {
		when(loginMember.requireMatching(MEMBER_UUID)).thenReturn(MEMBER_UUID);
		when(createPaymentUseCase.createPayment(any(CreatePaymentCommand.class)))
				.thenThrow(new BusinessException(ErrorCode.INVALID_PAYMENT_REQUEST));

		mockMvc.perform(post("/api/v1/payments")
						.header(LoginMember.MEMBER_UUID_HEADER, MEMBER_UUID.toString())
						.header(LoginMember.INTERNAL_TOKEN_HEADER, INTERNAL_TOKEN)
						.header(PaymentController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
						.contentType(MediaType.APPLICATION_JSON)
						.content(
								"""
								{
								  "tradeUuid": "%s",
								  "methodCode": "PAYPAL",
								  "termsCode": "PURCHASE_TERMS",
								  "termsVersion": "v1",
								  "termsAgreed": true
								}
								"""
										.formatted(TRADE_UUID)))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value(ErrorCode.INVALID_PAYMENT_REQUEST.getCode()));
	}

	private static void assertThatCommand(CreatePaymentCommand command) {
		assertThat(command.buyerUuid()).isEqualTo(MEMBER_UUID);
		assertThat(command.internalToken()).isEqualTo(INTERNAL_TOKEN);
		assertThat(command.idempotencyKey()).isEqualTo(IDEMPOTENCY_KEY);
		assertThat(command.tradeUuid()).isEqualTo(TRADE_UUID);
		assertThat(command.method()).isEqualTo(PaymentMethod.CARD);
		assertThat(command.termsCode()).isEqualTo("PURCHASE_TERMS");
		assertThat(command.termsVersion()).isEqualTo("v1");
		assertThat(command.termsAgreed()).isTrue();
	}

	private static CreatePaymentResult sampleCreateResult(boolean reused) {
		return new CreatePaymentResult(
				PAYMENT_UUID,
				TRADE_UUID,
				new BigDecimal("25.00"),
				"USD",
				"PROCESSING",
				"https://checkout.stripe.com/c/pay/cs_test_1",
				reused);
	}

	private static RefundDetailResult sampleRefundDetailResult() {
		return new RefundDetailResult(
				REFUND_UUID,
				PAYMENT_UUID,
				new BigDecimal("25.00"),
				"USD",
				"SUCCEEDED",
				"단순 변심",
				Instant.parse("2026-01-01T02:00:00Z"),
				Instant.parse("2026-01-01T02:01:00Z"));
	}

	private static PaymentDetailResult sampleResult() {
		return new PaymentDetailResult(
				PAYMENT_UUID,
				UUID.fromString("22222222-2222-2222-2222-222222222222"),
				UUID.fromString("44444444-4444-4444-4444-444444444444"),
				"상품",
				new BigDecimal("25.00"),
				"USD",
				"CARD",
				"SUCCEEDED",
				Instant.parse("2026-01-01T00:00:00Z"),
				Instant.parse("2026-01-01T00:01:00Z"),
				null,
				null);
	}
}
