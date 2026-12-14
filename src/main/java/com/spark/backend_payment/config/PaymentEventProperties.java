package com.spark.backend_payment.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "payment.events")
public class PaymentEventProperties {

	private String topic = "payment.events";
	private int leaseSeconds = 45;
	private int ackTimeoutSeconds = 22;
	private Outbox outbox = new Outbox();

	public String getTopic() {
		return topic;
	}

	public void setTopic(String topic) {
		this.topic = topic;
	}

	public int getLeaseSeconds() {
		return leaseSeconds;
	}

	public void setLeaseSeconds(int leaseSeconds) {
		this.leaseSeconds = leaseSeconds;
	}

	public int getAckTimeoutSeconds() {
		return ackTimeoutSeconds;
	}

	public void setAckTimeoutSeconds(int ackTimeoutSeconds) {
		this.ackTimeoutSeconds = ackTimeoutSeconds;
	}

	public Outbox getOutbox() {
		return outbox;
	}

	public void setOutbox(Outbox outbox) {
		this.outbox = outbox;
	}

	public static class Outbox {

		private boolean schedulerEnabled = true;

		public boolean isSchedulerEnabled() {
			return schedulerEnabled;
		}

		public void setSchedulerEnabled(boolean schedulerEnabled) {
			this.schedulerEnabled = schedulerEnabled;
		}
	}
}
