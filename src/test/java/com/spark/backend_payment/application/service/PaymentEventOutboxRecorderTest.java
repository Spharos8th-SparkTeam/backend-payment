package com.spark.backend_payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.spark.backend_payment.application.port.out.outbox.OutboxEventRepositoryPort;
import com.spark.backend_payment.domain.model.CurrencyCode;
import com.spark.backend_payment.domain.model.Money;
import com.spark.backend_payment.domain.model.OutboxEvent;
import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentMethod;
import com.spark.backend_payment.domain.model.PaymentProvider;
import com.spark.backend_payment.domain.model.PaymentRefund;
import com.spark.backend_payment.domain.model.PaymentStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class PaymentEventOutboxRecorderTest {

	private static final UUID PAYMENT = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
	private static final UUID TRADE = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
	private static final UUID BUYER = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
	private static final UUID PRODUCT = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd");
	private static final UUID REFUND = UUID.fromString("eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee");
	private static final Instant APPROVED_AT = Instant.parse("2026-01-01T00:00:00Z");
	private static final Instant REFUNDED_AT = Instant.parse("2026-01-02T03:04:05Z");

	@Mock
	private OutboxEventRepositoryPort outboxEventRepositoryPort;

	private PaymentEventOutboxRecorder recorder;
	private final ObjectMapper objectMapper = new ObjectMapper();

	@BeforeEach
	void setUp() {
		recorder = new PaymentEventOutboxRecorder(outboxEventRepositoryPort);
	}

	@Test
	@DisplayName("결제 성공 이벤트는 명세 필드와 dedupe key를 저장한다")
	void recordsPaymentSucceededPayload() throws Exception {
		recorder.recordPaymentSucceeded(succeededPayment());

		ArgumentCaptor<OutboxEvent> captor = ArgumentCaptor.forClass(OutboxEvent.class);
		verify(outboxEventRepositoryPort).insert(captor.capture());
		OutboxEvent event = captor.getValue();
		assertThat(event.getEventType()).isEqualTo(OutboxEvent.EVENT_PAYMENT_SUCCEEDED);
		assertThat(event.getAggregateUuid()).isEqualTo(PAYMENT);
		assertThat(event.getPartitionKey()).isEqualTo(TRADE);
		assertThat(event.getDedupeKey()).isEqualTo("PAYMENT_SUCCEEDED:" + PAYMENT);
		assertThat(event.getOccurredAt()).isEqualTo(APPROVED_AT);

		JsonNode payload = objectMapper.readTree(event.getPayload());
		assertThat(payload.get("eventId").asText()).isEqualTo(event.getEventId().toString());
		assertThat(payload.get("eventType").asText()).isEqualTo("PAYMENT_SUCCEEDED");
		assertThat(payload.get("eventVersion").asInt()).isEqualTo(1);
		assertThat(payload.get("occurredAt").asText()).isEqualTo("2026-01-01T00:00:00Z");
		JsonNode data = payload.get("data");
		assertThat(data.get("paymentUuid").asText()).isEqualTo(PAYMENT.toString());
		assertThat(data.get("tradeUuid").asText()).isEqualTo(TRADE.toString());
		assertThat(data.get("buyerUuid").asText()).isEqualTo(BUYER.toString());
		assertThat(data.get("productUuid").asText()).isEqualTo(PRODUCT.toString());
		assertThat(data.get("amount").isNumber()).isTrue();
		assertThat(data.get("amount").decimalValue()).isEqualByComparingTo("25.00");
		assertThat(data.get("currencyCode").asText()).isEqualTo("USD");
		assertThat(data.get("methodCode").asText()).isEqualTo("CARD");
		assertThat(data.get("status").asText()).isEqualTo("SUCCEEDED");
		assertThat(data.get("approvedAt").asText()).isEqualTo("2026-01-01T00:00:00Z");
	}

	@Test
	@DisplayName("환불 완료 이벤트는 REFUNDED 상태와 refundUuid dedupe key를 저장한다")
	void recordsPaymentRefundedPayload() throws Exception {
		Payment payment = succeededPayment();
		PaymentRefund refund = succeededRefund(payment);

		recorder.recordPaymentRefunded(payment, refund);

		ArgumentCaptor<OutboxEvent> captor = ArgumentCaptor.forClass(OutboxEvent.class);
		verify(outboxEventRepositoryPort).insert(captor.capture());
		OutboxEvent event = captor.getValue();
		assertThat(event.getEventType()).isEqualTo(OutboxEvent.EVENT_PAYMENT_REFUNDED);
		assertThat(event.getDedupeKey()).isEqualTo("PAYMENT_REFUNDED:" + REFUND);
		assertThat(event.getPartitionKey()).isEqualTo(TRADE);
		assertThat(event.getOccurredAt()).isEqualTo(REFUNDED_AT);

		JsonNode payload = objectMapper.readTree(event.getPayload());
		assertThat(payload.get("eventType").asText()).isEqualTo("PAYMENT_REFUNDED");
		assertThat(payload.get("eventVersion").asInt()).isEqualTo(1);
		assertThat(payload.get("occurredAt").asText()).isEqualTo("2026-01-02T03:04:05Z");
		JsonNode data = payload.get("data");
		assertThat(data.get("refundUuid").asText()).isEqualTo(REFUND.toString());
		assertThat(data.get("amount").decimalValue()).isEqualByComparingTo("25.00");
		assertThat(data.get("refundAmount").isNumber()).isTrue();
		assertThat(data.get("refundAmount").decimalValue()).isEqualByComparingTo("25.00");
		assertThat(data.get("status").asText()).isEqualTo("REFUNDED");
		assertThat(data.get("refundedAt").asText()).isEqualTo("2026-01-02T03:04:05Z");
	}

	@Test
	@DisplayName("Outbox 저장 실패는 호출 측 트랜잭션으로 전파한다")
	void propagatesInsertFailure() {
		doThrow(new IllegalStateException("outbox insert failed"))
				.when(outboxEventRepositoryPort)
				.insert(org.mockito.ArgumentMatchers.any());

		assertThatThrownBy(() -> recorder.recordPaymentSucceeded(succeededPayment()))
				.isInstanceOf(IllegalStateException.class)
				.hasMessage("outbox insert failed");
	}

	private static Payment succeededPayment() {
		return Payment.restore(
				PAYMENT,
				TRADE,
				BUYER,
				PRODUCT,
				Money.of(new BigDecimal("25.00"), CurrencyCode.USD),
				PaymentMethod.CARD,
				PaymentProvider.STRIPE,
				"상품",
				"PURCHASE_TERMS",
				"v1",
				Instant.parse("2026-01-01T00:00:00Z"),
				"idem-event",
				PaymentStatus.SUCCEEDED,
				"cs_test_1",
				"pi_test_1",
				"ch_test_1",
				APPROVED_AT,
				null,
				null,
				null,
				null);
	}

	private static PaymentRefund succeededRefund(Payment payment) {
		return PaymentRefund.restore(
				REFUND,
				payment.getPaymentUuid(),
				payment.getAmount(),
				"단순 변심",
				"refund-idem-1",
				com.spark.backend_payment.domain.model.RefundStatus.SUCCEEDED,
				"re_test_1",
				null,
				REFUNDED_AT,
				Instant.parse("2026-01-02T03:00:00Z"));
	}
}
