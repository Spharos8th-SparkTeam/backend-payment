package com.spark.backend_payment.application.service;

import com.spark.backend_payment.application.port.in.GetRefundDetailUseCase;
import com.spark.backend_payment.application.port.in.RefundDetailResult;
import com.spark.backend_payment.application.port.out.PaymentRefundRepositoryPort;
import com.spark.backend_payment.application.port.out.PaymentRepositoryPort;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentRefund;
import com.spark.backend_payment.domain.model.RefundStatus;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class GetRefundDetailService implements GetRefundDetailUseCase {

	private static final Comparator<PaymentRefund> LATEST_REFUND =
			Comparator.comparing(
							PaymentRefund::getCreatedAt, Comparator.nullsFirst(Comparator.naturalOrder()))
					.thenComparing(refund -> refund.getRefundUuid().toString());

	private final PaymentRepositoryPort paymentRepositoryPort;
	private final PaymentRefundRepositoryPort paymentRefundRepositoryPort;

	public GetRefundDetailService(
			PaymentRepositoryPort paymentRepositoryPort,
			PaymentRefundRepositoryPort paymentRefundRepositoryPort) {
		this.paymentRepositoryPort = paymentRepositoryPort;
		this.paymentRefundRepositoryPort = paymentRefundRepositoryPort;
	}

	@Override
	@Transactional(readOnly = true)
	public RefundDetailResult getRefundDetail(UUID paymentUuid, UUID buyerUuid) {
		Objects.requireNonNull(paymentUuid, "paymentUuid");
		Objects.requireNonNull(buyerUuid, "buyerUuid");

		Payment payment = paymentRepositoryPort
				.findByPaymentUuid(paymentUuid)
				.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
		payment.verifyBuyer(buyerUuid);

		List<PaymentRefund> refunds = paymentRefundRepositoryPort.findByPaymentUuid(paymentUuid);
		PaymentRefund latest = refunds.stream()
				.max(LATEST_REFUND)
				.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));

		return toResult(latest);
	}

	private static RefundDetailResult toResult(PaymentRefund refund) {
		return new RefundDetailResult(
				refund.getRefundUuid(),
				refund.getPaymentUuid(),
				refund.getAmount().getAmount(),
				refund.getAmount().getCurrency().name(),
				refund.getStatus().name(),
				refund.getReason(),
				refund.getCreatedAt(),
				resolveRefundedAt(refund));
	}

	private static Instant resolveRefundedAt(PaymentRefund refund) {
		if (refund.getStatus() != RefundStatus.SUCCEEDED) {
			return null;
		}
		return refund.getCompletedAt();
	}
}
