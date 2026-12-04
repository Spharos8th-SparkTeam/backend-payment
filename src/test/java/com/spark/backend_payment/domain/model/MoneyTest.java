package com.spark.backend_payment.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.spark.backend_payment.domain.exception.InvalidMoneyException;
import java.math.BigDecimal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MoneyTest {

	private static Money usd(String amount) {
		return Money.of(new BigDecimal(amount), CurrencyCode.USD);
	}

	@ParameterizedTest
	@ValueSource(strings = {"0.01", "10", "10.5", "10.50", "10.500", "999999.99", "1000000.00"})
	@DisplayName("허용 범위의 금액은 소수점 2자리로 정규화되어 생성된다")
	void createsMoneyWithinAllowedRange(String amount) {
		Money money = usd(amount);

		assertThat(money.getAmount().scale()).isEqualTo(2);
		assertThat(money.getAmount()).isEqualByComparingTo(new BigDecimal(amount));
		assertThat(money.getCurrency()).isEqualTo(CurrencyCode.USD);
	}

	@ParameterizedTest
	@ValueSource(strings = {"0", "0.00", "-0.01", "-10"})
	@DisplayName("0 이하 금액은 거절한다")
	void rejectsNonPositiveAmount(String amount) {
		assertThatThrownBy(() -> usd(amount)).isInstanceOf(InvalidMoneyException.class);
	}

	@ParameterizedTest
	@ValueSource(strings = {"1000000.01", "1000001", "99999999.99"})
	@DisplayName("최대 금액을 넘으면 거절한다")
	void rejectsAmountOverMaximum(String amount) {
		assertThatThrownBy(() -> usd(amount)).isInstanceOf(InvalidMoneyException.class);
	}

	@ParameterizedTest
	@ValueSource(strings = {"0.001", "10.005", "10.999"})
	@DisplayName("소수점 3자리 이상은 반올림하지 않고 거절한다")
	void rejectsMoreThanTwoDecimalPlaces(String amount) {
		assertThatThrownBy(() -> usd(amount)).isInstanceOf(InvalidMoneyException.class);
	}

	@Test
	@DisplayName("금액 또는 통화가 null이면 거절한다")
	void rejectsNullAmountOrCurrency() {
		assertThatThrownBy(() -> Money.of(null, CurrencyCode.USD))
				.isInstanceOf(InvalidMoneyException.class);
		assertThatThrownBy(() -> Money.of(BigDecimal.TEN, null))
				.isInstanceOf(InvalidMoneyException.class);
	}

	@Test
	@DisplayName("scale이 달라도 값이 같으면 같은 금액이다")
	void treatsSameValueAsEqualRegardlessOfInputScale() {
		Money first = usd("10");
		Money second = usd("10.00");

		assertThat(first).isEqualTo(second);
		assertThat(first).hasSameHashCodeAs(second);
	}

	@Test
	@DisplayName("값이 다르면 다른 금액이다")
	void treatsDifferentValueAsNotEqual() {
		assertThat(usd("10.00")).isNotEqualTo(usd("10.01"));
	}
}
