# 로컬 결제 상세 조회용 더미 시드 (임시 테스트 레시피)

결제 상세 API를 Gateway 경유로 확인할 때, 로컬 `payment` DB에 SUCCEEDED 결제 2건(본인·타인)을 넣는 방법이다.  
**평소에는 저장소에 테스트 클래스를 두지 않는다.** 필요할 때만 아래 파일을 잠깐 만들고, 끝나면 삭제한다. `build.gradle`에 `localMysqlTest`를 상시 두지 않는다.

Stripe 등 외부 호출은 없다. 비밀키·비밀번호·토큰은 문서·로그에 적지 않는다.

## 전제

- `.env`의 `DB_URL`이 `jdbc:mysql://localhost:3306/payment?...` 인지 확인한다. `payment_test`·Dev/Prod URL이면 시드하지 않는다.
- `DB_USERNAME` / `DB_PASSWORD`가 `.env`에 있다.
- 스키마는 `docs/database/payment-current.sql`이 적용된 상태다.
- 로그인 연동 시 회원 UUID 예시: `eab101b3-a37f-4ffe-a62c-df8b790c5a2f`  
  (로컬 user DB에 이 회원이 있어야 E2E가 편하다. 다르면 테스트 코드의 `MEMBER_UUID`만 바꾼다.)

## 1) 테스트 설정 파일 생성

경로: `src/test/resources/application-local-mysql.yml`

```yaml
# 로컬 payment DB 시드 전용. 끝나면 삭제한다.
# DB_URL은 .env에서 명시적으로 주입한다. 기본값(payment_test)을 두지 않는다.
spring:
  config:
    import:
      - optional:file:.env[.properties]
  datasource:
    url: ${DB_URL}
    username: ${DB_USERNAME}
    password: ${DB_PASSWORD}
    driver-class-name: com.mysql.cj.jdbc.Driver
  jpa:
    hibernate:
      ddl-auto: validate
    open-in-view: false
    properties:
      hibernate:
        jdbc:
          time_zone: UTC

  cloud:
    config:
      enabled: false
      import-check:
        enabled: false

eureka:
  client:
    enabled: false
```

## 2) 시드 테스트 클래스 생성

경로: `src/test/java/com/spark/backend_payment/adaptor/out/mysql/PaymentLocalMysqlSeedTest.java`

