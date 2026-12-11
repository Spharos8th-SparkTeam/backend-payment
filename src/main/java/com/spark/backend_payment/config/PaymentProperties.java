package com.spark.backend_payment.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "payment")
public class PaymentProperties {

	private final Refund refund = new Refund();

	public Refund getRefund() {
		return refund;
	}

	public static class Refund {
		/**
		 * 환불 API 활성화 여부. 구매 상태 검증 전까지 운영(prod)에서는 false 로 둔다.
		 * Gateway 우회·직접 호출도 애플리케이션에서 차단한다.
		 */
		private boolean enabled = true;

		public boolean isEnabled() {
			return enabled;
		}

		public void setEnabled(boolean enabled) {
			this.enabled = enabled;
		}
	}
}
