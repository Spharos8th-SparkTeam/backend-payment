package com.spark.backend_payment.domain.model;

import static com.spark.backend_payment.domain.model.PaymentStatus.CANCELED;
import static com.spark.backend_payment.domain.model.PaymentStatus.FAILED;
import static com.spark.backend_payment.domain.model.PaymentStatus.PROCESSING;
import static com.spark.backend_payment.domain.model.PaymentStatus.READY;
import static com.spark.backend_payment.domain.model.PaymentStatus.REFUNDED;
import static com.spark.backend_payment.domain.model.PaymentStatus.SUCCEEDED;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

class PaymentStatusTest {

	private static final Map<PaymentStatus, Set<PaymentStatus>> ALLOWED_TRANSITIONS =
			Map.of(
					READY, EnumSet.of(PROCESSING, FAILED, CANCELED),
					PROCESSING, EnumSet.of(SUCCEEDED, FAILED, CANCELED),
					SUCCEEDED, EnumSet.of(REFUNDED),
					FAILED, EnumSet.noneOf(PaymentStatus.class),
					CANCELED, EnumSet.noneOf(PaymentStatus.class),
					REFUNDED, EnumSet.noneOf(PaymentStatus.class));

	@Test
	@DisplayName("모든 상태 쌍의 전이 가능 여부가 확정된 전이표와 일치한다")
	void matchesConfirmedTransitionTable() {
		for (PaymentStatus from : PaymentStatus.values()) {
			for (PaymentStatus to : PaymentStatus.values()) {
				assertThat(from.canTransitionTo(to))
						.as("%s -> %s", from, to)
						.isEqualTo(ALLOWED_TRANSITIONS.get(from).contains(to));
			}
		}
	}

	@Test
	@DisplayName("READY에서 SUCCEEDED로 바로 전이할 수 없다")
	void cannotSucceedDirectlyFromReady() {
		assertThat(READY.canTransitionTo(SUCCEEDED)).isFalse();
	}

	@Test
	@DisplayName("SUCCEEDED는 REFUNDED로만 전이할 수 있다")
	void succeededCanOnlyBeRefunded() {
		assertThat(SUCCEEDED.canTransitionTo(CANCELED)).isFalse();
		assertThat(SUCCEEDED.canTransitionTo(FAILED)).isFalse();
		assertThat(SUCCEEDED.canTransitionTo(REFUNDED)).isTrue();
	}

	@Test
	@DisplayName("REFUNDED에서 SUCCEEDED로 되돌릴 수 없다")
	void cannotRevertRefundedToSucceeded() {
		assertThat(REFUNDED.canTransitionTo(SUCCEEDED)).isFalse();
	}

	@ParameterizedTest
	@EnumSource(value = PaymentStatus.class, names = {"FAILED", "CANCELED", "REFUNDED"})
	@DisplayName("FAILED, CANCELED, REFUNDED는 종료 상태다")
	void terminalStatusesAreTerminal(PaymentStatus status) {
		assertThat(status.isTerminal()).isTrue();
	}

	@ParameterizedTest
	@EnumSource(value = PaymentStatus.class, names = {"READY", "PROCESSING", "SUCCEEDED"})
	@DisplayName("READY, PROCESSING, SUCCEEDED는 종료 상태가 아니다")
	void nonTerminalStatusesAreNotTerminal(PaymentStatus status) {
		assertThat(status.isTerminal()).isFalse();
	}

	@ParameterizedTest
	@CsvSource({
		"READY, true",
		"PROCESSING, true",
		"SUCCEEDED, true",
		"REFUNDED, true",
		"FAILED, false",
		"CANCELED, false"
	})
	@DisplayName("FAILED와 CANCELED일 때만 새 결제 시도를 허용한다")
	void blocksNewAttemptExceptFailedOrCanceled(PaymentStatus status, boolean blocks) {
		assertThat(status.blocksNewAttempt()).isEqualTo(blocks);
	}
}
