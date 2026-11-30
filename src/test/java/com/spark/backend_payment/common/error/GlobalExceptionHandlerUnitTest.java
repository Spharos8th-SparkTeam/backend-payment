package com.spark.backend_payment.common.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.spark.backend_payment.common.support.CommonExceptionTestController;
import java.lang.reflect.Method;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.validation.method.MethodValidationResult;
import org.springframework.web.bind.MissingPathVariableException;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

class GlobalExceptionHandlerUnitTest {

    private TestableGlobalExceptionHandler handler;
    private ServletWebRequest webRequest;

    @BeforeEach
    void setUp() {
        handler = new TestableGlobalExceptionHandler();
        webRequest = new ServletWebRequest(new MockHttpServletRequest());
    }

    @Test
    @DisplayName("멀티파트 크기 초과 시 HTTP 413과 PAYLOAD_TOO_LARGE를 반환한다")
    void maxUploadSizeExceededPreservesContentTooLarge() {
        MaxUploadSizeExceededException exception = new MaxUploadSizeExceededException(1024);
        ErrorCode errorCode = ErrorCode.PAYLOAD_TOO_LARGE;

        ResponseEntity<Object> response = handler.exposeHandleMaxUploadSizeExceededException(
                exception, new HttpHeaders(), exception.getStatusCode(), webRequest);

        assertErrorResponse(response, errorCode, 413);
    }

    @Test
    @DisplayName("컨트롤러 입력값 검증 실패 시 HTTP 400과 INVALID_INPUT_VALUE를 반환한다")
    void handlerMethodInputValidationReturnsBadRequest() {
        HandlerMethodValidationException exception = new HandlerMethodValidationException(validationResult(false));
        ErrorCode errorCode = ErrorCode.INVALID_INPUT_VALUE;

        ResponseEntity<Object> response = handler.exposeHandleHandlerMethodValidationException(
                exception, new HttpHeaders(), exception.getStatusCode(), webRequest);

        assertErrorResponse(response, errorCode, 400);
    }

    @Test
    @DisplayName("컨트롤러 반환값 검증 실패 시 HTTP 500과 INTERNAL_SERVER_ERROR를 반환한다")
    void handlerMethodReturnValueValidationReturnsInternalServerError() {
        HandlerMethodValidationException exception = new HandlerMethodValidationException(validationResult(true));
        ErrorCode errorCode = ErrorCode.INTERNAL_SERVER_ERROR;

        ResponseEntity<Object> response = handler.exposeHandleHandlerMethodValidationException(
                exception, new HttpHeaders(), exception.getStatusCode(), webRequest);

        assertErrorResponse(response, errorCode, 500);
        ErrorResponseDTO body = (ErrorResponseDTO) response.getBody();
        assertThat(body.getMessage()).doesNotContain("Validation failure");
    }

    @Test
    @DisplayName("경로 변수 변환 후 값 누락 시 HTTP 400과 MISSING_PATH_VARIABLE을 반환한다")
    void missingPathVariableAfterConversionReturnsBadRequest() throws Exception {
        MissingPathVariableException exception = new MissingPathVariableException(
                "paymentId", pathVariableMethodParameter(), true);
        ErrorCode errorCode = ErrorCode.MISSING_PATH_VARIABLE;

        ResponseEntity<Object> response = handler.exposeHandleMissingPathVariable(
                exception, new HttpHeaders(), exception.getStatusCode(), webRequest);

        assertErrorResponse(response, errorCode, 400);
    }

    @Test
    @DisplayName("알 수 없는 4xx는 HTTP 상태를 보존하고 INVALID_REQUEST 코드를 사용한다")
    void unknownClientErrorPreservesHttpStatus() {
        ResponseEntity<Object> response = handler.exposeHandleExceptionInternal(
                new RuntimeException("fallback"),
                null,
                new HttpHeaders(),
                org.springframework.http.HttpStatus.CONFLICT,
                webRequest);

        assertErrorResponse(response, ErrorCode.INVALID_REQUEST, 409);
    }

    private MethodValidationResult validationResult(boolean forReturnValue) {
        MethodValidationResult validationResult = mock(MethodValidationResult.class);
        when(validationResult.isForReturnValue()).thenReturn(forReturnValue);
        when(validationResult.getTarget()).thenReturn(new Object());
        when(validationResult.getMethod()).thenReturn(Object.class.getMethods()[0]);
        when(validationResult.getParameterValidationResults()).thenReturn(List.of());
        when(validationResult.getCrossParameterValidationResults()).thenReturn(List.of());
        return validationResult;
    }

    private MethodParameter pathVariableMethodParameter() throws NoSuchMethodException {
        Method method = CommonExceptionTestController.class.getDeclaredMethod(
                "pathVariableMismatch", String.class);
        return new MethodParameter(method, 0);
    }

    private void assertErrorResponse(ResponseEntity<Object> response, ErrorCode errorCode, int httpStatus) {
        assertThat(response.getStatusCode().value()).isEqualTo(httpStatus);
        assertThat(response.getBody()).isInstanceOf(ErrorResponseDTO.class);

        ErrorResponseDTO body = (ErrorResponseDTO) response.getBody();
        assertThat(body.getStatus()).isEqualTo(httpStatus);
        assertThat(body.getCode()).isEqualTo(errorCode.getCode());
        assertThat(body.getMessage()).isEqualTo(errorCode.getMessage());
        assertThat(body.getTimestamp()).isNotNull();
    }

    private static final class TestableGlobalExceptionHandler extends GlobalExceptionHandler {

        ResponseEntity<Object> exposeHandleMaxUploadSizeExceededException(
                MaxUploadSizeExceededException ex,
                HttpHeaders headers,
                org.springframework.http.HttpStatusCode status,
                org.springframework.web.context.request.WebRequest request) {
            return handleMaxUploadSizeExceededException(ex, headers, status, request);
        }

        ResponseEntity<Object> exposeHandleHandlerMethodValidationException(
                HandlerMethodValidationException ex,
                HttpHeaders headers,
                org.springframework.http.HttpStatusCode status,
                org.springframework.web.context.request.WebRequest request) {
            return handleHandlerMethodValidationException(ex, headers, status, request);
        }

        ResponseEntity<Object> exposeHandleMissingPathVariable(
                MissingPathVariableException ex,
                HttpHeaders headers,
                org.springframework.http.HttpStatusCode status,
                org.springframework.web.context.request.WebRequest request) {
            return handleMissingPathVariable(ex, headers, status, request);
        }

        ResponseEntity<Object> exposeHandleExceptionInternal(
                Exception ex,
                Object body,
                HttpHeaders headers,
                org.springframework.http.HttpStatusCode status,
                org.springframework.web.context.request.WebRequest request) {
            return handleExceptionInternal(ex, body, headers, status, request);
        }
    }
}
