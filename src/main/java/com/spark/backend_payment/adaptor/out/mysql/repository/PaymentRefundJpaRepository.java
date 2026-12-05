package com.spark.backend_payment.adaptor.out.mysql.repository;

import com.spark.backend_payment.adaptor.out.mysql.entity.PaymentRefundEntity;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PaymentRefundJpaRepository extends JpaRepository<PaymentRefundEntity, Long> {

	Optional<PaymentRefundEntity> findByRefundUuid(String refundUuid);

	Optional<PaymentRefundEntity> findByIdempotencyKey(String idempotencyKey);

	List<PaymentRefundEntity> findByPaymentUuid(String paymentUuid);
}
