package com.spark.backend_payment.adaptor.out.mysql.mapper;

import com.spark.backend_payment.adaptor.out.mysql.entity.PaymentRefundEntity;
import com.spark.backend_payment.domain.model.CurrencyCode;
import com.spark.backend_payment.domain.model.Money;
import com.spark.backend_payment.domain.model.PaymentRefund;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
public class PaymentRefundEntityMapper {

	public PaymentRefundEntity toEntity(PaymentRefund refund) {
		return new PaymentRefundEntity(
				refund.getRefundUuid().toString(),
				refund.getPaymentUuid().toString(),
				refund.getAmount().getAmount(),
				refund.getAmount().getCurrency().name(),
				refund.getStatus(),
				refund.getReason(),
				refund.getProviderRefundId(),
				refund.getIdempotencyKey(),
				refund.getFailureReason(),
				refund.getCompletedAt());
	}

	public void updateRefundResult(PaymentRefundEntity entity, PaymentRefund refund) {
		entity.updateRefundResult(
				refund.getStatus(),
				refund.getProviderRefundId(),
				refund.getFailureReason(),
				refund.getCompletedAt());
	}

	public PaymentRefund toDomain(PaymentRefundEntity entity) {
		return PaymentRefund.restore(
				UUID.fromString(entity.getRefundUuid()),
				UUID.fromString(entity.getPaymentUuid()),
				Money.of(entity.getAmount(), CurrencyCode.valueOf(entity.getCurrencyCode())),
				entity.getReason(),
				entity.getIdempotencyKey(),
				entity.getStatus(),
				entity.getProviderRefundId(),
				entity.getFailureReason(),
				entity.getCompletedAt(),
				entity.getCreatedAt());
	}
}
