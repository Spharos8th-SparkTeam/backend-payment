package com.spark.backend_payment.common.error;

import jakarta.validation.ConstraintViolationException;
import java.time.LocalDateTime;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingPathVariableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import org.springframework.web.servlet.resource.NoResourceFoundException;

// 최후 공통 예외 처리. 도메인 예외 매핑은 PaymentDomainExceptionHandler가 담당한다.
@Slf4j
@Order(Ordered.LOWEST_PRECEDENCE)
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ErrorResponseDTO> handleBusinessException(BusinessException ex) {
        ErrorCode errorCode = ex.getErrorCode();
        log.warn("비즈니스 예외. type={}, code={}, status={}",
            ex.getClass().getSimpleName(),
            errorCode.getCode(),
            errorCode.getHttpStatus());
        return buildErrorResponse(errorCode);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ErrorResponseDTO> handleConstraintViolationException(ConstraintViolationException ex) {
        log.warn("요청 값 검증 실패");
        return buildErrorResponse(ErrorCode.INVALID_INPUT_VALUE);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponseDTO> handleUnexpectedException(Exception ex) {
        ErrorCode errorCode = ErrorCode.INTERNAL_SERVER_ERROR;

        log.error(
                "예상하지 못한 서버 내부 오류. type={}, code={}, status={}, message={}",
                ex.getClass().getSimpleName(),
                errorCode.getCode(),
                errorCode.getHttpStatus(),
                ex.getMessage(),
                ex);

        return buildErrorResponse(errorCode);
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            MethodArgumentNotValidException ex,
            HttpHeaders headers,
            HttpStatusCode status,
            WebRequest request) {
        log.warn("요청 본문 검증 실패. fieldErrorCount={}", ex.getBindingResult().getErrorCount());
        return buildErrorResponseObject(ErrorCode.INVALID_INPUT_VALUE, headers, status);
    }

    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(
            HandlerMethodValidationException ex,
            HttpHeaders headers,
            HttpStatusCode status,
            WebRequest request) {
        if (ex.isForReturnValue()) {
            log.error("컨트롤러 반환값 검증 실패");
            return buildErrorResponseObject(ErrorCode.INTERNAL_SERVER_ERROR, headers, status);
        }

        log.warn("핸들러 메서드 입력값 검증 실패");
        return buildErrorResponseObject(ErrorCode.INVALID_INPUT_VALUE, headers, status);
    }

    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(
            HttpMessageNotReadableException ex,
            HttpHeaders headers,
            HttpStatusCode status,
            WebRequest request) {
        log.warn("요청 본문 JSON 파싱 실패");
        return buildErrorResponseObject(ErrorCode.BUSINESS_BAD_JSON, headers, status);
    }

    @Override
    protected ResponseEntity<Object> handleMissingServletRequestParameter(
            MissingServletRequestParameterException ex,
            HttpHeaders headers,
            HttpStatusCode status,
            WebRequest request) {
        log.warn("필수 요청 파라미터 누락. parameter={}", ex.getParameterName());
        return buildErrorResponseObject(ErrorCode.BUSINESS_MALFORMED_DATA, headers, status);
    }

    @Override
    protected ResponseEntity<Object> handleMissingPathVariable(
            MissingPathVariableException ex,
            HttpHeaders headers,
            HttpStatusCode status,
            WebRequest request) {
        if (status.is5xxServerError()) {
            log.error("경로 변수 선언 오류. variable={}", ex.getVariableName());
            return buildErrorResponseObject(ErrorCode.INTERNAL_SERVER_ERROR, headers, status);
        }

        log.warn("필수 경로 변수 누락. variable={}", ex.getVariableName());
        return buildErrorResponseObject(ErrorCode.MISSING_PATH_VARIABLE, headers, status);
    }

    @Override
    protected ResponseEntity<Object> handleTypeMismatch(
            org.springframework.beans.TypeMismatchException ex,
            HttpHeaders headers,
            HttpStatusCode status,
            WebRequest request) {
        log.warn("요청 값 타입 불일치. property={}", ex.getPropertyName());
        return buildErrorResponseObject(ErrorCode.INVALID_REQUEST, headers, status);
    }

    @Override
    protected ResponseEntity<Object> handleServletRequestBindingException(
            ServletRequestBindingException ex,
            HttpHeaders headers,
            HttpStatusCode status,
            WebRequest request) {
        log.warn("요청 바인딩 필수 값 누락. type={}, code={}, status={}",
            ex.getClass().getSimpleName(),
            ErrorCode.BUSINESS_MALFORMED_DATA.getCode(),
            status.value());
        return buildErrorResponseObject(ErrorCode.BUSINESS_MALFORMED_DATA, headers, status);
    }

    @Override
    protected ResponseEntity<Object> handleHttpRequestMethodNotSupported(
            HttpRequestMethodNotSupportedException ex,
            HttpHeaders headers,
            HttpStatusCode status,
            WebRequest request) {
        log.warn("지원하지 않는 HTTP 메서드. type={}, code={}, status={}",
            ex.getClass().getSimpleName(),
            ErrorCode.METHOD_NOT_ALLOWED.getCode(),
            status.value());
        return buildErrorResponseObject(ErrorCode.METHOD_NOT_ALLOWED, headers, status);
    }

    @Override
    protected ResponseEntity<Object> handleHttpMediaTypeNotSupported(
            HttpMediaTypeNotSupportedException ex,
            HttpHeaders headers,
            HttpStatusCode status,
            WebRequest request) {
        log.warn("지원하지 않는 Content-Type. type={}, code={}, status={}",
            ex.getClass().getSimpleName(),
            ErrorCode.UNSUPPORTED_MEDIA_TYPE.getCode(),
            status.value());
        return buildErrorResponseObject(ErrorCode.UNSUPPORTED_MEDIA_TYPE, headers, status);
    }

    @Override
    protected ResponseEntity<Object> handleNoHandlerFoundException(
            NoHandlerFoundException ex,
            HttpHeaders headers,
            HttpStatusCode status,
            WebRequest request) {
        log.warn("존재하지 않는 API 경로. type={}, code={}, status={}",
            ex.getClass().getSimpleName(),
            ErrorCode.NOT_FOUND.getCode(),
            status.value());
        return buildErrorResponseObject(ErrorCode.NOT_FOUND, headers, status);
    }

    @Override
    protected ResponseEntity<Object> handleNoResourceFoundException(
            NoResourceFoundException ex,
            HttpHeaders headers,
            HttpStatusCode status,
            WebRequest request) {
        log.warn("존재하지 않는 리소스. type={}, code={}, status={}",
            ex.getClass().getSimpleName(),
            ErrorCode.NOT_FOUND.getCode(),
            status.value());
        return buildErrorResponseObject(ErrorCode.NOT_FOUND, headers, status);
    }

    @Override
    protected ResponseEntity<Object> handleMaxUploadSizeExceededException(
            MaxUploadSizeExceededException ex,
            HttpHeaders headers,
            HttpStatusCode status,
            WebRequest request) {
        log.warn("업로드 용량 제한 초과. maxUploadSize={}", ex.getMaxUploadSize());
        return buildErrorResponseObject(ErrorCode.PAYLOAD_TOO_LARGE, headers, status);
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception ex,
            Object body,
            HttpHeaders headers,
            HttpStatusCode status,
            WebRequest request) {
        if (ex instanceof BindException bindException) {
            log.warn("요청 바인딩 실패. fieldErrorCount={}", bindException.getBindingResult().getErrorCount());
            return buildErrorResponseObject(ErrorCode.INVALID_INPUT_VALUE, headers, status);
        }

        if (body instanceof ErrorResponseDTO) {
            return super.handleExceptionInternal(ex, body, headers, status, request);
        }

        log.warn("Spring MVC 예외 처리. type={}, status={}", ex.getClass().getSimpleName(), status.value());
        ErrorCode errorCode = resolveFallbackErrorCode(status);
        return buildErrorResponseObject(errorCode, headers, status);
    }

    private ErrorCode resolveFallbackErrorCode(HttpStatusCode status) {
        return switch (status.value()) {
            case 400 -> ErrorCode.INVALID_REQUEST;
            case 404 -> ErrorCode.NOT_FOUND;
            case 405 -> ErrorCode.METHOD_NOT_ALLOWED;
            case 413 -> ErrorCode.PAYLOAD_TOO_LARGE;
            case 415 -> ErrorCode.UNSUPPORTED_MEDIA_TYPE;
            default -> status.is4xxClientError()
                    ? ErrorCode.INVALID_REQUEST
                    : ErrorCode.INTERNAL_SERVER_ERROR;
        };
    }

    private ResponseEntity<ErrorResponseDTO> buildErrorResponse(ErrorCode errorCode) {
        return ResponseEntity.status(errorCode.getHttpStatus()).body(toErrorResponse(errorCode, errorCode.getHttpStatus()));
    }

    private ResponseEntity<Object> buildErrorResponseObject(
            ErrorCode errorCode, HttpHeaders headers, HttpStatusCode status) {
        return ResponseEntity.status(status).headers(headers).body(toErrorResponse(errorCode, status.value()));
    }

    private ErrorResponseDTO toErrorResponse(ErrorCode errorCode, int status) {
        return new ErrorResponseDTO(LocalDateTime.now(), status, errorCode.getCode(), errorCode.getMessage());
    }
}
