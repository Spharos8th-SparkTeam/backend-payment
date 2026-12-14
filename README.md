# backend-payment

ReSpark 중고거래 플랫폼의 MSA 결제 서비스다.

현재는 도메인·영속성·결제 상세 조회·Checkout Sessions 결제 요청·Stripe 웹훅 승인/만료·승인 전 결제 취소·전액 환불·환불 상세 조회·결제 이벤트 Transactional Outbox까지 구현된 상태다. 구매 서비스 거래 상태·환불 가능 여부 검증 및 구매 Consumer 연동은 후속이다. 해당 연동이 완료되기 전까지 운영 배포 및 실제 사용자 대상 환불 기능 제공은 보류한다.

## 주요 기능

- Spring Cloud Config Client 연동
- Eureka 서비스 등록
- MySQL(JPA) 영속성 (Local/Test `ddl-auto: update`, Dev/Prod `ddl-auto: validate`)
- 결제·환불 도메인 및 상태 전이
- 결제·환불 Outbound Port / MySQL Adapter (상태 CAS, 멱등 키 충돌 변환)
- 결제 요청 API (`POST /api/v1/payments`, Checkout Session → `checkoutUrl`)
- 결제 상세 조회 API (`GET /api/v1/payments/{paymentUuid}`)
- 결제 취소 API (`POST /api/v1/payments/{paymentUuid}/cancel`)
- 결제 환불 API (`POST /api/v1/payments/{paymentUuid}/refund`, 전액 환불)
- 결제 환불 상세 조회 API (`GET /api/v1/payments/{paymentUuid}/refund`)
- Stripe 웹훅 API (`POST /api/v1/payments/webhooks/stripe`, Gateway 사용자 인증 예외 경로)
- 구매 서비스 거래 조회 (OpenFeign)
- 결제 성공·환불 완료 이벤트 발행 (Transactional Outbox, Kafka `payment.events`)
- 도메인 예외 → HTTP 응답 매핑
- SpringDoc OpenAPI (JWT Bearer)
- Actuator / Prometheus 메트릭 노출 준비

## 기술 스택

- Java 17
- Spring Boot 4.0.10
- Spring Cloud 2025.1.5
- Gradle 9.9.2
- MySQL
- Apache Kafka Producer
- SpringDoc OpenAPI 3.0.3

## MSA 역할

- Config Server에서 `backend-payment` / `backend-payment-{profile}` 설정을 조회한다.
- Eureka에 `backend-payment` 이름으로 등록한다.
- Gateway 라우트 `Path=/api/v1/payments/**`로 결제 API를 전달한다.
- Stripe 웹훅은 Gateway에서 `POST /api/v1/payments/webhooks/stripe`만 인증 예외로 둔다. **Gateway 예외 설정 배포는 Webhook 수신의 필수 선행 조건**이며, 로컬 코드 반영·원격 머지·환경 배포를 구분해서 확인한다. 상세는 `docs/stripe-webhook.md`.

## 디렉터리 구조

```
backend-payment/
├── docs/database/
│   ├── payment-current.sql                 # 최신 전체 스키마 (신규 DB)
│   ├── payment-alter-checkout-session.sql  # 기존 DB Checkout Session 마이그레이션
│   └── payment-server-bootstrap.sql        # DB·계정 부트스트랩(선택)
├── src/main/java/com/spark/backend_payment/
│   ├── BackendPaymentApplication.java
│   ├── adaptor/                     # in(web, scheduler), out(mysql, kafka, pg, feign)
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
| `STRIPE_SECRET_KEY` | Stripe Secret Key (Sandbox/Live) |
| `STRIPE_WEBHOOK_SECRET` | Webhook Signing Secret (`whsec_…`). **필수** |
| `STRIPE_ENVIRONMENT` | 환경 식별자 (`local` / `dev` / `prod`). Checkout metadata에 포함 |
| `STRIPE_CHECKOUT_SUCCESS_URL` | Checkout 성공 리다이렉트 (예: `http://localhost:3000/payments/success`) |
| `STRIPE_CHECKOUT_CANCEL_URL` | Checkout 취소 리다이렉트 (예: `http://localhost:3000/payments/cancel`) |
| `PAYMENT_TEST_DB_URL` | 영속성 테스트용 JDBC URL. 미설정 시 `jdbc:mysql://localhost:3306/payment_test?...` |
| `KAFKA_BOOTSTRAP_SERVERS` | Kafka Broker 주소. Local은 `.env`에 확인된 주소를 넣는다. 없으면 기동에 실패한다 |

