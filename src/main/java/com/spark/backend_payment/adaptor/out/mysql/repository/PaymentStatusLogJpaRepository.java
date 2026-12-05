package com.spark.backend_payment.adaptor.out.mysql.repository;

import com.spark.backend_payment.adaptor.out.mysql.entity.PaymentStatusLogEntity;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PaymentStatusLogJpaRepository extends JpaRepository<PaymentStatusLogEntity, Long> {

	List<PaymentStatusLogEntity> findByPaymentUuidOrderByCreatedAtAsc(String paymentUuid);
}
