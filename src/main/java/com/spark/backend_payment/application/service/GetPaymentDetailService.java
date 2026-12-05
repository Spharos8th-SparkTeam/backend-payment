package com.spark.backend_payment.application.service;

import com.spark.backend_payment.application.port.in.GetPaymentDetailUseCase;
import com.spark.backend_payment.application.port.in.PaymentDetailResult;
import com.spark.backend_payment.application.port.out.PaymentLoad;
import com.spark.backend_payment.application.port.out.PaymentRefundRepositoryPort;
import com.spark.backend_payment.application.port.out.PaymentRepositoryPort;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentRefund;
import com.spark.backend_payment.domain.model.RefundStatus;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class GetPaymentDetailService implements GetPaymentDetailUseCase {

	private static final int MAX_QUERY_YEARS = 5;

	private final PaymentRepositoryPort paymentRepositoryPort;
	private final PaymentRefundRepositoryPort paymentRefundRepositoryPort;

	public GetPaymentDetailService(
			PaymentRepositoryPort paymentRepositoryPort,
			PaymentRefundRepositoryPort paymentRefundRepositoryPort) {
		this.paymentRepositoryPort = paymentRepositoryPort;
		this.paymentRefundRepositoryPort = paymentRefundRepositoryPort;
	}

	@Override
	@Transactional(readOnly = true)
	public PaymentDetailResult getPaymentDetail(UUID paymentUuid, UUID buyerUuid, Instant inquiredAt) {
		Objects.requireNonNull(paymentUuid, "paymentUuid");
		Objects.requireNonNull(buyerUuid, "buyerUuid");
		Objects.requireNonNull(inquiredAt, "inquiredAt");

		PaymentLoad load = paymentRepositoryPort
				.findPaymentLoadByPaymentUuid(paymentUuid)
				.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));

		if (isOutsideRetentionPeriod(load.createdAt(), inquiredAt)) {
			throw new BusinessException(ErrorCode.NOT_FOUND);
		}

		Payment payment = load.payment();
		payment.verifyBuyer(buyerUuid);

		return toResult(payment, load.createdAt(), resolveRefundedAt(paymentUuid));
	}

	private static boolean isOutsideRetentionPeriod(Instant createdAt, Instant inquiredAt) {
		Instant cutoff = inquiredAt.atZone(ZoneOffset.UTC).minusYears(MAX_QUERY_YEARS).toInstant();
		return createdAt.isBefore(cutoff);
	}

	private Instant resolveRefundedAt(UUID paymentUuid) {
		return paymentRefundRepositoryPort.findByPaymentUuid(paymentUuid).stream()
				.filter(refund -> refund.getStatus() == RefundStatus.SUCCEEDED)
				.map(PaymentRefund::getCompletedAt)
				.filter(Objects::nonNull)
				.max(Comparator.naturalOrder())
				.orElse(null);
	}

	private static PaymentDetailResult toResult(Payment payment, Instant createdAt, Instant refundedAt) {
		return new PaymentDetailResult(
				payment.getPaymentUuid(),
				payment.getTradeUuid(),
				payment.getProductUuid(),
				payment.getProductNameSnapshot(),
				payment.getAmount().getAmount(),
				payment.getAmount().getCurrency().name(),
				payment.getMethod().name(),
				payment.getStatus().name(),
				createdAt,
				payment.getApprovedAt(),
				payment.getCanceledAt(),
				refundedAt);
	}
}