`GATEWAY_INTERNAL_TOKEN_SECRET`이 없거나 Base64가 아니거나 32바이트 미만이면 애플리케이션이 기동되지 않는다.
`STRIPE_SECRET_KEY`, `STRIPE_WEBHOOK_SECRET`, `STRIPE_ENVIRONMENT`, Checkout URL, `KAFKA_BOOTSTRAP_SERVERS`가 없으면 기동에 실패한다.

Prod 배포는 GitHub Secret `PROD_KAFKA_BOOTSTRAP_SERVERS`를 컨테이너의 `KAFKA_BOOTSTRAP_SERVERS`로 전달한다. Dev Kafka 주소와 Secret은 아직 준비되지 않았으므로, Dev 설정이 끝나기 전에는 이 버전을 Dev에 배포하지 않는다.

결제 이벤트 명세, Outbox 재시도, 장애 대응, 운영 재처리: `docs/payment-events.md`

Checkout Sessions: `docs/stripe-checkout-sessions.md`  
Webhook: `docs/stripe-webhook.md`

### 집(홈) 로컬 오버라이드

주말 집 PC처럼 Docker 없이 `localhost`로 붙는 환경은 `payment-home.local.yml.example`을 `payment-home.local.yml`로 복사해 사용한다. 이 파일은 `.gitignore`에 포함된다.

## 실행 방법

1. Config Server, Eureka, MySQL을 준비한다.
2. `.env.example`을 `.env`로 복사하고 값을 채운다.
3. 집 환경이면 `payment-home.local.yml`을 준비한다.
4. MySQL에 `payment` 스키마·계정을 준비하고, 신규면 `payment-current.sql` / 기존이면 `payment-alter-checkout-session.sql`을 적용한다 (아래 절).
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

사용자가 직접 실행한다. AI·배포 스크립트가 SQL을 자동 실행하지 않는다.

| 파일 | 용도 |
|---|---|
| `docs/database/payment-current.sql` | 최신 전체 스키마. 신규 DB에 사용 |
| `docs/database/payment-alter-checkout-session.sql` | 기존 DB에 Stripe Checkout Session 컬럼·제약을 추가 |
| `docs/database/payment-server-bootstrap.sql` | DB·계정 생성 보조(선택) |

SQL 파일에 `CREATE DATABASE` / `USE`가 없으므로, 접속한 DB(`payment` 또는 `payment_test`)에 객체가 생성·변경된다.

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

### 2. 신규 DB — 전체 스키마

테이블이 없는 신규 DB에는 `payment-current.sql`만 적용한다. 이 파일에 Checkout Session 관련 정의와 `outbox_event`, `processed_event` 정의가 이미 포함되어 있다.

이미 결제 테이블이 있는 DB에는 전체 스크립트를 다시 실행하지 않는다. `outbox_event`와 `processed_event`가 없으면 `docs/payment-events.md`의 CREATE TABLE을 해당 DB에 적용한다. `payment_test`의 기존 `outbox_event` 정렬 방법도 같은 문서에 있다.

```bash
# backend-payment 모듈 루트에서 실행
mysql -u payment_user -p payment < docs/database/payment-current.sql
mysql -u payment_user -p payment_test < docs/database/payment-current.sql
```

신규 DB에 `payment-alter-checkout-session.sql`을 추가로 실행할 필요는 없다.

### 3. 기존 DB — Checkout Session 마이그레이션

이미 `payment` 테이블이 있는 Local / Dev / Prod DB에는 alter 스크립트를 적용한다.

경로: `docs/database/payment-alter-checkout-session.sql`

목적: Stripe Hosted Checkout Sessions 도입에 맞춰

- Checkout Session 식별자 저장
- 거래당 활성 결제 1건을 UNIQUE로 강제

주요 변경:

| 항목 | 내용 |
|---|---|
| 컬럼 `provider_session_id` | `VARCHAR(255) NULL`, `provider_name` 뒤 |
| UNIQUE `uk_payment_provider_session` | `(provider_name, provider_session_id)` |
| 컬럼 `active_trade_uuid` | `CHAR(36)` GENERATED STORED. `READY` / `PROCESSING` / `SUCCEEDED` / `REFUNDED`일 때만 `trade_uuid`, 그 외 `NULL` |
| UNIQUE `uk_payment_active_trade` | `(active_trade_uuid)` — 동일 거래의 활성 결제 중복 방지 |

실행 예시:

```bash
# backend-payment 모듈 루트에서 실행
mysql -u payment_user -p payment < docs/database/payment-alter-checkout-session.sql
```

Dev / Prod도 동일 파일을 해당 환경 DB에 적용한다. 계정·호스트·스키마명만 환경에 맞게 바꾼다.

```bash
# 예: 원격 Dev (호스트·계정은 환경에 맞게 변경)
mysql -h <dev-host> -u <user> -p payment < docs/database/payment-alter-checkout-session.sql
```

중복 실행: **안전하지 않다.** `ADD COLUMN` / `ADD CONSTRAINT`라 이미 적용된 DB에서 다시 실행하면 오류가 난다. 적용 전에 컬럼·제약 존재 여부를 확인하고, `active_trade_uuid`가 이미 있으면 해당 구간은 건너뛴다(스크립트 주석과 동일).

### 4. JPA ddl-auto와 배포 순서

| 환경 | Config | 스키마 적용 |
|---|---|---|
| Local | `ddl-auto: update` | 그래도 공식 SQL 또는 alter를 수동 적용하는 것을 권장 |
| Test | `ddl-auto: update` | `payment_test` 사용. generated column, CHECK, Hibernate가 만들지 않는 UNIQUE/인덱스는 공식 SQL로 유지 |
| Dev / Prod | `ddl-auto: validate` | **애플리케이션 배포 전에** 스키마를 맞춰야 한다 |

Dev / Prod는 스키마가 코드와 다르면 기동이 실패한다. Checkout Session 관련 코드가 포함된 빌드를 배포하기 **전에** 기존 DB에 `payment-alter-checkout-session.sql`을 적용한다. 신규 DB는 배포 전에 `payment-current.sql`을 적용한다.

## 결제 요청 및 재시도

- Method / Path: `POST /api/v1/payments`
- Header: `X-Member-UUID`, `X-Internal-Token`, `Idempotency-Key`
- 동일 멱등 키에 연결된 결제가 `FAILED` 또는 `CANCELED`이면 HTTP 409 (`PAYMENT_RETRY_WITH_NEW_KEY`, `4905`)를 반환한다. 메시지는 `종료된 결제입니다. 새로운 멱등 키로 다시 시도해 주세요.` 이다.
- `4905`는 기존 멱등 키의 결제가 종료되어 **새 멱등 키를 사용할 수 있다**는 의미이며, 신규 결제 성공을 보장하지 않는다.
- 신규 키 요청에도 기존 거래 상태 검증, 구매자 검증, 활성 결제 중복 방지가 그대로 적용된다.
- 동일 키 + `FAILED`/`CANCELED`: 409 / 4905
- 동일 키 + `SUCCEEDED`/`REFUNDED`: 409 / 4902 (`ACTIVE_PAYMENT_EXISTS`)
- 신규 키 + 거래 상태 검증 실패: 409 / 4903 (`TRADE_NOT_PAYABLE`). 신규 키 요청은 거래 상태 검증을 기존 활성 결제 조회보다 먼저 수행하므로, 이미 결제가 완료되어 `paidAt`이 설정된 거래 등에서는 4903이 먼저 반환될 수 있다.
- 신규 키 + 거래 상태 검증 통과 후 활성 결제 존재: 409 / 4902 (`ACTIVE_PAYMENT_EXISTS`)
- Stripe Session 생성 확정 실패의 최초 응답은 HTTP 502 (`BAD_GATEWAY`, `5200`)이다. 이때 결제는 `FAILED`로 전이되고 활성 슬롯이 해제된다.
- 502를 받은 클라이언트는 기존 멱등 키를 유지한 채 같은 키로 재요청한다. 종료 상태가 확인되면 `4905`를 통해 신규 키 사용 가능 여부를 판단한다.
- 최초 502 응답에서는 `paymentUuid`를 받지 못할 수 있다. 이 경우에도 동일 키 재요청의 `4905`로 신규 키 사용 가능 여부를 판단할 수 있다.
- Session 생성 여부가 불확실하면 결제는 `READY`와 기존 멱등 키를 유지한다. 이 상태의 동일 키 재요청은 기존 Session 복구 정책을 따르며 `4905`를 반환하지 않는다.
- 다른 사유의 상태 오류는 기존 HTTP 409 (`INVALID_PAYMENT_STATE`, `4900`)를 유지한다.
- 동일 키 요청 데이터 불일치는 HTTP 409 (`IDEMPOTENCY_KEY_CONFLICT`, `4901`)이다. 종료 상태여도 요청 데이터가 다르면 `4901`을 반환한다.
- 다른 구매자의 동일 키 요청은 기존 HTTP 403을 유지한다.
- `CHECKOUT_SESSION_UNAVAILABLE`(`4904`)의 의미는 변경하지 않는다. 만료 Session을 확인한 현재 요청은 `4904`를 반환하고, 이후 동일 키 재요청에서 종료 상태가 확인되면 `4905`를 반환한다.
- `SUCCEEDED` / `REFUNDED` 상태의 동일 키 재요청은 기존 `ACTIVE_PAYMENT_EXISTS`(`4902`)를 유지한다. 신규 키 요청의 `SUCCEEDED`/`REFUNDED` 제한은 거래 상태 검증을 통과한 뒤에만 4902로 반환된다.
- 종료된 결제의 원장과 상태 변경 이력은 `4905` 응답 시에도 변경하지 않는다.

