package com.spark.backend_payment.adaptor.out.mysql.repository;

import com.spark.backend_payment.adaptor.out.mysql.entity.PaymentWebhookEntity;
import org.springframework.data.jpa.repository.JpaRepository;

// 웹훅 처리 Port 도입 전까지 Entity 매핑 검증용으로만 사용한다.
public interface PaymentWebhookJpaRepository extends JpaRepository<PaymentWebhookEntity, String> {}