```java
package com.spark.backend_payment.adaptor.out.mysql;

import static org.assertj.core.api.Assertions.assertThat;

import com.spark.backend_payment.adaptor.out.mysql.mapper.PaymentEntityMapper;
import com.spark.backend_payment.adaptor.out.mysql.repository.PaymentStatusLogJpaRepository;
import com.spark.backend_payment.domain.model.CurrencyCode;
import com.spark.backend_payment.domain.model.Money;
import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentChangeSource;
import com.spark.backend_payment.domain.model.PaymentMethod;
import com.spark.backend_payment.domain.model.PaymentProvider;
import com.spark.backend_payment.domain.model.PaymentStatus;
import com.spark.backend_payment.domain.model.PaymentStatusChange;
import java.math.BigDecimal;
import java.sql.Connection;
import java.time.Instant;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 로컬 payment DB에 SUCCEEDED 더미 2건을 남긴다. 사용 후 이 파일과 application-local-mysql.yml,
 * build.gradle의 local-mysql 임시 설정을 삭제한다.
 *
 * <pre>
 * ./gradlew localMysqlTest --tests com.spark.backend_payment.adaptor.out.mysql.PaymentLocalMysqlSeedTest
 * </pre>
 */
@Tag("local-mysql")
@DataJpaTest
@ActiveProfiles("local-mysql")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({PaymentPersistenceAdapter.class, PaymentEntityMapper.class})
class PaymentLocalMysqlSeedTest {

	private static final UUID MEMBER_UUID = UUID.fromString("eab101b3-a37f-4ffe-a62c-df8b790c5a2f");

	@Autowired
	private PaymentPersistenceAdapter paymentPersistenceAdapter;

	@Autowired
	private PaymentStatusLogJpaRepository paymentStatusLogJpaRepository;

	@Autowired
	private DataSource dataSource;

	@Autowired
	private Environment environment;

	@Value("${DB_URL}")
	private String configuredDbUrl;

	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	@DisplayName("본인/타인 SUCCEEDED 결제를 로컬 payment DB에 시드한다")
	void seedSucceededPaymentsForLocalIntegration() throws Exception {
		assertThat(environment.getProperty("DB_URL"))
				.as(".env 또는 환경변수에서 DB_URL이 로딩되어야 한다")
				.isNotBlank()
				.isEqualTo(configuredDbUrl);
		assertThat(environment.getProperty("DB_USERNAME")).as("DB_USERNAME이 로딩되어야 한다").isNotBlank();
		assertThat(environment.getProperty("DB_PASSWORD")).as("DB_PASSWORD가 로딩되어야 한다").isNotBlank();

		assertLocalPaymentDatabase();

		UUID ownPaymentUuid = seedSucceededPayment(MEMBER_UUID, new BigDecimal("100.00"));
		UUID otherBuyerUuid = UUID.randomUUID();
		UUID otherPaymentUuid = seedSucceededPayment(otherBuyerUuid, new BigDecimal("200.00"));

		Payment own = paymentPersistenceAdapter.findByPaymentUuid(ownPaymentUuid).orElseThrow();
		Payment other = paymentPersistenceAdapter.findByPaymentUuid(otherPaymentUuid).orElseThrow();
		assertThat(own.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
		assertThat(own.getBuyerUuid()).isEqualTo(MEMBER_UUID);
		assertThat(other.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
		assertThat(other.getBuyerUuid()).isEqualTo(otherBuyerUuid);
		assertThat(other.getBuyerUuid()).isNotEqualTo(MEMBER_UUID);

		assertStatusHistory(ownPaymentUuid);
		assertStatusHistory(otherPaymentUuid);

		// Postman 환경변수용. 민감정보(비밀번호·시크릿·토큰)는 출력하지 않는다.
		System.out.println("memberUuid=" + MEMBER_UUID);
		System.out.println("paymentUuid=" + ownPaymentUuid);
		System.out.println("otherPaymentUuid=" + otherPaymentUuid);
	}

	private void assertLocalPaymentDatabase() throws Exception {
		try (Connection connection = dataSource.getConnection()) {
			String jdbcUrl = connection.getMetaData().getURL();
			String catalog = connection.getCatalog();

			assertThat(configuredDbUrl)
					.as("설정된 DB_URL은 로컬 payment DB여야 한다")
					.contains("localhost")
					.contains("/payment")
					.doesNotContain("payment_test");
			assertThat(jdbcUrl)
					.as("실제 연결 JDBC URL은 로컬 payment DB여야 한다")
					.contains("localhost")
					.contains("/payment")
					.doesNotContain("payment_test");
			assertThat(catalog).as("실제 접속 DB 이름은 payment 여야 한다").isEqualTo("payment");

			System.out.println("jdbcUrl=" + jdbcUrl);
			System.out.println("catalog=" + catalog);
		}
	}

	private UUID seedSucceededPayment(UUID buyerUuid, BigDecimal amount) {
		UUID paymentUuid = UUID.randomUUID();
		String idempotencyKey = "local-seed-" + UUID.randomUUID();
		String providerIntentId = "pi_local_" + UUID.randomUUID();
		String providerChargeId = "ch_local_" + UUID.randomUUID();
		Instant agreedAt = Instant.parse("2026-01-01T00:00:00Z");
		Instant approvedAt = Instant.parse("2026-01-01T01:00:00Z");

		Payment.Creation creation = Payment.create(
				paymentUuid,
				UUID.randomUUID(),
				buyerUuid,
				UUID.randomUUID(),
				Money.of(amount, CurrencyCode.USD),
				PaymentMethod.CARD,
				PaymentProvider.STRIPE,
				"local seed product",
				"PURCHASE_TERMS",
				"v1",
				agreedAt,
				idempotencyKey,
				PaymentChangeSource.USER);
		paymentPersistenceAdapter.insert(creation.payment(), creation.statusChange());

		Payment payment = paymentPersistenceAdapter.findByPaymentUuid(paymentUuid).orElseThrow();
		PaymentStatusChange processing = payment
				.markProcessing(providerIntentId, PaymentChangeSource.SYSTEM)
				.orElseThrow();
		paymentPersistenceAdapter.update(payment, processing);

		payment = paymentPersistenceAdapter.findByPaymentUuid(paymentUuid).orElseThrow();
		PaymentStatusChange succeeded = payment
				.succeed(
						providerChargeId,
						payment.getAmount().getAmount(),
						"USD",
						PaymentChangeSource.WEBHOOK,
						approvedAt)
				.orElseThrow();
		paymentPersistenceAdapter.update(payment, succeeded);

		return paymentUuid;
	}

	private void assertStatusHistory(UUID paymentUuid) {
		assertThat(paymentStatusLogJpaRepository.findByPaymentUuidOrderByCreatedAtAsc(
						paymentUuid.toString()))
				.extracting(log -> log.getCurrentStatus())
				.containsExactly(
						PaymentStatus.READY, PaymentStatus.PROCESSING, PaymentStatus.SUCCEEDED);
	}
}
```