### 프론트 연동 정책

| 응답 | 처리 정책 |
|---|---|
| 502 / 5200 | 기존 멱등 키 유지 |
| 409 / 4900 | 기존 상태 오류 처리 |
| 409 / 4901 | 동일 키 요청 데이터 충돌 처리 |
| 409 / 4902 | 활성 결제 존재 처리 |
| 409 / 4904 | 기존 Session 사용 불가 정책 유지 |
| 409 / 4905 | 신규 멱등 키 발급 가능 |

502, 4900, 4902, 4904 응답 자체를 신규 멱등 키 교체 신호로 사용하지 않는다.

### 결제 재시도 예시

1. 최초 결제 요청: Idempotency-Key A
2. Stripe Session 생성 확정 실패
3. 결제 원장 FAILED 전이 및 502 / 5200 반환
4. 동일 Idempotency-Key A로 재요청
5. 409 / 4905 반환
6. 신규 Idempotency-Key B 발급
7. 신규 결제 요청
8. 기존 거래 상태 및 중복 결제 검증 통과 시 신규 결제 생성

상세 정책: `docs/stripe-checkout-sessions.md`

## 결제 상세 조회

- Method / Path: `GET /api/v1/payments/{paymentUuid}`
- Header: `X-Member-UUID`, `X-Internal-Token` (Gateway가 액세스 토큰 검증 후 설정)
- 내부 인증: `X-Internal-Token` 서명·만료·`sub` 검증 후, 헤더 UUID와 `sub`가 일치할 때만 UseCase 호출
- 응답: `ApiResponse`로 감싼 결제 상세 (`providerIntentId`, `clientSecret` 등 PG 민감정보 미포함)
- 권한: 결제 `buyerUuid`와 인증된 회원 UUID가 일치해야 한다. 불일치 시 HTTP 403 (`PAYMENT_ACCESS_DENIED`)
- 보존 조회: `createdAt` 기준 5년 초과 시 HTTP 404. 삭제·파기 정책은 미구현
- `refundedAt`: 성공 환불(`payment_refund.status=SUCCEEDED`)의 `completedAt`
- Gateway 경유 호출을 권장한다. 서비스 직접 호출 시에는 유효한 내부 토큰이 필요하다.

## 결제 취소

- Method / Path: `POST /api/v1/payments/{paymentUuid}/cancel`
- Header: `X-Member-UUID` (Gateway 인증). Request Body 없음
- 권한: 결제 구매자 본인만. 불일치 시 HTTP 403 (`PAYMENT_ACCESS_DENIED`)
- 성공: HTTP 200, `ApiResponse` + `{ paymentUuid, status, canceledAt }`
- 멱등: 이미 `CANCELED`면 기존 `canceledAt` 유지하고 200 반환 (이력 추가 없음)
- 허용 상태: `READY`/`PROCESSING`. `SUCCEEDED`/`FAILED`/`REFUNDED`는 409 (`INVALID_PAYMENT_STATE`)
- Session `open` → Stripe Expire 후 DB `CANCELED` (`change_source=USER`, 사유 `"사용자 결제 취소"`)
- Session `expired` → Expire 생략 후 DB 취소. `complete` → 취소 거부(409)
- Session 미연결 READY → 생성과 동일 Stripe 멱등 키로 복구. 진행 중/복구 거절(인증·권한·검증)/불확실/멱등 키 24h 경과 시 409(DB 유지). 복구 Session expire 후 Session ID와 함께 `CANCELED`
- Stripe 조회/Expire/복구 결과가 불확실하면 DB를 `CANCELED`로 바꾸지 않음 (502 `BAD_GATEWAY` 등)
- 취소 완료 후 동일 거래는 신규 결제 요청 가능 (`FAILED`/`CANCELED`만 슬롯 해제). `REFUNDED`는 슬롯 유지
- 상세 정책: `docs/payment-cancel.md`

