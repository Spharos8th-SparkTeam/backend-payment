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
	@DisplayName("USD 금액을 Stripe cent로 정확히 변환한다")
	void convertsUsdToMinorUnits() {
		assertThat(usd("10.00").toMinorUnits()).isEqualTo(1000L);
		assertThat(usd("19.99").toMinorUnits()).isEqualTo(1999L);
		assertThat(usd("100.00").toMinorUnits()).isEqualTo(10000L);
	}

	@ParameterizedTest
	@ValueSource(strings = {"USD", "usd", "Usd"})
	@DisplayName("PG 원본 금액과 통화가 같으면 대소문자·scale과 무관하게 일치한다")
	void matchesProviderValues(String currency) {
		Money money = usd("25.00");

		assertThat(money.matchesProvider(new BigDecimal("25"), currency)).isTrue();
		assertThat(money.matchesProvider(new BigDecimal("25.000"), currency)).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = {"EUR", "KRW", "US", "USDD", "", " ", " USD"})
	@DisplayName("PG 통화가 USD가 아니면 일치하지 않는다")
	void doesNotMatchProviderWithDifferentCurrency(String currency) {
		assertThat(usd("25.00").matchesProvider(new BigDecimal("25.00"), currency)).isFalse();
	}

	@Test
	@DisplayName("PG 금액이 다르거나 값이 null이면 일치하지 않고 예외도 던지지 않는다")
	void doesNotMatchProviderWithDifferentOrNullValues() {
		Money money = usd("25.00");

		assertThat(money.matchesProvider(new BigDecimal("24.99"), "USD")).isFalse();
		assertThat(money.matchesProvider(new BigDecimal("-25.00"), "USD")).isFalse();
		assertThat(money.matchesProvider(new BigDecimal("25.001"), "USD")).isFalse();
		assertThat(money.matchesProvider(null, "USD")).isFalse();
		assertThat(money.matchesProvider(new BigDecimal("25.00"), null)).isFalse();
	}

	@Test
	@DisplayName("값이 다르면 다른 금액이다")
	void treatsDifferentValueAsNotEqual() {
		assertThat(usd("10.00")).isNotEqualTo(usd("10.01"));
	}
}
