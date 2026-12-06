package com.spark.backend_payment.adaptor.in.web.controller;

import com.spark.backend_payment.adaptor.in.web.auth.LoginMember;
import com.spark.backend_payment.adaptor.in.web.response.PaymentDetailResponse;
import com.spark.backend_payment.application.port.in.GetPaymentDetailUseCase;
import com.spark.backend_payment.application.port.in.PaymentDetailResult;
import com.spark.backend_payment.common.response.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Instant;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Payments", description = "결제 API")
@RestController
@RequestMapping("/api/v1/payments")
public class PaymentController {

	private final GetPaymentDetailUseCase getPaymentDetailUseCase;
	private final LoginMember loginMember;

	public PaymentController(GetPaymentDetailUseCase getPaymentDetailUseCase, LoginMember loginMember) {
		this.getPaymentDetailUseCase = getPaymentDetailUseCase;
		this.loginMember = loginMember;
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
}
