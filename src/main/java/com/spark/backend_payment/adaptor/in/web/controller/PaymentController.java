package com.spark.backend_payment.adaptor.in.web.controller;

import com.spark.backend_payment.adaptor.in.web.auth.LoginMember;
import com.spark.backend_payment.adaptor.in.web.request.CreatePaymentRequest;
import com.spark.backend_payment.adaptor.in.web.request.RefundPaymentRequest;
import com.spark.backend_payment.adaptor.in.web.response.CancelPaymentResponse;
import com.spark.backend_payment.adaptor.in.web.response.CreatePaymentResponse;
import com.spark.backend_payment.adaptor.in.web.response.PaymentDetailResponse;
import com.spark.backend_payment.adaptor.in.web.response.RefundDetailResponse;
import com.spark.backend_payment.adaptor.in.web.response.RefundPaymentResponse;
import com.spark.backend_payment.application.port.in.CancelPaymentResult;
import com.spark.backend_payment.application.port.in.CancelPaymentUseCase;
import com.spark.backend_payment.application.port.in.CreatePaymentResult;
import com.spark.backend_payment.application.port.in.CreatePaymentUseCase;
import com.spark.backend_payment.application.port.in.CreatePaymentUseCase.CreatePaymentCommand;
import com.spark.backend_payment.application.port.in.GetPaymentDetailUseCase;
import com.spark.backend_payment.application.port.in.GetRefundDetailUseCase;
import com.spark.backend_payment.application.port.in.PaymentDetailResult;
import com.spark.backend_payment.application.port.in.RefundDetailResult;
import com.spark.backend_payment.application.port.in.RefundPaymentResult;
import com.spark.backend_payment.application.port.in.RefundPaymentUseCase;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.common.response.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Payments", description = "결제 API")
@RestController
@RequestMapping("/api/v1/payments")
public class PaymentController {

	public static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";

	private final GetPaymentDetailUseCase getPaymentDetailUseCase;
	private final CreatePaymentUseCase createPaymentUseCase;
	private final CancelPaymentUseCase cancelPaymentUseCase;
	private final RefundPaymentUseCase refundPaymentUseCase;
	private final GetRefundDetailUseCase getRefundDetailUseCase;
	private final LoginMember loginMember;

	public PaymentController(
			GetPaymentDetailUseCase getPaymentDetailUseCase,
			CreatePaymentUseCase createPaymentUseCase,
			CancelPaymentUseCase cancelPaymentUseCase,
			RefundPaymentUseCase refundPaymentUseCase,
			GetRefundDetailUseCase getRefundDetailUseCase,
			LoginMember loginMember) {
		this.getPaymentDetailUseCase = getPaymentDetailUseCase;
		this.createPaymentUseCase = createPaymentUseCase;
		this.cancelPaymentUseCase = cancelPaymentUseCase;
		this.refundPaymentUseCase = refundPaymentUseCase;
		this.getRefundDetailUseCase = getRefundDetailUseCase;
		this.loginMember = loginMember;
	}

	@Operation(
			summary = "결제 요청 생성",
			description =
					"Stripe Checkout Session을 생성하고 checkoutUrl을 반환한다. 동일 멱등 키의 FAILED/CANCELED 결제는 409/4905로 신규 키 사용 가능 여부를 알린다.")
	@PostMapping
	public ResponseEntity<ApiResponse<CreatePaymentResponse>> createPayment(
			@Valid @RequestBody CreatePaymentRequest request,
			@Parameter(
							name = LoginMember.MEMBER_UUID_HEADER,
							description = "Gateway가 전달하는 인증된 회원 UUID",
							required = true,
							in = ParameterIn.HEADER,
							schema = @Schema(type = "string", format = "uuid"))
					@RequestHeader(LoginMember.MEMBER_UUID_HEADER)
					UUID memberUuid,
			@Parameter(
							name = IDEMPOTENCY_KEY_HEADER,
							description = "결제 요청 멱등 키",
							required = true,
							in = ParameterIn.HEADER)
					@RequestHeader(IDEMPOTENCY_KEY_HEADER)
					String idempotencyKey,
			HttpServletRequest httpServletRequest) {
		UUID authenticatedMemberUuid = loginMember.requireMatching(memberUuid);
		String internalToken = httpServletRequest.getHeader(LoginMember.INTERNAL_TOKEN_HEADER);
		if (internalToken == null || internalToken.isBlank()) {
			throw new BusinessException(ErrorCode.UNAUTHORIZED);
		}

		CreatePaymentResult result = createPaymentUseCase.createPayment(
				new CreatePaymentCommand(
						authenticatedMemberUuid,
						internalToken,
						idempotencyKey,
						request.tradeUuid(),
						request.methodCode(),
						request.termsCode(),
						request.termsVersion(),
						Boolean.TRUE.equals(request.termsAgreed())));

		HttpStatus status = result.reused() ? HttpStatus.OK : HttpStatus.CREATED;
		return ResponseEntity.status(status)
				.body(ApiResponse.success(CreatePaymentResponse.from(result)));
	}

