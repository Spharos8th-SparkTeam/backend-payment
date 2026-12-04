package com.spark.backend_payment.domain.model;

public enum RefundStatus {
	READY,
	PROCESSING,
	SUCCEEDED,
	FAILED;

	public boolean canTransitionTo(RefundStatus target) {
		return switch (this) {
			case READY -> target == PROCESSING || target == FAILED;
			case PROCESSING -> target == SUCCEEDED || target == FAILED;
			case SUCCEEDED, FAILED -> false;
		};
	}

	public boolean isTerminal() {
		return this == SUCCEEDED || this == FAILED;
	}

	// 실패가 확정된 환불만 새 환불 요청을 허용
	public boolean blocksNewRefund() {
		return this != FAILED;
	}
}
