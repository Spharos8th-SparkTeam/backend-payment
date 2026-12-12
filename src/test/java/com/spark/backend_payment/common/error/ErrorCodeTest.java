package com.spark.backend_payment.common.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class ErrorCodeTest {

    @Test
    @DisplayName("내부 오류 코드는 서로 중복되지 않는다")
    void internalErrorCodesAreUnique() {
        Set<Integer> codes = new HashSet<>();

        for (ErrorCode errorCode : ErrorCode.values()) {
            assertThat(codes.add(errorCode.getCode()))
                    .as("중복된 내부 오류 코드: %s (%d)", errorCode.name(), errorCode.getCode())
                    .isTrue();
        }
    }

    @ParameterizedTest
    @EnumSource(ErrorCode.class)
    @DisplayName("HTTP 상태별 내부 오류 코드 할당 범위를 준수한다")
    void internalErrorCodeMatchesHttpStatusRange(ErrorCode errorCode) {
        int httpStatus = errorCode.getHttpStatus();
        int code = errorCode.getCode();

        assertThat(isCodeInRange(httpStatus, code))
                .as("%s: HTTP %d 에 대해 내부 코드 %d 가 할당 범위를 벗어났다", errorCode.name(), httpStatus, code)
                .isTrue();
    }

    @ParameterizedTest
    @EnumSource(ErrorCode.class)
    @DisplayName("ErrorCode는 HTTP 상태, 내부 코드, 메시지를 모두 가진다")
    void errorCodeHasRequiredFields(ErrorCode errorCode) {
        assertThat(errorCode.getHttpStatus()).isGreaterThanOrEqualTo(400);
        assertThat(errorCode.getCode()).isPositive();
        assertThat(errorCode.getMessage()).isNotBlank();
    }

    @Test
    @DisplayName("정의된 ErrorCode 개수가 예상과 일치한다")
    void definedErrorCodeCount() {
        assertThat(Arrays.asList(ErrorCode.values())).hasSize(26);
    }

    @Test
    @DisplayName("PAYMENT_RETRY_WITH_NEW_KEY는 409와 4905를 사용한다")
    void paymentRetryWithNewKeyContract() {
        ErrorCode errorCode = ErrorCode.PAYMENT_RETRY_WITH_NEW_KEY;

        assertThat(errorCode.getHttpStatus()).isEqualTo(409);
        assertThat(errorCode.getCode()).isEqualTo(4905);
        assertThat(errorCode.getMessage()).isEqualTo("종료된 결제입니다. 새로운 멱등 키로 다시 시도해 주세요.");
    }

    private boolean isCodeInRange(int httpStatus, int code) {
        return switch (httpStatus) {
            case 400 -> code >= 4000 && code <= 4099;
            case 401 -> code >= 4100 && code <= 4199;
            case 403 -> code >= 4300 && code <= 4399;
            case 404 -> code >= 4400 && code <= 4499;
            case 405 -> code >= 4500 && code <= 4599;
            case 409 -> code >= 4900 && code <= 4999;
            case 413 -> code >= 4130 && code <= 4139;
            case 415 -> code >= 9000 && code < 9100;
            case 429 -> code >= 9100;
            case 500 -> code >= 5000 && code <= 5099;
            case 502 -> code >= 5200 && code <= 5299;
            default -> false;
        };
    }
}
