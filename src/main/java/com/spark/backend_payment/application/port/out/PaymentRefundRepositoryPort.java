package com.spark.backend_payment.application.port.out;

import com.spark.backend_payment.domain.model.PaymentRefund;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PaymentRefundRepositoryPort {

	void save(PaymentRefund refund);

	Optional<PaymentRefund> findByRefundUuid(UUID refundUuid);

	Optional<PaymentRefund> findByIdempotencyKey(String idempotencyKey);

	List<PaymentRefund> findByPaymentUuid(UUID paymentUuid);
}
