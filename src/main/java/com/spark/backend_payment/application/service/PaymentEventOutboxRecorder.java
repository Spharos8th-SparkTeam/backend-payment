package com.spark.backend_payment.application.service;

import com.spark.backend_payment.application.port.out.outbox.OutboxEventRepositoryPort;
import com.spark.backend_payment.domain.model.OutboxEvent;
import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentRefund;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class PaymentEventOutboxRecorder {

	private static final int EVENT_VERSION = 1;

	private final OutboxEventRepositoryPort outboxEventRepositoryPort;

	public PaymentEventOutboxRecorder(OutboxEventRepositoryPort outboxEventRepositoryPort) {
		this.outboxEventRepositoryPort = outboxEventRepositoryPort;
	}

	public void recordPaymentSucceeded(Payment payment) {
		UUID eventId = UUID.randomUUID();
		Instant occurredAt = payment.getApprovedAt();
		String payload = succeededPayload(eventId, payment, occurredAt);
		outboxEventRepositoryPort.insert(OutboxEvent.pendingPaymentEvent(
				eventId,
				payment.getPaymentUuid(),
				payment.getTradeUuid(),
				OutboxEvent.EVENT_PAYMENT_SUCCEEDED,
				OutboxEvent.succeededDedupeKey(payment.getPaymentUuid()),
				payload,
				occurredAt));
	}

	public void recordPaymentRefunded(Payment payment, PaymentRefund refund) {
		UUID eventId = UUID.randomUUID();
		Instant occurredAt = refund.getCompletedAt();
		String payload = refundedPayload(eventId, payment, refund, occurredAt);
		outboxEventRepositoryPort.insert(OutboxEvent.pendingPaymentEvent(
				eventId,
				payment.getPaymentUuid(),
				payment.getTradeUuid(),
				OutboxEvent.EVENT_PAYMENT_REFUNDED,
				OutboxEvent.refundedDedupeKey(refund.getRefundUuid()),
				payload,
				occurredAt));
	}

	static String succeededPayload(UUID eventId, Payment payment, Instant occurredAt) {
		return "{"
				+ "\"eventId\":\"" + eventId + "\","
				+ "\"eventType\":\"PAYMENT_SUCCEEDED\","
				+ "\"eventVersion\":" + EVENT_VERSION + ","
				+ "\"occurredAt\":\"" + occurredAt + "\","
				+ "\"data\":{"
				+ "\"paymentUuid\":\"" + payment.getPaymentUuid() + "\","
				+ "\"tradeUuid\":\"" + payment.getTradeUuid() + "\","
				+ "\"buyerUuid\":\"" + payment.getBuyerUuid() + "\","
				+ "\"productUuid\":\"" + payment.getProductUuid() + "\","
				+ "\"amount\":" + plain(payment.getAmount().getAmount()) + ","
				+ "\"currencyCode\":\"" + payment.getAmount().getCurrency().name() + "\","
				+ "\"methodCode\":\"" + payment.getMethod().name() + "\","
				+ "\"status\":\"SUCCEEDED\","
				+ "\"approvedAt\":\"" + payment.getApprovedAt() + "\""
				+ "}}";
	}

	static String refundedPayload(UUID eventId, Payment payment, PaymentRefund refund, Instant occurredAt) {
		return "{"
				+ "\"eventId\":\"" + eventId + "\","
				+ "\"eventType\":\"PAYMENT_REFUNDED\","
				+ "\"eventVersion\":" + EVENT_VERSION + ","
				+ "\"occurredAt\":\"" + occurredAt + "\","
				+ "\"data\":{"
				+ "\"paymentUuid\":\"" + payment.getPaymentUuid() + "\","
				+ "\"refundUuid\":\"" + refund.getRefundUuid() + "\","
				+ "\"tradeUuid\":\"" + payment.getTradeUuid() + "\","
				+ "\"buyerUuid\":\"" + payment.getBuyerUuid() + "\","
				+ "\"productUuid\":\"" + payment.getProductUuid() + "\","
				+ "\"amount\":" + plain(payment.getAmount().getAmount()) + ","
				+ "\"refundAmount\":" + plain(refund.getAmount().getAmount()) + ","
				+ "\"currencyCode\":\"" + refund.getAmount().getCurrency().name() + "\","
				+ "\"status\":\"REFUNDED\","
				+ "\"refundedAt\":\"" + refund.getCompletedAt() + "\""
				+ "}}";
	}

	private static String plain(BigDecimal amount) {
		return amount.toPlainString();
	}
}
