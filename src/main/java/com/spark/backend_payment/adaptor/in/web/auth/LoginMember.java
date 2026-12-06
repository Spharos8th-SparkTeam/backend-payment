package com.spark.backend_payment.adaptor.in.web.auth;

import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Gateway의 내부 인증 토큰을 검증하고
 * 회원 UUID 헤더와 토큰의 회원 UUID가 일치하는지 확인한다.
 */
@Component
public class LoginMember {

	public static final String MEMBER_UUID_HEADER = "X-Member-UUID";
	public static final String INTERNAL_TOKEN_HEADER = "X-Internal-Token";
	private static final String SECRET_PROPERTY = "GATEWAY_INTERNAL_TOKEN_SECRET";
	private static final int MIN_SECRET_BYTES = 32;

	private final SecretKey internalKey;

	public LoginMember(Environment environment) {
		this.internalKey = hmacKey(environment.getProperty(SECRET_PROPERTY));
	}

	public UUID requireMatching(UUID requestedMemberId) {
		if (requestedMemberId == null) {
			throw new BusinessException(ErrorCode.BUSINESS_MALFORMED_DATA);
		}
		UUID authenticatedMemberId = authenticatedMemberId();
		if (!requestedMemberId.equals(authenticatedMemberId)) {
			throw new BusinessException(ErrorCode.FORBIDDEN);
		}
		return authenticatedMemberId;
	}

	private UUID authenticatedMemberId() {
		ServletRequestAttributes attributes =
				(ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
		if (attributes == null) {
			throw new BusinessException(ErrorCode.UNAUTHORIZED);
		}
		String token = attributes.getRequest().getHeader(INTERNAL_TOKEN_HEADER);
		if (token == null || token.isBlank()) {
			throw new BusinessException(ErrorCode.UNAUTHORIZED);
		}
		try {
			Claims claims = Jwts.parser()
					.verifyWith(internalKey)
					.build()
					.parseSignedClaims(token)
					.getPayload();
			if (claims.getExpiration() == null) {
				throw new BusinessException(ErrorCode.UNAUTHORIZED);
			}
			String subject = claims.getSubject();
			if (subject == null || subject.isBlank()) {
				throw new BusinessException(ErrorCode.UNAUTHORIZED);
			}
			return UUID.fromString(subject);
		} catch (BusinessException exception) {
			throw exception;
		} catch (JwtException | IllegalArgumentException exception) {
			throw new BusinessException(ErrorCode.UNAUTHORIZED);
		}
	}

	private static SecretKey hmacKey(String secret) {
		if (secret == null || secret.isBlank()) {
			throw new IllegalStateException(SECRET_PROPERTY + " 가 없습니다.");
		}
		byte[] decoded;
		try {
			decoded = Base64.getDecoder().decode(secret.trim());
		} catch (IllegalArgumentException exception) {
			throw new IllegalStateException(SECRET_PROPERTY + " 는 Base64여야 합니다.");
		}
		if (decoded.length < MIN_SECRET_BYTES) {
			throw new IllegalStateException(SECRET_PROPERTY + " 는 HS256용으로 32바이트 이상이어야 합니다.");
		}
		return Keys.hmacShaKeyFor(decoded);
	}
}
