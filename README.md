# backend-payment

ReSpark 중고거래 플랫폼의 MSA 결제 서비스다.

현재는 도메인·영속성·결제 상세 조회·Stripe Checkout Sessions 결제 요청까지 구현된 상태다. 웹훅 승인/실패, 취소/환불, Outbox 이벤트 전달은 후속이다.

## 주요 기능

- Spring Cloud Config Client 연동
- Eureka 서비스 등록
- MySQL(JPA) 영속성 (`ddl-auto: validate`)
- 결제·환불 도메인 및 상태 전이
- 결제·환불 Outbound Port / MySQL Adapter (상태 CAS, 멱등 키 충돌 변환)
- 결제 요청 API (`POST /api/v1/payments`, Checkout Session → `checkoutUrl`)
- 결제 상세 조회 API (`GET /api/v1/payments/{paymentUuid}`)
- 구매 서비스 거래 조회 (OpenFeign)
- 도메인 예외 → HTTP 응답 매핑
- SpringDoc OpenAPI (JWT Bearer)
- Actuator / Prometheus 메트릭 노출 준비

## 기술 스택

- Java 17
- Spring Boot 4.0.10
- Spring Cloud 2025.1.5
- Gradle 9.9.2
- MySQL
- SpringDoc OpenAPI 3.0.3

## MSA 역할

- Config Server에서 `backend-payment` / `backend-payment-{profile}` 설정을 조회한다.
- Eureka에 `backend-payment` 이름으로 등록한다.
- Gateway 명시 라우트는 별도 작업이다. Discovery Locator로 `/backend-payment/**` 접근을 확인할 수 있다.

## 디렉터리 구조

```
backend-payment/
├── docs/database/
│   └── payment-current.sql          # 공식 스키마 (payment / payment_test 공통)
├── src/main/java/com/spark/backend_payment/
│   ├── BackendPaymentApplication.java
│   ├── adaptor/                     # in(web auth/controller/response), out(mysql)
│   ├── application/                 # port.in · port.out · service
│   ├── common/                      # error, response
│   ├── config/OpenApiConfig.java
│   └── domain/                      # model, exception
├── src/main/resources/application.yml
├── src/test/resources/application-test.yml
├── .env.example
├── payment-home.local.yml.example
└── build.gradle
```

## 환경변수

실제 값은 `.env`에 두고 Git에 올리지 않는다. 예시는 `.env.example`을 참고한다.

| 이름 | 용도 |
|---|---|
| `SPRING_PROFILES_ACTIVE` | `local` / `dev` / `prod` |
| `CONFIG_SERVER_URL` | Config Server 주소. 기본 `http://localhost:8888` |
| `EUREKA_URL` | Eureka `defaultZone` (Config의 공통 프로파일에서 참조) |
| `DB_URL` | 로컬 실행용 MySQL JDBC URL (`payment` 스키마) |
| `DB_USERNAME` | DB 사용자 (예: `payment_user`) |
| `DB_PASSWORD` | DB 비밀번호 |
| `GATEWAY_INTERNAL_TOKEN_SECRET` | Gateway 내부 토큰 검증용 Base64 비밀(32바이트 이상). Gateway와 동일 값. 값은 팀 내부 공유 |
| `STRIPE_SECRET_KEY` | Stripe Secret Key (Sandbox) |
| `STRIPE_CHECKOUT_SUCCESS_URL` | Checkout 성공 리다이렉트 (예: `http://localhost:3000/payments/success`) |
| `STRIPE_CHECKOUT_CANCEL_URL` | Checkout 취소 리다이렉트 (예: `http://localhost:3000/payments/cancel`) |
| `STRIPE_WEBHOOK_SECRET` | 웹훅 서명 검증(후속). 미설정이어도 결제 요청 기동 가능 |
| `PAYMENT_TEST_DB_URL` | 영속성 테스트용 JDBC URL. 미설정 시 `jdbc:mysql://localhost:3306/payment_test?...` |

`GATEWAY_INTERNAL_TOKEN_SECRET`이 없거나 Base64가 아니거나 32바이트 미만이면 애플리케이션이 기동되지 않는다.
`STRIPE_SECRET_KEY` 및 Checkout URL이 없으면 Stripe Adapter 기동에 실패한다.

Checkout Sessions 상세는 `docs/stripe-checkout-sessions.md`를 참고한다.

### 집(홈) 로컬 오버라이드

주말 집 PC처럼 Docker 없이 `localhost`로 붙는 환경은 `payment-home.local.yml.example`을 `payment-home.local.yml`로 복사해 사용한다. 이 파일은 `.gitignore`에 포함된다.

## 실행 방법

