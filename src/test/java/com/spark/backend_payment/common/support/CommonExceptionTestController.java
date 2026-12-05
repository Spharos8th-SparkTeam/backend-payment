package com.spark.backend_payment.common.support;

import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.common.response.ApiResponse;
import com.spark.backend_payment.domain.exception.InvalidMoneyException;
import com.spark.backend_payment.domain.exception.InvalidPaymentStateTransitionException;
import com.spark.backend_payment.domain.exception.PaymentAmountMismatchException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 공통 응답·예외 처리 검증용 테스트 전용 컨트롤러.
 * src/test 에서만 사용하며 운영 코드에 포함하지 않는다.
 */
@RestController
@RequestMapping("/test/common")
public class CommonExceptionTestController {

    @GetMapping("/success")
    public ApiResponse<Map<String, String>> success() {
        return ApiResponse.success(Map.of("result", "ok"));
    }

    @GetMapping("/business-exception")
    public ApiResponse<Void> businessException() {
        throw new BusinessException(ErrorCode.NOT_FOUND);
    }

    @PostMapping(value = "/validation", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<Void> validation(@Valid @RequestBody ValidationRequest request) {
        return ApiResponse.success();
    }

    @GetMapping("/type-mismatch")
    public ApiResponse<UUID> typeMismatch(@RequestParam UUID id) {
        return ApiResponse.success(id);
    }

    @PostMapping(value = "/json", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<ValidationRequest> json(@RequestBody ValidationRequest request) {
        return ApiResponse.success(request);
    }

    @GetMapping("/required-param")
    public ApiResponse<String> requiredParam(@RequestParam String name) {
        return ApiResponse.success(name);
    }

    @GetMapping("/required-header")
    public ApiResponse<String> requiredHeader(@RequestHeader("X-Request-Id") String requestId) {
        return ApiResponse.success(requestId);
    }

    @GetMapping("/method-get-only")
    public ApiResponse<Void> methodGetOnly() {
        return ApiResponse.success();
    }

    @GetMapping("/unexpected")
    public ApiResponse<Void> unexpected() {
        throw new IllegalStateException("DB connection failed: password=secret-value");
    }

    @GetMapping("/payment-amount-mismatch")
    public ApiResponse<Void> paymentAmountMismatch() {
        throw new PaymentAmountMismatchException("PG 결제 금액이 요청 금액과 일치하지 않습니다.");
    }

    @GetMapping("/invalid-payment-state")
    public ApiResponse<Void> invalidPaymentState() {
        throw new InvalidPaymentStateTransitionException("허용되지 않은 결제 상태 변경입니다.");
    }

    @GetMapping("/payment-domain-exception")
    public ApiResponse<Void> paymentDomainException() {
        throw new InvalidMoneyException("금액이 올바르지 않습니다.");
    }

    // 경로 템플릿 변수명과 @PathVariable 이름이 달라 선언 오류(500)를 유도한다.
    @GetMapping("/path-variable-mismatch/{id}")
    public ApiResponse<String> pathVariableMismatch(@PathVariable("paymentId") String paymentId) {
        return ApiResponse.success(paymentId);
    }

    public record ValidationRequest(@NotBlank String name) {}
}
