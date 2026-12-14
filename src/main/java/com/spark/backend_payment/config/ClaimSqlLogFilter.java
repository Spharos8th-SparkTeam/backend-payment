package com.spark.backend_payment.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;
import java.util.Locale;
import org.slf4j.Marker;

/**
 * Outbox 선점 조회의 반복 DEBUG SQL만 제외한다. WARN, ERROR와 다른 SQL은 그대로 둔다.
 */
public class ClaimSqlLogFilter extends TurboFilter {

	private static final String HIBERNATE_SQL_LOGGER = "org.hibernate.SQL";

	@Override
	public FilterReply decide(
			Marker marker,
			Logger logger,
			Level level,
			String format,
			Object[] params,
			Throwable throwable) {
		if (level != Level.DEBUG || logger == null || !isHibernateSqlLogger(logger.getName())) {
			return FilterReply.NEUTRAL;
		}
		if (isClaimSql(messageOf(format, params))) {
			return FilterReply.DENY;
		}
		return FilterReply.NEUTRAL;
	}

	static boolean isClaimSql(String message) {
		if (message == null || message.isBlank()) {
			return false;
		}
		String normalized = message.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
		// Hibernate format_sql은 FOR 다음 줄의 UPDATE와 SKIP 사이 공백을 지워 UPDATESKIP으로 붙인다.
		String compact = normalized.replace(" ", "");
		return normalized.contains("select")
				&& normalized.contains("from outbox_event")
				&& compact.contains("forupdateskiplocked");
	}

	private static boolean isHibernateSqlLogger(String loggerName) {
		return HIBERNATE_SQL_LOGGER.equals(loggerName)
				|| (loggerName != null && loggerName.startsWith(HIBERNATE_SQL_LOGGER + "."));
	}

	private static String messageOf(String format, Object[] params) {
		StringBuilder message = new StringBuilder();
		if (format != null) {
			message.append(format);
		}
		if (params != null) {
			for (Object param : params) {
				if (param != null) {
					message.append(' ').append(param);
				}
			}
		}
		return message.toString();
	}
}
