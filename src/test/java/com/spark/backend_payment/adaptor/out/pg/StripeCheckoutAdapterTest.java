package com.spark.backend_payment.adaptor.out.pg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.spark.backend_payment.common.error.ErrorCode;
import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.AuthenticationException;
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
}
