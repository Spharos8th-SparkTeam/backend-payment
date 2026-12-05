package com.spark.backend_payment.adaptor.out.mysql;

import java.sql.SQLException;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;

/**
 * MySQL 중복 키 위반에서 실제 인덱스/제약 이름만 추출한다. 메시지 전체 contains 판별을 쓰지 않는다.
 */
final class MysqlDuplicateKeySupport {

	private static final int MYSQL_DUPLICATE_ENTRY = 1062;
	private static final Pattern MYSQL_DUPLICATE_KEY_NAME =
			Pattern.compile("for key '(?:[^.]+\\.)?([^']+)'", Pattern.CASE_INSENSITIVE);

	private MysqlDuplicateKeySupport() {}

	static boolean isViolationOf(DataIntegrityViolationException exception, String indexName) {
		return extractViolatedIndexName(exception)
				.map(name -> name.equals(indexName))
				.orElse(false);
	}

	static Optional<String> extractViolatedIndexName(DataIntegrityViolationException exception) {
		if (!isMysqlDuplicateKey(exception)) {
			return Optional.empty();
		}

		ConstraintViolationException hibernateViolation = findHibernateConstraintViolation(exception);
		if (hibernateViolation != null) {
			String constraintName = hibernateViolation.getConstraintName();
			if (constraintName != null && !constraintName.isBlank()) {
				return Optional.of(normalizeIndexName(constraintName));
			}
		}

		Throwable cause = exception.getMostSpecificCause();
		String message = cause.getMessage();
		if (message == null) {
			return Optional.empty();
		}
		Matcher matcher = MYSQL_DUPLICATE_KEY_NAME.matcher(message);
		if (!matcher.find()) {
			return Optional.empty();
		}
		return Optional.of(normalizeIndexName(matcher.group(1)));
	}

	private static boolean isMysqlDuplicateKey(DataIntegrityViolationException exception) {
		Throwable current = exception;
		while (current != null) {
			if (current instanceof SQLException sqlException
					&& sqlException.getErrorCode() == MYSQL_DUPLICATE_ENTRY) {
				return true;
			}
			if (current instanceof ConstraintViolationException) {
				return true;
			}
			current = current.getCause();
		}
		return false;
	}

	private static ConstraintViolationException findHibernateConstraintViolation(
			DataIntegrityViolationException exception) {
		Throwable current = exception;
		while (current != null) {
			if (current instanceof ConstraintViolationException hibernateViolation) {
				return hibernateViolation;
			}
			current = current.getCause();
		}
		return null;
	}

	private static String normalizeIndexName(String rawName) {
		int separator = rawName.lastIndexOf('.');
		if (separator >= 0 && separator < rawName.length() - 1) {
			return rawName.substring(separator + 1);
		}
		return rawName;
	}
}
