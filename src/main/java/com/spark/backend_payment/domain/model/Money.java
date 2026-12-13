package com.spark.backend_payment.domain.model;

import com.spark.backend_payment.domain.exception.InvalidMoneyException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

public final class Money {

	public static final BigDecimal MAX_AMOUNT = new BigDecimal("1000000.00");

	private static final int SCALE = 2;

	private final BigDecimal amount;
	private final CurrencyCode currency;

	private Money(BigDecimal amount, CurrencyCode currency) {
		this.amount = amount;
		this.currency = currency;
	}

	public static Money of(BigDecimal amount, CurrencyCode currency) {
		if (amount == null) {
			throw new InvalidMoneyException("금액은 필수입니다.");
		}
		if (currency == null) {
			throw new InvalidMoneyException("통화는 필수입니다.");
		}
		if (amount.signum() <= 0) {
			throw new InvalidMoneyException("금액은 0보다 커야 합니다.");
		}
		// 반올림하면 PG 금액과 어긋날 수 있어 소수점 3자리 이상은 거절
		if (amount.stripTrailingZeros().scale() > SCALE) {
			throw new InvalidMoneyException("금액은 소수점 이하 2자리까지만 허용합니다.");
		}
		if (amount.compareTo(MAX_AMOUNT) > 0) {
			throw new InvalidMoneyException("금액은 최대 허용 금액을 초과할 수 없습니다.");
		}
		return new Money(amount.setScale(SCALE, RoundingMode.UNNECESSARY), currency);
	}

	// PG 원본 값은 Money로 변환하기 전에 비교해, 형식이 잘못된 값도 불일치로 처리
	public boolean matchesProvider(BigDecimal providerAmount, String providerCurrencyCode) {
		if (providerAmount == null || providerCurrencyCode == null) {
			return false;
		}
		return currency.name().equalsIgnoreCase(providerCurrencyCode)
				&& amount.compareTo(providerAmount) == 0;
	}

	// Stripe 등 PG 최소 단위(USD cent). 반올림하지 않고 정확히 변환 가능할 때만 반환한다.
	public long toMinorUnits() {
		if (currency != CurrencyCode.USD) {
			throw new InvalidMoneyException("지원하지 않는 통화의 최소 단위 변환입니다.");
		}
		BigDecimal minor = amount.movePointRight(SCALE);
		try {
			return minor.longValueExact();
		} catch (ArithmeticException exception) {
			throw new InvalidMoneyException("금액은 소수점 이하 2자리까지만 허용합니다.");
		}
	}

	public BigDecimal getAmount() {
		return amount;
	}

	public CurrencyCode getCurrency() {
		return currency;
	}

	@Override
	public boolean equals(Object other) {
		if (this == other) {
			return true;
		}
		if (!(other instanceof Money that)) {
			return false;
		}
		// BigDecimal.equals는 scale까지 비교하므로 compareTo 사용
		return currency == that.currency && amount.compareTo(that.amount) == 0;
	}

	@Override
	public int hashCode() {
		return Objects.hash(amount, currency);
	}

	@Override
	public String toString() {
		return amount.toPlainString() + " " + currency;
	}
}