## 3) `build.gradle`에 임시로만 넣을 조각

`tasks.named('test')` 블록을 아래로 바꾸고, 그 아래에 `localMysqlTest`를 추가한다. **시드 후 반드시 원래대로 되돌린다.**

```gradle
tasks.named('test') {
	useJUnitPlatform {
		excludeTags 'local-mysql'
	}
	// file:.env 는 작업 디렉터리 기준이므로 모듈 루트에서 테스트를 실행한다.
	workingDir = rootProject.projectDir
}

tasks.register('localMysqlTest', Test) {
	group = 'verification'
	description = 'Seed SUCCEEDED payments into local payment DB for detail API integration'
	testClassesDirs = sourceSets.test.output.classesDirs
	classpath = sourceSets.test.runtimeClasspath
	workingDir = rootProject.projectDir
	useJUnitPlatform {
		includeTags 'local-mysql'
	}
	testLogging {
		showStandardStreams = true
	}
	shouldRunAfter(tasks.named('test'))
}
```

원래 형태:

```gradle
tasks.named('test') {
	useJUnitPlatform()
	// file:.env 는 작업 디렉터리 기준이므로 모듈 루트에서 테스트를 실행한다.
	workingDir = rootProject.projectDir
}
```

## 4) 실행

```bash
cd backend-payment
./gradlew localMysqlTest --tests com.spark.backend_payment.adaptor.out.mysql.PaymentLocalMysqlSeedTest
```

터미널에 출력되는 값을 Postman에 넣는다.

- `memberUuid`
- `paymentUuid` (본인, 100.00 USD)
- `otherPaymentUuid` (타인, 200.00 USD)

재실행 시 UUID·멱등키는 새로 발급되므로 UNIQUE 충돌은 없고, Postman 변수는 다시 맞춘다. 행은 롤백되지 않는다.

## 5) 정리

1. `PaymentLocalMysqlSeedTest.java` 삭제  
2. `application-local-mysql.yml` 삭제  
3. `build.gradle`의 `excludeTags` / `localMysqlTest` 제거 (JJWT 등 기존 변경은 유지)

## 도메인 요약

각 결제: `Payment.create` → `insert` → `markProcessing` → `update` → `succeed` → `update`  
상태 이력: READY → PROCESSING → SUCCEEDED
