package com.spark.backend_payment.adaptor.in.web.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Date;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class LoginMemberTest {

	private static final UUID MEMBER_ID = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
	/** 테스트 전용 비밀. 운영·공유 비밀키와 무관하다. */
	private static final String TEST_SECRET_BASE64 = Base64.getEncoder()
			.encodeToString("payment-test-internal-token-secret-01".getBytes(StandardCharsets.UTF_8));
	private static final SecretKey TEST_KEY =
			Keys.hmacShaKeyFor(Base64.getDecoder().decode(TEST_SECRET_BASE64));

	@AfterEach
	void clearRequest() {
		RequestContextHolder.resetRequestAttributes();
	}

	@Test
	@DisplayName("내부 토큰 subject와 회원 UUID가 일치하면 통과한다")
	void acceptsMatchingMemberUuid() {
		bind(token(MEMBER_ID, Instant.now().plus(1, ChronoUnit.MINUTES)));

		assertThat(loginMember().requireMatching(MEMBER_ID)).isEqualTo(MEMBER_ID);
	}

	@Test
	@DisplayName("내부 토큰 subject와 회원 UUID가 다르면 FORBIDDEN이다")
	void rejectsMismatchedMemberUuid() {
		bind(token(MEMBER_ID, Instant.now().plus(1, ChronoUnit.MINUTES)));

		assertThatThrownBy(() -> loginMember().requireMatching(UUID.randomUUID()))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.FORBIDDEN);
	}

	@Test
	@DisplayName("회원 UUID가 null이면 BUSINESS_MALFORMED_DATA다")
	void rejectsNullMemberUuid() {
		bind(token(MEMBER_ID, Instant.now().plus(1, ChronoUnit.MINUTES)));

		assertThatThrownBy(() -> loginMember().requireMatching(null))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.BUSINESS_MALFORMED_DATA);
	}

	@Test
	@DisplayName("내부 토큰이 없으면 UNAUTHORIZED다")
	void rejectsMissingInternalToken() {
		MockHttpServletRequest request = new MockHttpServletRequest();
		RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

		assertThatThrownBy(() -> loginMember().requireMatching(MEMBER_ID))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.UNAUTHORIZED);
	}

	@Test
	@DisplayName("내부 토큰이 빈 문자열이면 UNAUTHORIZED다")
	void rejectsBlankInternalToken() {
		MockHttpServletRequest request = new MockHttpServletRequest();
		request.addHeader(LoginMember.INTERNAL_TOKEN_HEADER, "  ");
		RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

		assertThatThrownBy(() -> loginMember().requireMatching(MEMBER_ID))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.UNAUTHORIZED);
	}

	@Test
	@DisplayName("잘못된 형식의 내부 토큰은 UNAUTHORIZED다")
	void rejectsMalformedInternalToken() {
		bind("not-a-jwt");

		assertThatThrownBy(() -> loginMember().requireMatching(MEMBER_ID))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.UNAUTHORIZED);
	}

	@Test
	@DisplayName("서명이 유효하지 않으면 UNAUTHORIZED다")
	void rejectsInvalidSignature() {
		SecretKey otherKey = Keys.hmacShaKeyFor(
				"other-test-internal-token-secret-key!".getBytes(StandardCharsets.UTF_8));
		String forged = Jwts.builder()
				.subject(MEMBER_ID.toString())
				.expiration(Date.from(Instant.now().plus(1, ChronoUnit.MINUTES)))
				.signWith(otherKey)
				.compact();
		bind(forged);

		assertThatThrownBy(() -> loginMember().requireMatching(MEMBER_ID))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.UNAUTHORIZED);
	}

	@Test
	@DisplayName("만료된 내부 토큰은 UNAUTHORIZED다")
	void rejectsExpiredInternalToken() {
		bind(token(MEMBER_ID, Instant.now().minus(1, ChronoUnit.MINUTES)));

		assertThatThrownBy(() -> loginMember().requireMatching(MEMBER_ID))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.UNAUTHORIZED);
	}

	@Test
	@DisplayName("만료 클레임이 없으면 UNAUTHORIZED다")
	void rejectsMissingExpirationClaim() {
		String token = Jwts.builder()
				.subject(MEMBER_ID.toString())
				.signWith(TEST_KEY)
				.compact();
		bind(token);

		assertThatThrownBy(() -> loginMember().requireMatching(MEMBER_ID))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.UNAUTHORIZED);
	}

	@Test
	@DisplayName("subject가 없으면 UNAUTHORIZED다")
	void rejectsMissingSubject() {
		String token = Jwts.builder()
				.expiration(Date.from(Instant.now().plus(1, ChronoUnit.MINUTES)))
				.signWith(TEST_KEY)
				.compact();
		bind(token);

		assertThatThrownBy(() -> loginMember().requireMatching(MEMBER_ID))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.UNAUTHORIZED);
	}

	@Test
	@DisplayName("subject가 UUID가 아니면 UNAUTHORIZED다")
	void rejectsNonUuidSubject() {
		String token = Jwts.builder()
				.subject("not-a-uuid")
				.expiration(Date.from(Instant.now().plus(1, ChronoUnit.MINUTES)))
				.signWith(TEST_KEY)
				.compact();
		bind(token);

		assertThatThrownBy(() -> loginMember().requireMatching(MEMBER_ID))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.UNAUTHORIZED);
	}

	@Test
	@DisplayName("비밀키가 없으면 기동 시 실패한다")
	void failsWhenSecretMissing() {
		assertThatThrownBy(() -> new LoginMember(new MockEnvironment()))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("GATEWAY_INTERNAL_TOKEN_SECRET");
	}

	@Test
	@DisplayName("비밀키가 Base64가 아니면 기동 시 실패한다")
	void failsWhenSecretIsNotBase64() {
		MockEnvironment environment = new MockEnvironment();
		environment.setProperty("GATEWAY_INTERNAL_TOKEN_SECRET", "@@@not-base64@@@");

		assertThatThrownBy(() -> new LoginMember(environment))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("Base64");
	}

	@Test
	@DisplayName("비밀키가 32바이트 미만이면 기동 시 실패한다")
	void failsWhenSecretTooShort() {
		MockEnvironment environment = new MockEnvironment();
		environment.setProperty(
				"GATEWAY_INTERNAL_TOKEN_SECRET",
				Base64.getEncoder().encodeToString("too-short".getBytes(StandardCharsets.UTF_8)));

		assertThatThrownBy(() -> new LoginMember(environment))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("32바이트");
	}

	private static LoginMember loginMember() {
		MockEnvironment environment = new MockEnvironment();
		environment.setProperty("GATEWAY_INTERNAL_TOKEN_SECRET", TEST_SECRET_BASE64);
		return new LoginMember(environment);
	}

	private static void bind(String internalToken) {
		MockHttpServletRequest request = new MockHttpServletRequest();
		request.addHeader(LoginMember.INTERNAL_TOKEN_HEADER, internalToken);
		RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
	}

	private static String token(UUID memberId, Instant expiration) {
		return Jwts.builder()
				.id(UUID.randomUUID().toString())
				.subject(memberId.toString())
				.claim("memberId", memberId.toString())
				.issuedAt(Date.from(Instant.now().minus(1, ChronoUnit.SECONDS)))
				.expiration(Date.from(expiration))
				.signWith(TEST_KEY)
				.compact();
	}
}
