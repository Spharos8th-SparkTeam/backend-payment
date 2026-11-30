package com.spark.backend_payment.common.error;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class BusinessExceptionTest {

    @Test
    @DisplayName("ErrorCode만 전달하면 ErrorCode의 메시지를 사용한다")
    void usesErrorCodeMessage() {
        BusinessException exception = new BusinessException(ErrorCode.INVALID_INPUT_VALUE);

        assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.INVALID_INPUT_VALUE);
        assertThat(exception.getMessage()).isEqualTo(ErrorCode.INVALID_INPUT_VALUE.getMessage());
    }

    @Test
    @DisplayName("추가 메시지를 전달하면 예외 메시지로 사용한다")
    void usesCustomMessage() {
        BusinessException exception = new BusinessException(ErrorCode.NOT_FOUND, "결제 정보를 찾을 수 없습니다.");

        assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(exception.getMessage()).isEqualTo("결제 정보를 찾을 수 없습니다.");
    }
}
