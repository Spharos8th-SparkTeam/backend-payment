package com.spark.backend_payment.domain.model;

public enum PaymentStatus {
	// 로컬 결제 요청 생성, 시도 슬롯 선점
	READY,
	// PG 결제 의도 연결, 최종 결과 대기
	PROCESSING,
	// PG 성공 및 금액·통화 검증 완료
	SUCCEEDED,
	// 결제 실패 확정, PG 시도 종료
	FAILED,
	// 승인 전 취소 확정
	CANCELED,
	// 전액 환불 확정
	REFUNDED;

	public boolean canTransitionTo(PaymentStatus target) {
		return switch (this) {
			case READY -> target == PROCESSING || target == FAILED || target == CANCELED;
			case PROCESSING -> target == SUCCEEDED || target == FAILED || target == CANCELED;
			case SUCCEEDED -> target == REFUNDED;
			case FAILED, CANCELED, REFUNDED -> false;
		};
	}

	public boolean isTerminal() {
		return this == FAILED || this == CANCELED || this == REFUNDED;
	}

	// FAILED·CANCELED만 같은 거래의 재결제를 허용
	public boolean blocksNewAttempt() {
		return this != FAILED && this != CANCELED;
	}
}
