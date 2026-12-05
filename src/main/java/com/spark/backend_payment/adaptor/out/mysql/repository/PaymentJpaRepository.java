package com.spark.backend_payment.adaptor.out.mysql.repository;

import com.spark.backend_payment.adaptor.out.mysql.entity.PaymentEntity;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentJpaRepository extends JpaRepository<PaymentEntity, Long> {

	Optional<PaymentEntity> findByPaymentUuid(String paymentUuid);

	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select p from PaymentEntity p where p.paymentUuid = :paymentUuid")
	Optional<PaymentEntity> findByPaymentUuidForUpdate(@Param("paymentUuid") String paymentUuid);

	Optional<PaymentEntity> findByIdempotencyKey(String idempotencyKey);

	List<PaymentEntity> findByTradeUuid(String tradeUuid);
}
