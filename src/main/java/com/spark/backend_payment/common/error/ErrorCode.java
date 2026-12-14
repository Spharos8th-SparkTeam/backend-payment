package com.spark.backend_payment.common.error;

import lombok.Getter;

@Getter
public enum ErrorCode {

    // HTTP 400 Bad Request (4000~4099)
    INVALID_INPUT_VALUE(400, 4000, "입력값이 올바르지 않습니다."),
    BUSINESS_BAD_JSON(400, 4001, "JSON 형식 오류입니다."),
    BUSINESS_MALFORMED_DATA(400, 4002, "필수 요청 항목이 누락되었습니다."),
    INVALID_REQUEST(400, 4003, "잘못된 파라미터입니다."),
    MISSING_PATH_VARIABLE(400, 4004, "필수 경로 변수가 누락되었습니다."),
    PAYMENT_AMOUNT_MISMATCH(400, 4005, "PG 결제 금액이 요청 금액과 일치하지 않습니다."),
    INVALID_PAYMENT_REQUEST(400, 4006, "잘못된 결제 요청입니다."),
    INVALID_STRIPE_WEBHOOK_SIGNATURE(400, 4007, "Stripe 웹훅 서명이 올바르지 않습니다."),

    // HTTP 401 Unauthorized (4100~4199)
    UNAUTHORIZED(401, 4100, "인증이 필요합니다."),

    // HTTP 403 Forbidden (4300~4399)
    PAYMENT_ACCESS_DENIED(403, 4300, "해당 결제에 접근할 수 없습니다."),
    FORBIDDEN(403, 4301, "접근 권한이 없습니다."),

    // HTTP 404 Not Found (4400~4499)
    NOT_FOUND(404, 4400, "요청한 리소스를 찾을 수 없습니다."),
    TRADE_NOT_FOUND(404, 4401, "거래를 찾을 수 없습니다."),

    // HTTP 405 Method Not Allowed (4500~4599)
    METHOD_NOT_ALLOWED(405, 4500, "지원하지 않는 HTTP 메서드입니다."),

    // HTTP 409 Conflict (4900~4999)
    INVALID_PAYMENT_STATE(409, 4900, "허용되지 않은 결제 상태 변경입니다."),
    IDEMPOTENCY_KEY_CONFLICT(409, 4901, "동일한 멱등 키에 다른 요청 내용이 전달되었습니다."),
    ACTIVE_PAYMENT_EXISTS(409, 4902, "이미 진행 중이거나 완료된 결제가 있습니다."),
    TRADE_NOT_PAYABLE(409, 4903, "결제할 수 없는 거래 상태입니다."),
    CHECKOUT_SESSION_UNAVAILABLE(409, 4904, "결제 세션을 사용할 수 없습니다."),
    PAYMENT_RETRY_WITH_NEW_KEY(409, 4905, "종료된 결제입니다. 새로운 멱등 키로 다시 시도해 주세요."),
    PAYMENT_NOT_COMPLETED(409, 4906, "결제가 완료되지 않아 취소할 수 없습니다."),
    TRADE_BUYER_ADDRESS_REQUIRED(409, 4907, "결제 연결 전 구매자 배송지를 저장해야 합니다."),

    // HTTP 413 Content Too Large (4130~4139)
    PAYLOAD_TOO_LARGE(413, 4130, "업로드 용량 제한을 초과했습니다."),

    // HTTP 415 Unsupported Media Type (9000~)
    UNSUPPORTED_MEDIA_TYPE(415, 9000, "지원하지 않는 Content-Type입니다."),

    // HTTP 429 Too Many Requests (9100~)
    // 요청 제한 관련 코드는 필요 시 추가한다.

    // HTTP 500 Internal Server Error (5000~)
    INTERNAL_SERVER_ERROR(500, 5000, "서버 내부 오류입니다."),
    STRIPE_WEBHOOK_PROCESSING_FAILED(500, 5001, "Stripe 웹훅 처리에 실패했습니다."),

    // HTTP 502 Bad Gateway (5200~)
    BAD_GATEWAY(502, 5200, "외부 서비스(PG)와 연결이 끊겼습니다."),
    PURCHASE_SERVICE_UNAVAILABLE(502, 5201, "구매 서비스와 연결할 수 없습니다.");

    private final int httpStatus;
    private final int code;
    private final String message;

    ErrorCode(int httpStatus, int code, String message) {
        this.httpStatus = httpStatus;
        this.code = code;
        this.message = message;
    }
}
