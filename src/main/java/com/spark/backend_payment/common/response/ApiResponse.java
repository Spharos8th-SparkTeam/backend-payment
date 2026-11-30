package com.spark.backend_payment.common.response;

import com.fasterxml.jackson.annotation.JsonFormat;
import java.time.LocalDateTime;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor(access = AccessLevel.PRIVATE)
public class ApiResponse<T> {

    private boolean success;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime timestamp;

    private T data;

    public static <T> ApiResponse<T> success(T data) {
        return new ApiResponse<>(true, LocalDateTime.now(), data);
    }

    public static ApiResponse<Void> success() {
        return new ApiResponse<>(true, LocalDateTime.now(), null);
    }
}
