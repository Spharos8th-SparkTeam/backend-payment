package com.spark.backend_payment.common.error;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.spark.backend_payment.adaptor.in.web.exception.PaymentDomainExceptionHandler;
import com.spark.backend_payment.common.support.CommonExceptionTestController;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

class GlobalExceptionHandlerTest {

    private static final String TIMESTAMP_PATTERN = "\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3}";

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();

        mockMvc = MockMvcBuilders.standaloneSetup(new CommonExceptionTestController())
                .setControllerAdvice(new GlobalExceptionHandler(), new PaymentDomainExceptionHandler())
                .setValidator(validator)
                .setMessageConverters(new JacksonJsonHttpMessageConverter())
                .build();
    }

    @Test
    @DisplayName("성공 응답은 success, timestamp, data를 포함한 공통 JSON을 반환한다")
    void successResponseMatchesCommonFormat() throws Exception {
        mockMvc.perform(get("/test/common/success"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.timestamp").exists())
                .andExpect(jsonPath("$.timestamp").value(matchesPattern(TIMESTAMP_PATTERN)))
                .andExpect(jsonPath("$.data.result").value("ok"))
                .andExpect(jsonPath("$.status").doesNotExist())
                .andExpect(jsonPath("$.code").doesNotExist())
                .andExpect(jsonPath("$.message").doesNotExist());
    }

    @Test
    @DisplayName("BusinessException 발생 시 ErrorCode의 HTTP 상태, 내부 코드, 메시지를 반환한다")
    void businessExceptionReturnsMappedErrorCode() throws Exception {
        ErrorCode errorCode = ErrorCode.NOT_FOUND;

        mockMvc.perform(get("/test/common/business-exception"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(errorCode.getHttpStatus()))
                .andExpect(jsonPath("$.code").value(errorCode.getCode()))
                .andExpect(jsonPath("$.message").value(errorCode.getMessage()))
                .andExpect(jsonPath("$.timestamp").value(matchesPattern(TIMESTAMP_PATTERN)))
                .andExpect(jsonPath("$.success").doesNotExist())
                .andExpect(jsonPath("$.trace").doesNotExist())
                .andExpect(jsonPath("$.stackTrace").doesNotExist());
    }

    @Test
    @DisplayName("Bean Validation 실패 시 HTTP 400과 INVALID_INPUT_VALUE를 반환한다")
    void beanValidationFailureReturnsBadRequest() throws Exception {
        ErrorCode errorCode = ErrorCode.INVALID_INPUT_VALUE;

        mockMvc.perform(post("/test/common/validation")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(errorCode.getHttpStatus()))
                .andExpect(jsonPath("$.code").value(errorCode.getCode()))
                .andExpect(jsonPath("$.message").value(errorCode.getMessage()))
                .andExpect(jsonPath("$.timestamp").exists());
    }

    @Test
    @DisplayName("UUID 타입 변환 실패 시 HTTP 400과 INVALID_REQUEST를 반환한다")
    void uuidTypeMismatchReturnsBadRequest() throws Exception {
        ErrorCode errorCode = ErrorCode.INVALID_REQUEST;

        mockMvc.perform(get("/test/common/type-mismatch").param("id", "not-a-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(errorCode.getHttpStatus()))
                .andExpect(jsonPath("$.code").value(errorCode.getCode()))
                .andExpect(jsonPath("$.message").value(errorCode.getMessage()))
                .andExpect(jsonPath("$.message").value(not(containsString("not-a-uuid"))));
    }

    @Test
    @DisplayName("잘못된 JSON 요청 본문은 HTTP 400과 BUSINESS_BAD_JSON을 반환한다")
    void malformedJsonReturnsBadRequest() throws Exception {
        ErrorCode errorCode = ErrorCode.BUSINESS_BAD_JSON;

        mockMvc.perform(post("/test/common/json")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{invalid-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(errorCode.getHttpStatus()))
                .andExpect(jsonPath("$.code").value(errorCode.getCode()))
                .andExpect(jsonPath("$.message").value(errorCode.getMessage()));
    }

    @Test
    @DisplayName("필수 요청 파라미터 누락 시 HTTP 400과 BUSINESS_MALFORMED_DATA를 반환한다")
    void missingRequiredParameterReturnsBadRequest() throws Exception {
        ErrorCode errorCode = ErrorCode.BUSINESS_MALFORMED_DATA;

        mockMvc.perform(get("/test/common/required-param"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(errorCode.getHttpStatus()))
                .andExpect(jsonPath("$.code").value(errorCode.getCode()))
                .andExpect(jsonPath("$.message").value(errorCode.getMessage()));
    }

    @Test
    @DisplayName("필수 요청 헤더 누락 시 HTTP 400과 BUSINESS_MALFORMED_DATA를 반환한다")
    void missingRequiredHeaderReturnsBadRequest() throws Exception {
        ErrorCode errorCode = ErrorCode.BUSINESS_MALFORMED_DATA;

        mockMvc.perform(get("/test/common/required-header"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(errorCode.getHttpStatus()))
                .andExpect(jsonPath("$.code").value(errorCode.getCode()))
                .andExpect(jsonPath("$.message").value(errorCode.getMessage()));
    }

    @Test
    @DisplayName("지원하지 않는 HTTP Method는 405와 Allow 헤더, METHOD_NOT_ALLOWED를 반환한다")
    void unsupportedMethodReturnsMethodNotAllowedWithAllowHeader() throws Exception {
        ErrorCode errorCode = ErrorCode.METHOD_NOT_ALLOWED;

        mockMvc.perform(post("/test/common/method-get-only"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().string("Allow", containsString("GET")))
                .andExpect(jsonPath("$.status").value(errorCode.getHttpStatus()))
                .andExpect(jsonPath("$.code").value(errorCode.getCode()))
                .andExpect(jsonPath("$.message").value(errorCode.getMessage()));
    }

    @Test
    @DisplayName("지원하지 않는 Content-Type은 415와 UNSUPPORTED_MEDIA_TYPE을 반환한다")
    void unsupportedMediaTypeReturnsUnsupportedMediaType() throws Exception {
        ErrorCode errorCode = ErrorCode.UNSUPPORTED_MEDIA_TYPE;

        mockMvc.perform(post("/test/common/json")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("name=test"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.status").value(errorCode.getHttpStatus()))
                .andExpect(jsonPath("$.code").value(errorCode.getCode()))
                .andExpect(jsonPath("$.message").value(errorCode.getMessage()));
    }

    @Test
    @DisplayName("결제 금액 불일치 도메인 예외는 HTTP 400과 PAYMENT_AMOUNT_MISMATCH를 반환한다")
    void paymentAmountMismatchReturnsBadRequest() throws Exception {
        ErrorCode errorCode = ErrorCode.PAYMENT_AMOUNT_MISMATCH;

        mockMvc.perform(get("/test/common/payment-amount-mismatch"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(errorCode.getHttpStatus()))
                .andExpect(jsonPath("$.code").value(errorCode.getCode()))
                .andExpect(jsonPath("$.message").value(errorCode.getMessage()));
    }

    @Test
    @DisplayName("결제 상태 전이 거절 도메인 예외는 HTTP 409와 INVALID_PAYMENT_STATE를 반환한다")
    void invalidPaymentStateReturnsConflict() throws Exception {
        ErrorCode errorCode = ErrorCode.INVALID_PAYMENT_STATE;

        mockMvc.perform(get("/test/common/invalid-payment-state"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(errorCode.getHttpStatus()))
                .andExpect(jsonPath("$.code").value(errorCode.getCode()))
                .andExpect(jsonPath("$.message").value(errorCode.getMessage()));
    }

    @Test
    @DisplayName("그 외 결제 도메인 예외는 HTTP 400과 INVALID_PAYMENT_REQUEST를 반환한다")
    void paymentDomainExceptionReturnsInvalidPaymentRequest() throws Exception {
        ErrorCode errorCode = ErrorCode.INVALID_PAYMENT_REQUEST;

        mockMvc.perform(get("/test/common/payment-domain-exception"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(errorCode.getHttpStatus()))
                .andExpect(jsonPath("$.code").value(errorCode.getCode()))
                .andExpect(jsonPath("$.message").value(errorCode.getMessage()));
    }

    @Test
    @DisplayName("예상하지 못한 예외는 HTTP 500을 반환하고 내부 민감 정보를 노출하지 않는다")
    void unexpectedExceptionReturnsInternalServerErrorWithoutSensitiveDetails() throws Exception {
        ErrorCode errorCode = ErrorCode.INTERNAL_SERVER_ERROR;

        mockMvc.perform(get("/test/common/unexpected"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.status").value(errorCode.getHttpStatus()))
                .andExpect(jsonPath("$.code").value(errorCode.getCode()))
                .andExpect(jsonPath("$.message").value(errorCode.getMessage()))
                .andExpect(jsonPath("$.message").value(not(containsString("password"))))
                .andExpect(jsonPath("$.message").value(not(containsString("secret-value"))))
                .andExpect(jsonPath("$.trace").doesNotExist())
                .andExpect(jsonPath("$.stackTrace").doesNotExist())
                .andExpect(jsonPath("$.exception").doesNotExist());
    }

    @Test
    @DisplayName("경로 변수 선언 불일치 시 HTTP 500과 INTERNAL_SERVER_ERROR를 반환한다")
    void pathVariableDeclarationMismatchReturnsInternalServerError() throws Exception {
        ErrorCode errorCode = ErrorCode.INTERNAL_SERVER_ERROR;

        mockMvc.perform(get("/test/common/path-variable-mismatch/123"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.status").value(errorCode.getHttpStatus()))
                .andExpect(jsonPath("$.code").value(errorCode.getCode()))
                .andExpect(jsonPath("$.message").value(errorCode.getMessage()))
                .andExpect(jsonPath("$.timestamp").value(matchesPattern(TIMESTAMP_PATTERN)));
    }
}
