package com.spark.backend_payment.config;

import jakarta.annotation.PostConstruct;
import java.net.URI;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "stripe")
public class StripeProperties {

	private String secretKey;
	private String webhookSecret;
	private String successUrl;
	private String cancelUrl;
	private String environment;

	@PostConstruct
	public void validateRequiredProperties() {
		requireText(secretKey, "STRIPE_SECRET_KEY");
		requireText(webhookSecret, "STRIPE_WEBHOOK_SECRET");
		requireWebhookSecretFormat(webhookSecret);
		requireHttpUrl(successUrl, "STRIPE_CHECKOUT_SUCCESS_URL");
		requireHttpUrl(cancelUrl, "STRIPE_CHECKOUT_CANCEL_URL");
		requireText(environment, "STRIPE_ENVIRONMENT");
	}

	public String getSecretKey() {
		return secretKey;
	}

	public void setSecretKey(String secretKey) {
		this.secretKey = secretKey;
	}

	public String getWebhookSecret() {
		return webhookSecret;
	}

	public void setWebhookSecret(String webhookSecret) {
		this.webhookSecret = webhookSecret;
	}

	public String getSuccessUrl() {
		return successUrl;
	}

	public void setSuccessUrl(String successUrl) {
		this.successUrl = successUrl;
	}

	public String getCancelUrl() {
		return cancelUrl;
	}

	public void setCancelUrl(String cancelUrl) {
		this.cancelUrl = cancelUrl;
	}

	public String getEnvironment() {
		return environment;
	}

	public void setEnvironment(String environment) {
		this.environment = environment;
	}

	static void requireText(String value, String name) {
		if (value == null || value.isBlank()) {
			throw new IllegalStateException(name + " 가 없습니다.");
		}
	}

	static void requireWebhookSecretFormat(String value) {
		String trimmed = value.trim();
		if (!trimmed.startsWith("whsec_")) {
			throw new IllegalStateException("STRIPE_WEBHOOK_SECRET 는 whsec_ 로 시작해야 합니다.");
		}
	}

	static void requireHttpUrl(String value, String name) {
		requireText(value, name);
		String trimmed = value.trim();
		try {
			URI uri = URI.create(trimmed);
			String scheme = uri.getScheme();
			if (scheme == null
					|| (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
					|| uri.getHost() == null
					|| uri.getHost().isBlank()) {
				throw new IllegalStateException(name + " 는 http(s) URL 이어야 합니다.");
			}
		} catch (IllegalArgumentException exception) {
			throw new IllegalStateException(name + " 는 올바른 URL 이어야 합니다.", exception);
		}
	}
}