## 결제 환불

- Method / Path: `POST /api/v1/payments/{paymentUuid}/refund`
- Header: `X-Member-UUID`, `Idempotency-Key` (필수)
- Body: `{ "reason": "..." }` (필수). 금액은 Body에 없고 서버가 결제 전액으로 결정
- 권한: 결제 구매자 본인만. 불일치 시 HTTP 403 (`PAYMENT_ACCESS_DENIED`)
- 결제 상태: `SUCCEEDED`만 신규 환불 허용. **구매 서비스의 거래 상태·환불 가능 여부 검증은 미구현**
- 환경변수 기반 환불 API 활성/비활성 차단은 사용하지 않는다. 코드에도 해당 차단 기능이 없다
- 구매 연동 전 한계: 배송 중·구매확정 거래도 결제 상태만 맞으면 환불 요청이 가능하다. 연동 완료 전까지 운영 배포·실사용자 제공은 보류한다
- 성공: HTTP 200, `ApiResponse` + `{ paymentUuid, refundUuid, paymentStatus, refundStatus, amount, currencyCode, completedAt }`
- Stripe `pending`/`requires_action` → `refundStatus=PROCESSING`, Payment는 `SUCCEEDED` 유지
- Stripe `succeeded` 확정 시에만 Payment `REFUNDED` (환불·결제·상태 이력 동일 TX)
- 사용자 reason과 Stripe reason(`requested_by_customer`) 분리
- PaymentIntent ID 우선, 없으면 Charge ID. metadata에 `paymentUuid`/`refundUuid`/`environment`
- 멱등: 동일 키 재요청은 기존 결과 반환. 다른 내용이면 409 (`IDEMPOTENCY_KEY_CONFLICT`)
- 활성 환불(READY/PROCESSING/SUCCEEDED)이 있으면 다른 키 신규 거절. `FAILED` 확정 후만 재시도
- READY 재생성은 환불 생성 시각 기준 Stripe 멱등 키 24시간 이내만. 경과 시 재요청하지 않음
- `REFUNDED`는 `active_trade_uuid`를 유지한다. 동일 `tradeUuid` 신규 결제는 409 (`ACTIVE_PAYMENT_EXISTS`). 재구매는 신규 거래 생성 방향(구매 서비스 연동 시 확정)
- Webhook: `refund.created` / `refund.updated` / `refund.failed` (`charge.refunded` 제외)
- 성공 이후 Stripe 실제 실패(재조회 확정) 시 환불 FAILED·결제 SUCCEEDED 복구. 분쟁 실패는 신규 환불 제한
- 상세 정책: `docs/payment-refund.md`

## 결제 환불 상세 조회

- Method / Path: `GET /api/v1/payments/{paymentUuid}/refund`
- Header: `X-Member-UUID` (Gateway 인증)
- 권한: 결제 구매자 본인만. 불일치 시 HTTP 403 (`PAYMENT_ACCESS_DENIED`)
- 조회: Stripe API를 호출하지 않고 내부 DB만 읽는다. 상태 변경 없음
- 대상: 해당 결제의 가장 최근 환불 요청 1건. `createdAt` 내림차순, 동률이면 `refundUuid` 문자열 내림차순
- 상태: `READY`, `PROCESSING`, `SUCCEEDED`, `FAILED` 모두 조회 가능
- 성공: HTTP 200, `ApiResponse` + `{ refundUuid, paymentUuid, refundAmount, currencyCode, refundStatus, reason, requestedAt, refundedAt }`
- `reason`은 구매자가 입력한 환불 요청 사유. `refundedAt`은 `SUCCEEDED`의 `completedAt`, 그 외 `null`
- `failureReason`, `providerRefundId`, `idempotencyKey`는 응답에 포함하지 않는다
- 결제 없음 또는 환불 없음: HTTP 404 (`NOT_FOUND`)
- 결제 상세 조회의 5년 조회 제한은 적용하지 않는다
- 상세 정책: `docs/payment-refund.md`

## 영속성 테스트

1. `payment_test`에 공식 SQL을 적용한다. 테스트는 `ddl-auto: update`를 사용하지만 generated column과 CHECK 제약은 SQL로 맞춘다.
2. `.env`에 `DB_USERNAME` / `DB_PASSWORD`를 설정한다. 필요 시 `PAYMENT_TEST_DB_URL`을 지정한다.
3. 테스트 실행:

