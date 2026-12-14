package com.spark.backend_payment.config;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.hibernate.engine.jdbc.internal.BasicFormatterImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class ClaimSqlLogFilterTest {

	private static final String FORMATTED_CLAIM_SQL =
			"""
			select
			    e.id
			from
			    outbox_event e
			where
			    (
			        e.status='PENDING'
			    )
			order by
			    e.id limit 1 for
			update
			    skip locked
			""";

	private ClaimSqlLogFilter filter;
	private Logger hibernateSqlLogger;
	private Logger applicationLogger;

	@BeforeEach
	void setUp() {
		filter = new ClaimSqlLogFilter();
		hibernateSqlLogger = (Logger) LoggerFactory.getLogger("org.hibernate.SQL");
		applicationLogger = (Logger) LoggerFactory.getLogger("com.spark.backend_payment.application");
	}

	@Test
	@DisplayName("포맷과 줄바꿈이 있는 CLAIM_SQL DEBUG는 제외한다")
	void deniesFormattedClaimSql() {
		assertThat(decide(hibernateSqlLogger, Level.DEBUG, FORMATTED_CLAIM_SQL))
				.isEqualTo(FilterReply.DENY);
	}

	@Test
	@DisplayName("Hibernate가 붙인 FOR UPDATESKIP LOCKED 로그도 제외한다")
	void deniesHibernateFormattedClaimSql() {
		String formatted = new BasicFormatterImpl().format(
				"""
				SELECT e.id
				FROM outbox_event e
				WHERE e.status = 'PENDING'
				ORDER BY e.id
				LIMIT 1
				FOR UPDATE SKIP LOCKED
				""");

		assertThat(formatted).contains("UPDATESKIP LOCKED");
		assertThat(decide(hibernateSqlLogger, Level.DEBUG, formatted)).isEqualTo(FilterReply.DENY);
		assertThat(decide(
						hibernateSqlLogger,
						Level.DEBUG,
						"""
						    FOR
						        UPDATESKIP LOCKED
						    select e.id from outbox_event e
						"""))
				.isEqualTo(FilterReply.DENY);
	}

	@Test
	@DisplayName("대소문자와 공백이 달라도 CLAIM_SQL DEBUG는 제외한다")
	void deniesClaimSqlRegardlessOfCaseAndSpacing() {
		String sql = "SELECT e.id FROM outbox_event e WHERE e.status = 'PENDING' FOR UPDATE SKIP LOCKED";

		assertThat(decide(hibernateSqlLogger, Level.DEBUG, sql)).isEqualTo(FilterReply.DENY);
		assertThat(decide(hibernateSqlLogger, Level.DEBUG, sql.toLowerCase())).isEqualTo(FilterReply.DENY);
		assertThat(filter.decide(
						null,
						hibernateSqlLogger,
						Level.DEBUG,
						"{}",
						new Object[] {sql},
						null))
				.isEqualTo(FilterReply.DENY);
	}

	@Test
	@DisplayName("Outbox INSERT, UPDATE와 다른 SQL DEBUG는 유지한다")
	void keepsInsertUpdateAndOtherSql() {
		assertThat(decide(
						hibernateSqlLogger,
						Level.DEBUG,
						"insert into outbox_event (event_id, status) values (?, ?)"))
				.isEqualTo(FilterReply.NEUTRAL);
		assertThat(decide(
						hibernateSqlLogger,
						Level.DEBUG,
						"update outbox_event set status=?, claim_token=? where id=?"))
				.isEqualTo(FilterReply.NEUTRAL);
		assertThat(decide(
						hibernateSqlLogger,
						Level.DEBUG,
						"select oe1_0.id from outbox_event oe1_0 where oe1_0.id=? for update"))
				.isEqualTo(FilterReply.NEUTRAL);
		assertThat(decide(hibernateSqlLogger, Level.DEBUG, "select p1_0.id from payment p1_0"))
				.isEqualTo(FilterReply.NEUTRAL);
		assertThat(decide(
						hibernateSqlLogger,
						Level.DEBUG,
						"""
						select
						    p1_0.payment_uuid
						from
						    payment p1_0
						where
						    p1_0.trade_uuid=?
						"""))
				.isEqualTo(FilterReply.NEUTRAL);
		assertThat(decide(
						hibernateSqlLogger,
						Level.DEBUG,
						"""
						update
						    payment
						set
						    status=?,
						    refund_uuid=?
						where
						    payment_uuid=?
						"""))
				.isEqualTo(FilterReply.NEUTRAL);
		assertThat(decide(
						hibernateSqlLogger,
						Level.DEBUG,
						"""
						select
						    oe1_0.id
						from
						    outbox_event oe1_0
						where
						    oe1_0.id=?
						for
						    update
						"""))
				.isEqualTo(FilterReply.NEUTRAL);
	}

	@Test
	@DisplayName("CLAIM_SQL이라도 WARN, ERROR와 애플리케이션 DEBUG는 유지한다")
	void keepsWarnErrorAndApplicationDebug() {
		assertThat(decide(hibernateSqlLogger, Level.WARN, FORMATTED_CLAIM_SQL))
				.isEqualTo(FilterReply.NEUTRAL);
		assertThat(decide(hibernateSqlLogger, Level.ERROR, FORMATTED_CLAIM_SQL))
				.isEqualTo(FilterReply.NEUTRAL);
		assertThat(decide(applicationLogger, Level.DEBUG, FORMATTED_CLAIM_SQL))
				.isEqualTo(FilterReply.NEUTRAL);
		assertThat(decide(applicationLogger, Level.DEBUG, "outbox publish retry"))
				.isEqualTo(FilterReply.NEUTRAL);
	}

	@Test
	@DisplayName("logback-spring.xml에 ClaimSqlLogFilter가 등록된다")
	void registersFilterInLogbackConfiguration() throws Exception {
		try (InputStream input = getClass().getClassLoader().getResourceAsStream("logback-spring.xml")) {
			assertThat(input).isNotNull();
			String xml = new String(input.readAllBytes(), StandardCharsets.UTF_8);
			assertThat(xml).contains("com.spark.backend_payment.config.ClaimSqlLogFilter");
			assertThat(xml).contains("org/springframework/boot/logging/logback/base.xml");
		}

		LoggerContext context = new LoggerContext();
		JoranConfigurator configurator = new JoranConfigurator();
		configurator.setContext(context);
		try (InputStream input = getClass().getClassLoader().getResourceAsStream("logback-spring.xml")) {
			configurator.doConfigure(input);
		}
		assertThat(context.getTurboFilterList())
				.extracting(TurboFilter::getClass)
				.contains(ClaimSqlLogFilter.class);
		context.stop();
	}

	private FilterReply decide(Logger logger, Level level, String message) {
		return filter.decide(null, logger, level, message, null, null);
	}
}
