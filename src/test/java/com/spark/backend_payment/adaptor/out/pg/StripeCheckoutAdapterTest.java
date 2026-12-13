package com.spark.backend_payment.adaptor.out.pg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.spark.backend_payment.common.error.ErrorCode;
import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.ApiException;
import com.stripe.exception.AuthenticationException;
import com.stripe.exception.CardException;
import com.stripe.exception.IdempotencyException;
import com.stripe.exception.InvalidRequestException;
import com.stripe.exception.PermissionException;
import com.stripe.exception.RateLimitException;
import com.stripe.exception.StripeException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class StripeCheckoutAdapterTest {

	@Test
	@DisplayName("resource_missing 또는 HTTP 404만 Session 부재로 본다")
	void detectsResourceMissing() {
		InvalidRequestException missing = mock(InvalidRequestException.class);
		when(missing.getStatusCode()).thenReturn(404);
		when(missing.getCode()).thenReturn("resource_missing");
		assertThat(StripeCheckoutAdapter.isResourceMissing(missing)).isTrue();
		assertThat(StripeCheckoutAdapter.classifyRetrieveFailure(missing)).isNull();

		InvalidRequestException byCode = mock(InvalidRequestException.class);
		when(byCode.getStatusCode()).thenReturn(400);
		when(byCode.getCode()).thenReturn("resource_missing");
		assertThat(StripeCheckoutAdapter.classifyRetrieveFailure(byCode)).isNull();

		InvalidRequestException other = mock(InvalidRequestException.class);
		when(other.getStatusCode()).thenReturn(400);
		when(other.getCode()).thenReturn("parameter_invalid");
		assertThat(StripeCheckoutAdapter.classifyRetrieveFailure(other))
				.isEqualTo(ErrorCode.BAD_GATEWAY);
	}

	@Test
	@DisplayName("429·연결실패·5xx는 BAD_GATEWAY, 인증/권한은 INTERNAL_SERVER_ERROR다")
	void mapsTransientAndAuthFailures() {
		assertThat(StripeCheckoutAdapter.classifyRetrieveFailure(mock(ApiConnectionException.class)))
				.isEqualTo(ErrorCode.BAD_GATEWAY);

		RateLimitException rateLimit = mock(RateLimitException.class);
		when(rateLimit.getStatusCode()).thenReturn(429);
		assertThat(StripeCheckoutAdapter.classifyRetrieveFailure(rateLimit))
				.isEqualTo(ErrorCode.BAD_GATEWAY);

		StripeException serverError = mock(StripeException.class);
		when(serverError.getStatusCode()).thenReturn(503);
		when(serverError.getCode()).thenReturn("api_error");
		assertThat(StripeCheckoutAdapter.classifyRetrieveFailure(serverError))
				.isEqualTo(ErrorCode.BAD_GATEWAY);

		assertThat(StripeCheckoutAdapter.classifyRetrieveFailure(mock(AuthenticationException.class)))
				.isEqualTo(ErrorCode.INTERNAL_SERVER_ERROR);
		assertThat(StripeCheckoutAdapter.classifyRetrieveFailure(mock(PermissionException.class)))
				.isEqualTo(ErrorCode.INTERNAL_SERVER_ERROR);
	}

	@Test
	@DisplayName("idempotency_key_in_use(409)는 처리 중 충돌로 분류한다")
	void classifiesIdempotencyKeyInUseAsInProgress() {
		ApiException inUse = mock(ApiException.class);
		when(inUse.getStatusCode()).thenReturn(409);
		when(inUse.getCode()).thenReturn("idempotency_key_in_use");
		when(inUse.getMessage())
				.thenReturn(
						"There is currently another in-progress request using this Idempotent Key");

		assertThat(StripeCheckoutAdapter.isIdempotencyRequestInProgress(inUse)).isTrue();
		assertThat(StripeCheckoutAdapter.isIdempotencyParameterMismatch(inUse)).isFalse();
	}

	@Test
	@DisplayName("코드 없는 409라도 in-progress 메시지면 처리 중 충돌로 본다")
	void classifies409InProgressMessage() {
		ApiException conflict = mock(ApiException.class);
		when(conflict.getStatusCode()).thenReturn(409);
		when(conflict.getCode()).thenReturn(null);
		when(conflict.getMessage())
				.thenReturn("There is currently another in-progress request using this Idempotent Key");

		assertThat(StripeCheckoutAdapter.isIdempotencyRequestInProgress(conflict)).isTrue();
	}

	@Test
	@DisplayName("일반 409는 멱등 처리 중 충돌로 보지 않는다")
	void doesNotTreatArbitrary409AsInProgress() {
		ApiException otherConflict = mock(ApiException.class);
		when(otherConflict.getStatusCode()).thenReturn(409);
		when(otherConflict.getCode()).thenReturn("resource_already_exists");
		when(otherConflict.getMessage()).thenReturn("A resource with that id already exists");

		assertThat(StripeCheckoutAdapter.isIdempotencyRequestInProgress(otherConflict)).isFalse();
	}

	@Test
	@DisplayName("IdempotencyException(파라미터 불일치)은 처리 중 충돌이 아니다")
	void classifiesParameterMismatchSeparately() {
		IdempotencyException mismatch = new IdempotencyException(
				"Keys for idempotent requests can only be used with the same parameters they were first used with.",
				"req_test",
				null,
				400);

		assertThat(StripeCheckoutAdapter.isIdempotencyParameterMismatch(mismatch)).isTrue();
		assertThat(StripeCheckoutAdapter.isIdempotencyRequestInProgress(mismatch)).isFalse();
		assertThat(StripeCheckoutAdapter.isDefinitiveSessionCreationRejection(mismatch)).isFalse();
	}

	@Test
	@DisplayName("InvalidRequest·인증 오류는 Session 미생성 확정으로 본다")
	void classifiesDefinitiveCreateRejections() {
		InvalidRequestException invalid = mock(InvalidRequestException.class);
		when(invalid.getStatusCode()).thenReturn(400);
		when(invalid.getCode()).thenReturn("parameter_invalid");
		assertThat(StripeCheckoutAdapter.isDefinitiveSessionCreationRejection(invalid)).isTrue();

		assertThat(StripeCheckoutAdapter.isDefinitiveSessionCreationRejection(
						mock(AuthenticationException.class)))
				.isTrue();
		assertThat(StripeCheckoutAdapter.isDefinitiveSessionCreationRejection(
						mock(PermissionException.class)))
				.isTrue();
		assertThat(StripeCheckoutAdapter.isDefinitiveSessionCreationRejection(mock(CardException.class)))
				.isTrue();
	}

	@Test
	@DisplayName("연결 실패·429·5xx는 Session 생성 여부 불확실로 본다")
	void classifiesUncertainCreateFailures() {
		assertThat(StripeCheckoutAdapter.isDefinitiveSessionCreationRejection(
						mock(ApiConnectionException.class)))
				.isFalse();

		RateLimitException rateLimit = mock(RateLimitException.class);
		when(rateLimit.getStatusCode()).thenReturn(429);
		assertThat(StripeCheckoutAdapter.isDefinitiveSessionCreationRejection(rateLimit)).isFalse();

		ApiException serverError = mock(ApiException.class);
		when(serverError.getStatusCode()).thenReturn(503);
		when(serverError.getCode()).thenReturn("api_error");
		assertThat(StripeCheckoutAdapter.isDefinitiveSessionCreationRejection(serverError)).isFalse();

		ApiException inUse = mock(ApiException.class);
		when(inUse.getStatusCode()).thenReturn(409);
		when(inUse.getCode()).thenReturn("idempotency_key_in_use");
		when(inUse.getMessage()).thenReturn("There is currently another in-progress request");
		assertThat(StripeCheckoutAdapter.isDefinitiveSessionCreationRejection(inUse)).isFalse();
	}

	@Test
	@DisplayName("Expire 연결실패·429·5xx는 BAD_GATEWAY, 이미 종료/부재는 재조회(null)다")
	void classifiesExpireFailures() {
		assertThat(StripeCheckoutAdapter.classifyExpireFailure(mock(ApiConnectionException.class)))
				.isEqualTo(ErrorCode.BAD_GATEWAY);

		RateLimitException rateLimit = mock(RateLimitException.class);
		when(rateLimit.getStatusCode()).thenReturn(429);
		assertThat(StripeCheckoutAdapter.classifyExpireFailure(rateLimit)).isEqualTo(ErrorCode.BAD_GATEWAY);

		StripeException serverError = mock(StripeException.class);
		when(serverError.getStatusCode()).thenReturn(503);
		assertThat(StripeCheckoutAdapter.classifyExpireFailure(serverError)).isEqualTo(ErrorCode.BAD_GATEWAY);

		assertThat(StripeCheckoutAdapter.classifyExpireFailure(mock(AuthenticationException.class)))
				.isEqualTo(ErrorCode.INTERNAL_SERVER_ERROR);

		InvalidRequestException missing = mock(InvalidRequestException.class);
		when(missing.getStatusCode()).thenReturn(404);
		when(missing.getCode()).thenReturn("resource_missing");
		assertThat(StripeCheckoutAdapter.classifyExpireFailure(missing)).isNull();

		InvalidRequestException alreadyComplete = mock(InvalidRequestException.class);
		when(alreadyComplete.getStatusCode()).thenReturn(400);
		when(alreadyComplete.getCode()).thenReturn("session_expired");
		assertThat(StripeCheckoutAdapter.classifyExpireFailure(alreadyComplete)).isNull();
	}
}
