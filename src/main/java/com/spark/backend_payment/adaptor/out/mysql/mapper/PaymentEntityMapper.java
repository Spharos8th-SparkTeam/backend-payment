package com.spark.backend_payment.adaptor.out.mysql.mapper;

import com.spark.backend_payment.adaptor.out.mysql.entity.PaymentEntity;
import com.spark.backend_payment.adaptor.out.mysql.entity.PaymentStatusLogEntity;
import com.spark.backend_payment.domain.model.CurrencyCode;
import com.spark.backend_payment.domain.model.Money;
import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentStatusChange;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
public class PaymentEntityMapper {

	public PaymentEntity toEntity(Payment payment) {
		return new PaymentEntity(
				payment.getPaymentUuid().toString(),
				payment.getTradeUuid().toString(),
				payment.getBuyerUuid().toString(),
				payment.getProductUuid().toString(),
				payment.getAmount().getAmount(),
				payment.getAmount().getCurrency().name(),
				payment.getMethod(),
				payment.getStatus(),
				payment.getProvider(),
				payment.getProviderSessionId(),
				payment.getProviderIntentId(),
				payment.getProviderChargeId(),
				payment.getProductNameSnapshot(),
				payment.getTermsCode(),
				payment.getTermsVersion(),
				payment.getTermsAgreedAt(),
				payment.getIdempotencyKey(),
				payment.getApprovedAt(),
				payment.getFailedAt(),
				payment.getCanceledAt(),
				payment.getFailureCode(),
				payment.getFailureReason());
	}

	public void updatePaymentResult(PaymentEntity entity, Payment payment) {
		entity.updatePaymentResult(
				payment.getStatus(),
				payment.getProviderSessionId(),
				payment.getProviderIntentId(),
				payment.getProviderChargeId(),
				payment.getApprovedAt(),
				payment.getFailedAt(),
				payment.getCanceledAt(),
				payment.getFailureCode(),
				payment.getFailureReason());
	}

	public Payment toDomain(PaymentEntity entity) {
		return Payment.restore(
				UUID.fromString(entity.getPaymentUuid()),
				UUID.fromString(entity.getTradeUuid()),
				UUID.fromString(entity.getBuyerUuid()),
				UUID.fromString(entity.getProductUuid()),
				Money.of(entity.getAmount(), CurrencyCode.valueOf(entity.getCurrencyCode())),
				entity.getMethodCode(),
				entity.getProviderName(),
				entity.getProductNameSnapshot(),
				entity.getTermsCode(),
				entity.getTermsVersion(),
				entity.getTermsAgreedAt(),
				entity.getIdempotencyKey(),
				entity.getStatus(),
				entity.getProviderSessionId(),
				entity.getProviderIntentId(),
				entity.getProviderChargeId(),
				entity.getApprovedAt(),
				entity.getFailedAt(),
				entity.getCanceledAt(),
				entity.getFailureCode(),
				entity.getFailureReason());
	}

	public PaymentStatusLogEntity toStatusLogEntity(UUID paymentUuid, PaymentStatusChange change) {
		return new PaymentStatusLogEntity(
				paymentUuid.toString(),
				change.previousStatus(),
				change.currentStatus(),
				change.changeSource(),
				change.reason());
	}
}
