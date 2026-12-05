package com.spark.backend_payment.application.port.out;

import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentStatusChange;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PaymentRepositoryPort {

	void save(Payment payment);

	void save(Payment payment, PaymentStatusChange statusChange);

	Optional<Payment> findByPaymentUuid(UUID paymentUuid);

	Optional<Payment> findByPaymentUuidForUpdate(UUID paymentUuid);

	Optional<Payment> findByIdempotencyKey(String idempotencyKey);

	List<Payment> findByTradeUuid(UUID tradeUuid);
}