```bash
./gradlew test --tests com.spark.backend_payment.adaptor.out.mysql.PaymentPersistenceAdapterTest
./gradlew test --tests com.spark.backend_payment.adaptor.out.mysql.mapper
```

## 결제 요청 테스트

```bash
./gradlew test --tests com.spark.backend_payment.application.service.CreatePaymentServiceTest
./gradlew test --tests com.spark.backend_payment.adaptor.in.web.controller.PaymentControllerTest
./gradlew test --tests com.spark.backend_payment.common.error.ErrorCodeTest
./gradlew test --tests com.spark.backend_payment.architecture.HexagonalArchitectureTest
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

## Stripe 웹훅 테스트

```bash
./gradlew test --tests com.spark.backend_payment.application.service.HandleStripeWebhookServiceTest
./gradlew test --tests com.spark.backend_payment.adaptor.out.pg.StripeWebhookVerificationAdaptorTest
./gradlew test --tests com.spark.backend_payment.adaptor.in.web.controller.StripeWebhookControllerTest
./gradlew test --tests com.spark.backend_payment.domain.model.PaymentTest
./gradlew test --tests com.spark.backend_payment.config.StripePropertiesTest
./gradlew test --tests com.spark.backend_payment.architecture.HexagonalArchitectureTest
```

로컬 E2E·Gateway 인증 예외·Dashboard Endpoint·Secret·재수신 정책은 `docs/stripe-webhook.md`를 참고한다.

## 결제 취소 테스트

```bash
./gradlew test --tests com.spark.backend_payment.application.service.CancelPaymentServiceTest
./gradlew test --tests com.spark.backend_payment.adaptor.in.web.controller.PaymentControllerTest
./gradlew test --tests com.spark.backend_payment.adaptor.out.pg.StripeCheckoutAdapterTest
./gradlew test --tests com.spark.backend_payment.adaptor.out.mysql.PaymentPersistenceAdapterTest
```

## 결제 환불 테스트

```bash
./gradlew test --tests com.spark.backend_payment.application.service.RefundPaymentServiceTest
./gradlew test --tests com.spark.backend_payment.application.service.HandleStripeWebhookServiceTest
./gradlew test --tests com.spark.backend_payment.adaptor.in.web.controller.PaymentControllerTest
./gradlew test --tests com.spark.backend_payment.domain.model.PaymentRefundTest
```

## 결제 환불 상세 조회 테스트

```bash
./gradlew test --tests com.spark.backend_payment.application.service.GetRefundDetailServiceTest
./gradlew test --tests com.spark.backend_payment.adaptor.in.web.controller.PaymentControllerTest
./gradlew test --tests com.spark.backend_payment.application.service.GetPaymentDetailServiceTest
./gradlew test --tests com.spark.backend_payment.application.service.RefundPaymentServiceTest
./gradlew test --tests com.spark.backend_payment.architecture.HexagonalArchitectureTest
```

## 결제 이벤트 Outbox 테스트

기본 `test`는 Kafka 통합 테스트를 제외한다. 테스트 프로필은 `ddl-auto: update`다. `outbox_event`의 CHECK 제약과 조회 인덱스는 Hibernate가 보장하지 않으므로, 필요하면 `docs/payment-events.md`의 스키마를 기준으로 맞춘다. 테스트 프로필에서는 Scheduler가 자동 실행되지 않는다.

```bash
./gradlew test --tests com.spark.backend_payment.application.service.PaymentEventOutboxRecorderTest
./gradlew test --tests com.spark.backend_payment.application.service.PublishOutboxEventsServiceTest
./gradlew test --tests com.spark.backend_payment.adaptor.out.kafka.KafkaPaymentEventPublisherTest
./gradlew test --tests com.spark.backend_payment.adaptor.out.mysql.OutboxEventPersistenceAdapterTest
./gradlew test --tests com.spark.backend_payment.adaptor.out.mysql.PaymentOutboxAtomicityTest
./gradlew test --tests com.spark.backend_payment.architecture.HexagonalArchitectureTest
```

실제 Broker가 준비된 뒤 Kafka 통합 테스트를 실행한다. `KAFKA_BOOTSTRAP_SERVERS`는 테스트 환경의 Broker 주소를 가리켜야 한다.

```bash
./gradlew kafkaIntegrationTest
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