1. Config Server, Eureka, MySQL을 준비한다.
2. `.env.example`을 `.env`로 복사하고 값을 채운다.
3. 집 환경이면 `payment-home.local.yml`을 준비한다.
4. MySQL에 `payment` 스키마·계정·공식 SQL을 적용한다 (아래 절).
5. 실행:

```
./gradlew bootRun
```

Windows:

```
gradlew.bat bootRun
```

포트는 Config의 `server.port: 0`으로 동적 할당된다. 실제 포트는 기동 로그 또는 Eureka 콘솔에서 확인한다.

## MySQL 준비

사용자가 직접 실행한다. 공식 스키마는 `docs/database/payment-current.sql`이다. 파일에 `CREATE DATABASE` / `USE`가 없으므로, 접속한 DB(`payment` 또는 `payment_test`)에 테이블이 생성된다.

### 1. 데이터베이스·계정

```sql
CREATE DATABASE IF NOT EXISTS payment
  DEFAULT CHARACTER SET utf8mb4
  DEFAULT COLLATE utf8mb4_unicode_ci;

CREATE DATABASE IF NOT EXISTS payment_test
  DEFAULT CHARACTER SET utf8mb4
  DEFAULT COLLATE utf8mb4_unicode_ci;

CREATE USER IF NOT EXISTS 'payment_user'@'localhost' IDENTIFIED BY 'your_password';
GRANT ALL PRIVILEGES ON payment.* TO 'payment_user'@'localhost';
GRANT ALL PRIVILEGES ON payment_test.* TO 'payment_user'@'localhost';
FLUSH PRIVILEGES;
```

### 2. 스키마 SQL 적용

```bash
mysql -u payment_user -p payment < docs/database/payment-current.sql
mysql -u payment_user -p payment_test < docs/database/payment-current.sql
```

JPA는 `ddl-auto: validate`만 사용한다. 스키마는 위 SQL로 수동 적용한다.

## 결제 상세 조회

- Method / Path: `GET /api/v1/payments/{paymentUuid}`
- Header: `X-Member-UUID`, `X-Internal-Token` (Gateway가 액세스 토큰 검증 후 설정)
- 내부 인증: `X-Internal-Token` 서명·만료·`sub` 검증 후, 헤더 UUID와 `sub`가 일치할 때만 UseCase 호출
- 응답: `ApiResponse`로 감싼 결제 상세 (`providerIntentId`, `clientSecret` 등 PG 민감정보 미포함)
- 권한: 결제 `buyerUuid`와 인증된 회원 UUID가 일치해야 한다. 불일치 시 HTTP 403 (`PAYMENT_ACCESS_DENIED`)
- 보존 조회: `createdAt` 기준 5년 초과 시 HTTP 404. 삭제·파기 정책은 미구현
- `refundedAt`: 성공 환불(`payment_refund.status=SUCCEEDED`)의 `completedAt`
- Gateway 경유 호출을 권장한다. 서비스 직접 호출 시에는 유효한 내부 토큰이 필요하다.

## 영속성 테스트

1. `payment_test`에 공식 SQL을 적용한다.
2. `.env`에 `DB_USERNAME` / `DB_PASSWORD`를 설정한다. 필요 시 `PAYMENT_TEST_DB_URL`을 지정한다.
3. 테스트 실행:

```bash
./gradlew test --tests com.spark.backend_payment.adaptor.out.mysql.PaymentPersistenceAdapterTest
./gradlew test --tests com.spark.backend_payment.adaptor.out.mysql.mapper
```

## 결제 상세 조회 테스트

```bash
./gradlew test --tests com.spark.backend_payment.application.service.GetPaymentDetailServiceTest
./gradlew test --tests com.spark.backend_payment.adaptor.in.web.auth.LoginMemberTest
./gradlew test --tests com.spark.backend_payment.adaptor.in.web.controller.PaymentControllerTest
./gradlew test --tests com.spark.backend_payment.adaptor.in.web.exception.PaymentDomainExceptionHandlerTest
./gradlew test --tests com.spark.backend_payment.architecture.HexagonalArchitectureTest
./gradlew test --tests com.spark.backend_payment.common.error.ErrorCodeTest
```

## 검증

- Config: `curl http://localhost:8888/backend-payment/local`
- Eureka: `http://localhost:8761`
- Health: `http://localhost:{port}/actuator/health`
- Prometheus: `http://localhost:{port}/actuator/prometheus`
- Swagger UI: `http://localhost:{port}/swagger-ui.html` (Authorize에 accessToken만 입력)
- API Docs: `http://localhost:{port}/v3/api-docs`
- Gateway Swagger: `http://localhost:8000/index.html` (서비스 등록 후)

## Spotless

```
./gradlew spotlessApply
./gradlew spotlessCheck
```

## 협업

브랜치는 `main`, `develop`, `feature/{이슈번호}-작업내용`을 사용한다.