	@Operation(summary = "결제 상세 조회", description = "구매자 본인의 결제 상세 정보를 조회한다.")
	@GetMapping("/{paymentUuid}")
	public ApiResponse<PaymentDetailResponse> getPaymentDetail(
			@PathVariable UUID paymentUuid,
			@Parameter(
							name = LoginMember.MEMBER_UUID_HEADER,
							description = "Gateway가 전달하는 인증된 회원 UUID",
							required = true,
							in = ParameterIn.HEADER,
							schema = @Schema(type = "string", format = "uuid"))
					@RequestHeader(LoginMember.MEMBER_UUID_HEADER)
					UUID memberUuid) {
		UUID authenticatedMemberUuid = loginMember.requireMatching(memberUuid);
		PaymentDetailResult result =
				getPaymentDetailUseCase.getPaymentDetail(paymentUuid, authenticatedMemberUuid, Instant.now());
		return ApiResponse.success(PaymentDetailResponse.from(result));
	}

	@Operation(
			summary = "결제 취소",
			description = "승인 전(READY/PROCESSING) 결제를 취소한다. Stripe Checkout Session이 open이면 Expire한다.")
	@PostMapping("/{paymentUuid}/cancel")
	public ApiResponse<CancelPaymentResponse> cancelPayment(
			@PathVariable UUID paymentUuid,
			@Parameter(
							name = LoginMember.MEMBER_UUID_HEADER,
							description = "Gateway가 전달하는 인증된 회원 UUID",
							required = true,
							in = ParameterIn.HEADER,
							schema = @Schema(type = "string", format = "uuid"))
					@RequestHeader(LoginMember.MEMBER_UUID_HEADER)
					UUID memberUuid) {
		UUID authenticatedMemberUuid = loginMember.requireMatching(memberUuid);
		CancelPaymentResult result =
				cancelPaymentUseCase.cancelPayment(paymentUuid, authenticatedMemberUuid);
		return ApiResponse.success(CancelPaymentResponse.from(result));
	}

	@Operation(
			summary = "결제 환불",
			description = "승인 완료(SUCCEEDED) 결제를 전액 환불한다. Stripe Refund가 pending이면 refundStatus=PROCESSING을 반환한다.")
	@PostMapping("/{paymentUuid}/refund")
	public ApiResponse<RefundPaymentResponse> refundPayment(
			@PathVariable UUID paymentUuid,
			@Valid @RequestBody RefundPaymentRequest request,
			@Parameter(
							name = LoginMember.MEMBER_UUID_HEADER,
							description = "Gateway가 전달하는 인증된 회원 UUID",
							required = true,
							in = ParameterIn.HEADER,
							schema = @Schema(type = "string", format = "uuid"))
					@RequestHeader(LoginMember.MEMBER_UUID_HEADER)
					UUID memberUuid,
			@Parameter(
							name = IDEMPOTENCY_KEY_HEADER,
							description = "환불 요청 멱등 키",
							required = true,
							in = ParameterIn.HEADER)
					@RequestHeader(IDEMPOTENCY_KEY_HEADER)
					String idempotencyKey) {
		UUID authenticatedMemberUuid = loginMember.requireMatching(memberUuid);
		RefundPaymentResult result = refundPaymentUseCase.refundPayment(
				paymentUuid, authenticatedMemberUuid, request.reason(), idempotencyKey);
		return ApiResponse.success(RefundPaymentResponse.from(result));
	}

	@Operation(
			summary = "결제 환불 정보 조회",
			description =
					"구매자 본인의 가장 최근 환불 요청 상세를 조회한다. READY, PROCESSING, SUCCEEDED, FAILED 모두 반환한다.")
	@GetMapping("/{paymentUuid}/refund")
	public ApiResponse<RefundDetailResponse> getRefundDetail(
			@PathVariable UUID paymentUuid,
			@Parameter(
							name = LoginMember.MEMBER_UUID_HEADER,
							description = "Gateway가 전달하는 인증된 회원 UUID",
							required = true,
							in = ParameterIn.HEADER,
							schema = @Schema(type = "string", format = "uuid"))
					@RequestHeader(LoginMember.MEMBER_UUID_HEADER)
					UUID memberUuid) {
		UUID authenticatedMemberUuid = loginMember.requireMatching(memberUuid);
		RefundDetailResult result =
				getRefundDetailUseCase.getRefundDetail(paymentUuid, authenticatedMemberUuid);
		return ApiResponse.success(RefundDetailResponse.from(result));
	}
}
