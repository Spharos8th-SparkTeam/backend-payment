# 결제 이벤트 발행과 Transactional Outbox

결제 성공과 환불 완료는 Kafka Topic `payment.events`로 전달한다. 전달 방식은 at-least-once이며, Consumer는 `eventId`로 중복을 제거한다.

결제 DB의 `processed_event`는 이번 발행 경로에서 사용하지 않는다.

## 이벤트 명세

| 항목 | 값 |
|---|---|
| Topic | `payment.events` |
| Message Key | `tradeUuid` |
| Event Version | `1` |
| 시간 형식 | UTC ISO 8601 |
| 금액 | JSON number. `BigDecimal.toPlainString()` 기준 |

발행 이벤트는 `PAYMENT_SUCCEEDED`, `PAYMENT_REFUNDED`만 사용한다.

`PAYMENT_FAILED`, `PAYMENT_EXPIRED`, `PAYMENT_CANCELED`는 발행하지 않는다. 구매 서비스는 재결제 여부를 결제 상세 `status`로 판단한다. Session 만료는 `CANCELED`로 저장되므로 상세 조회의 `FAILED`, `CANCELED`가 재결제 가능 상태다. 같은 거래의 이벤트 순서는 message key `tradeUuid`로 유지하고, Transactional Outbox 발행·재시도 정책은 그대로 둔다.

### PAYMENT_SUCCEEDED

실제 결제 상태가 `PROCESSING`에서 `SUCCEEDED`로 전이된 경우에만 기록한다.

- `aggregate_type`: `PAYMENT`
- `aggregate_uuid`: `paymentUuid`
- `partition_key`: `tradeUuid`
- `dedupe_key`: `PAYMENT_SUCCEEDED:{paymentUuid}`
- `occurredAt`: `approvedAt`

```json
{
  "eventId": "11111111-1111-1111-1111-111111111111",
  "eventType": "PAYMENT_SUCCEEDED",
  "eventVersion": 1,
  "occurredAt": "2026-01-01T00:00:00Z",
  "data": {
    "paymentUuid": "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
    "tradeUuid": "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb",
    "buyerUuid": "cccccccc-cccc-cccc-cccc-cccccccccccc",
    "productUuid": "dddddddd-dddd-dddd-dddd-dddddddddddd",
    "amount": 25.00,
    "currencyCode": "USD",
    "methodCode": "CARD",
    "status": "SUCCEEDED",
    "approvedAt": "2026-01-01T00:00:00Z"
  }
}
```

### PAYMENT_REFUNDED

환불 API가 Stripe `succeeded`를 즉시 확정한 경우와, 환불 웹훅이 성공을 확정한 경우 모두 기록한다. 결제 상태가 실제로 `REFUNDED`로 전이된 경우에만 기록한다.

- `dedupe_key`: `PAYMENT_REFUNDED:{refundUuid}`
- `occurredAt`: 환불 `completedAt`
- `data.status`: `REFUNDED`

```json
{
  "eventId": "22222222-2222-2222-2222-222222222222",
  "eventType": "PAYMENT_REFUNDED",
  "eventVersion": 1,
  "occurredAt": "2026-01-02T03:04:05Z",
  "data": {
    "paymentUuid": "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
    "refundUuid": "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee",
    "tradeUuid": "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb",
    "buyerUuid": "cccccccc-cccc-cccc-cccc-cccccccccccc",
    "productUuid": "dddddddd-dddd-dddd-dddd-dddddddddddd",
    "amount": 25.00,
    "refundAmount": 25.00,
    "currencyCode": "USD",
    "status": "REFUNDED",
    "refundedAt": "2026-01-02T03:04:05Z"
  }
}
```

재발행은 최초 `eventId`와 payload를 유지한다.

## Outbox 동작

상태 변경, `payment_status_log`, `outbox_event` 저장은 같은 로컬 트랜잭션에서 처리한다. Outbox 저장이 실패하면 상태 변경과 이력도 함께 롤백된다.

Kafka 발행은 해당 트랜잭션이 커밋된 뒤 Scheduler가 수행한다.

- 상태: `PENDING`, `PUBLISHING`, `PUBLISHED`, `FAILED`
- Scheduler: `fixedDelay` 2초
- 한 번의 실행에서 최대 50건을 한 건씩 처리한다. 선점할 이벤트가 없으면 즉시 종료한다.
- 선점은 `SELECT ... FOR UPDATE SKIP LOCKED`로 수행한다.
- 선점 트랜잭션을 커밋한 뒤 Kafka를 호출한다. Kafka 호출 중에는 DB 트랜잭션과 Row Lock을 유지하지 않는다.
- 실제 Broker ACK와 RecordMetadata를 확인한 뒤에만 `PUBLISHED`로 바꾼다.
- 같은 `partition_key`에서 앞선 이벤트가 `PUBLISHED`가 아니면 후속 이벤트를 선점하지 않는다. `FAILED`도 후속 발행을 막는다.

### Claim Token과 Lease

- `claimed_by`는 발행 프로세스 식별자, `claim_token`은 선점마다 새로 만드는 UUID다.
- Lease는 45초다.
- 발행 결과 반영은 상태가 `PUBLISHING`이고, `claim_token`이 현재 값과 같으며, Lease가 아직 만료되지 않은 경우에만 적용한다.
- 이전 선점의 늦은 성공·실패 결과는 새 선점 상태를 바꾸지 않는다.

### 재시도

- 최초 발행 실패와 Lease 만료 복구를 `retry_count`에 합산한다.
- 합산 10회에 도달하면 `FAILED`로 둔다.
- Lease 만료 복구로 `retry_count`가 10이 되면 Kafka를 다시 호출하지 않고 `FAILED`로 둔다.
- 재시도 대기 시간은 `min(2^retry_count, 300)`초다. 최대 대기는 5분이다.
- 관리자 재처리 API는 제공하지 않는다.

Kafka Producer 설정:

| 항목 | 값 |
|---|---|
| acks | all |
| enable.idempotence | true |
| max.block.ms | 3000 |
| request.timeout.ms | 10000 |
| delivery.timeout.ms | 20000 |
| ACK 대기 | 22초 |
| Lease | 45초 |

## 환경변수

| 이름 | 용도 |
|---|---|
| `KAFKA_BOOTSTRAP_SERVERS` | Kafka Broker 주소. Local은 `.env`에 실제 확인된 주소를 넣는다. |

Prod 배포는 GitHub Secret `PROD_KAFKA_BOOTSTRAP_SERVERS`를 컨테이너 환경변수 `KAFKA_BOOTSTRAP_SERVERS`로 전달한다. 주소는 소스와 YAML에 적지 않는다.

Dev Kafka 주소와 `DEV_KAFKA_BOOTSTRAP_SERVERS`는 아직 준비되지 않았다. Dev 설정이 끝나기 전에는 Kafka 연결이 필요한 이 버전을 Dev에 배포하지 않는다.

결제 Kafka 설정은 `backend-config`의 `config-repo/backend-payment.yml`이 `spring.kafka.bootstrap-servers=${KAFKA_BOOTSTRAP_SERVERS}`로 제공한다. 결제 서비스의 `application.yml`도 같은 키와 환경변수를 유지한다. Config Server 값이 있으면 그 값이 우선하고, 키와 기본 동작은 서비스 설정과 같다.

## Kafka 장애 대응

- Broker 장애나 ACK 실패는 결제·환불 상태를 되돌리지 않는다. 이벤트는 `PENDING`으로 돌아가 재시도된다.
- 10회 실패 후 `FAILED`가 되면 같은 거래의 후속 이벤트도 발행되지 않는다.
- `last_error`로 원인을 확인한 뒤 아래 운영 재처리 절차를 사용한다.
- Lease가 만료된 `PUBLISHING` 이벤트는 다음 선점에서 복구된다.

## 운영 재처리

대상 이벤트를 확인한다.

```sql
SELECT id, event_id, partition_key, event_type, status, retry_count, last_error, occurred_at
FROM outbox_event
WHERE status = 'FAILED'
ORDER BY id;
```

같은 거래의 선행 `FAILED` 이벤트를 먼저 재처리한다. `event_id`와 `payload`는 변경하지 않는다.

```sql
UPDATE outbox_event
SET status = 'PENDING',
    retry_count = 0,
    next_retry_at = NULL,
    last_error = NULL,
    published_at = NULL,
    claimed_by = NULL,
    claim_token = NULL,
    claimed_until = NULL
WHERE event_id = '재처리할-event-id'
  AND status = 'FAILED'
  AND published_at IS NULL;
```

Scheduler가 다시 선점하면 기존 `eventId`와 payload로 발행한다. 선행 이벤트가 `PUBLISHED`가 된 뒤에 후속 이벤트가 발행된다.

## 스키마 적용

SQL은 사용자가 직접 실행한다. 이 문서는 절차만 적으며, 애플리케이션이 Dev/Prod DB를 변경하지 않는다. 기존 결제 데이터에 대한 소급 이벤트는 만들지 않는다.

MySQL 버전 확인:

```sql
SELECT VERSION();
```

`SELECT ... FOR UPDATE SKIP LOCKED`를 사용하므로 MySQL 8.0.1 이상이 필요하다.

현재 결제 DB에 `outbox_event`가 없다고 가정하지 않는다. 적용 전에 테이블 존재 여부와 컬럼을 확인한다. 기존 테이블이 있는 DB에 `payment-current.sql` 전체를 다시 실행하지 않는다.

```sql
SHOW TABLES LIKE 'outbox_event';
SHOW CREATE TABLE outbox_event;
SHOW COLUMNS FROM outbox_event;
SHOW INDEX FROM outbox_event;
SELECT COUNT(*) AS outbox_row_count FROM outbox_event;
```

### 기존 DDL과 현재 스키마

`develop`의 기존 `outbox_event`는 다음 컬럼만 가진다.

- `id`, `event_id`, `aggregate_type`, `aggregate_uuid`, `event_type`, `payload`, `occurred_at`, `published_at`
- 기본 키 `id`, 고유 키 `uk_outbox_event(event_id)`
- 인덱스 `ix_outbox_unpublished(published_at, id)`
- 테이블 주석: `결제 성공, 실패, 취소 아웃박스`

현재 Entity와 `docs/database/payment-current.sql`은 발행 선점에 필요한 컬럼을 추가한다.

- `partition_key` CHAR(36) NOT NULL
- `dedupe_key` VARCHAR(120) NOT NULL
- `status` VARCHAR(20) NOT NULL DEFAULT 'PENDING'
- `retry_count` INT NOT NULL DEFAULT 0
- `next_retry_at` DATETIME(6) NULL
- `last_error` VARCHAR(500) NULL
- `claimed_by` VARCHAR(64) NULL
- `claim_token` CHAR(36) NULL
- `claimed_until` DATETIME(6) NULL
- 고유 키 `uk_outbox_dedupe(dedupe_key)`
- CHECK `ck_outbox_status`, `ck_outbox_retry_count`, `ck_outbox_aggregate_type`, `ck_outbox_event_type`, `ck_outbox_published_consistency`
- 인덱스 `ix_outbox_claim(status, next_retry_at, claimed_until, id)`, `ix_outbox_partition_order(partition_key, id, status)`
- 테이블 주석: `결제 성공, 환불 완료 아웃박스`

기존 인덱스 `ix_outbox_unpublished`는 현재 선점 조회에 사용하지 않는다.

`processed_event`는 현재 결제 서비스의 이벤트 발행 경로에서 사용하지 않는다. 발행 기능 기동에 필수는 아니며, Consumer 측 멱등 저장이 필요할 때 생성한다.

### 테이블이 없는 경우

아래 CREATE로 `outbox_event`를 만든다. `processed_event`가 없고 Consumer 멱등 저장이 필요하면 그다음 CREATE를 실행한다.

```sql
CREATE TABLE outbox_event (
    `id` BIGINT NOT NULL AUTO_INCREMENT,
    `event_id` CHAR(36) NOT NULL,
    `aggregate_type` VARCHAR(40) NOT NULL,
    `aggregate_uuid` CHAR(36) NOT NULL,
    `partition_key` CHAR(36) NOT NULL,
    `event_type` VARCHAR(80) NOT NULL,
    `dedupe_key` VARCHAR(120) NOT NULL,
    `payload` JSON NOT NULL,
    `occurred_at` DATETIME(6) NOT NULL,
    `published_at` DATETIME(6) NULL,
    `status` VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    `retry_count` INT NOT NULL DEFAULT 0,
    `next_retry_at` DATETIME(6) NULL,
    `last_error` VARCHAR(500) NULL,
    `claimed_by` VARCHAR(64) NULL,
    `claim_token` CHAR(36) NULL,
    `claimed_until` DATETIME(6) NULL,

    PRIMARY KEY (id),

    UNIQUE KEY uk_outbox_event (event_id),
    UNIQUE KEY uk_outbox_dedupe (dedupe_key),

    CONSTRAINT ck_outbox_status
        CHECK (status IN ('PENDING', 'PUBLISHING', 'PUBLISHED', 'FAILED')),
    CONSTRAINT ck_outbox_retry_count
        CHECK (retry_count >= 0),
    CONSTRAINT ck_outbox_aggregate_type
        CHECK (aggregate_type = 'PAYMENT'),
    CONSTRAINT ck_outbox_event_type
        CHECK (event_type IN ('PAYMENT_SUCCEEDED', 'PAYMENT_REFUNDED')),
    CONSTRAINT ck_outbox_published_consistency
        CHECK (
            (status = 'PUBLISHED' AND published_at IS NOT NULL
                AND claim_token IS NULL AND claimed_by IS NULL AND claimed_until IS NULL)
            OR
            (status = 'PUBLISHING' AND published_at IS NULL
                AND claim_token IS NOT NULL AND claimed_by IS NOT NULL AND claimed_until IS NOT NULL)
            OR
            (status IN ('PENDING', 'FAILED') AND published_at IS NULL
                AND claim_token IS NULL AND claimed_by IS NULL AND claimed_until IS NULL)
        ),

    KEY ix_outbox_claim (status, next_retry_at, claimed_until, id),
    KEY ix_outbox_partition_order (partition_key, id, status)
) COMMENT='결제 성공, 환불 완료 아웃박스';

CREATE TABLE processed_event (
    `event_id` CHAR(36) NOT NULL,
    `event_type` VARCHAR(80) NOT NULL,
    `source_service` VARCHAR(40) NOT NULL,
    `processed_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),

    PRIMARY KEY (event_id)
) COMMENT='거래 취소에 따른 결제 취소 이벤트의 멱등 키';
```

### 테이블이 비어 있는 경우

행이 없고 보존할 데이터가 없음을 확인한 뒤에만 교체한다.

```sql
SELECT COUNT(*) AS outbox_row_count FROM outbox_event;
```

`outbox_row_count`가 0일 때만 기존 테이블을 제거하고 현재 CREATE를 실행한다.

```sql
DROP TABLE outbox_event;
```

그다음 위 `CREATE TABLE outbox_event`를 실행한다. 행이 하나라도 있으면 DROP하지 않고 아래 데이터 보정 절차를 사용한다.

### 테이블에 데이터가 있는 경우

기존 행을 유지한 채 컬럼을 추가하고 보정한 뒤 제약조건과 인덱스를 적용한다. 중간 단계에서 실패하면 이후 단계를 진행하지 않는다.

1. 현재 컬럼과 행 수를 기록한다. 이미 현재 스키마와 같으면 이후 단계를 실행하지 않는다.

2. 없는 컬럼만 NULL 허용으로 추가한다. 기존 행이 있으므로 처음부터 NOT NULL로 추가하지 않는다.

```sql
ALTER TABLE outbox_event
    ADD COLUMN partition_key CHAR(36) NULL,
    ADD COLUMN dedupe_key VARCHAR(120) NULL,
    ADD COLUMN status VARCHAR(20) NULL,
    ADD COLUMN retry_count INT NULL,
    ADD COLUMN next_retry_at DATETIME(6) NULL,
    ADD COLUMN last_error VARCHAR(500) NULL,
    ADD COLUMN claimed_by VARCHAR(64) NULL,
    ADD COLUMN claim_token CHAR(36) NULL,
    ADD COLUMN claimed_until DATETIME(6) NULL;
```

이미 있는 컬럼은 추가하지 않는다.

3. 기존 발행 완료 행만 상태를 맞춘다. `published_at`이 있으면 `PUBLISHED`로 두고, `event_id`, `aggregate_uuid`, `payload`, `published_at`은 바꾸지 않는다. 미발행 행은 이 단계에서 `PENDING`으로 바꾸지 않는다. 발행 중이던 행은 이 기능 이전에 없으므로 claim 컬럼은 비운다.

```sql
UPDATE outbox_event
SET status = 'PUBLISHED',
    retry_count = COALESCE(retry_count, 0),
    next_retry_at = NULL,
    last_error = NULL,
    claimed_by = NULL,
    claim_token = NULL,
    claimed_until = NULL
WHERE published_at IS NOT NULL
  AND (status IS NULL OR status <> 'PUBLISHED' OR retry_count IS NULL);

UPDATE outbox_event
SET retry_count = COALESCE(retry_count, 0),
    next_retry_at = NULL,
    last_error = NULL,
    claimed_by = NULL,
    claim_token = NULL,
    claimed_until = NULL
WHERE published_at IS NULL
  AND retry_count IS NULL;
```

4. 필수 경로, UUID, 이벤트 계약, 타임스탬프를 한 기준으로 검증한다. 이후 키 보정, `PENDING` 전환, 재실행, 제약조건 적용 전 확인은 모두 이 기준을 사용한다. 경로 누락, SQL NULL, JSON null, 빈 문자열은 서로 구분해 모두 오류로 본다. 비교 결과가 UNKNOWN이 되지 않도록 `COALESCE`와 `JSON_CONTAINS_PATH`로 누락 경로를 오류에 포함한다. 잘못된 값을 임의의 UUID로 대체하지 않는다. `UUID()`나 새 식별자로 채우지 않는다.

공통 필수 경로는 `eventId`, `eventType`, `eventVersion`, `occurredAt`, `data`, `data.paymentUuid`, `data.tradeUuid`, `data.buyerUuid`, `data.productUuid`, `data.amount`, `data.currencyCode`, `data.status`다. `PAYMENT_SUCCEEDED`는 `data.methodCode`, `data.approvedAt`을 더 요구한다. `PAYMENT_REFUNDED`는 `data.refundUuid`, `data.refundAmount`, `data.refundedAt`을 더 요구한다.

`tradeUuid`, `paymentUuid`, `refundUuid`, `buyerUuid`, `productUuid`, payload `eventId`는 JSON 문자열이고 UUID 형식이어야 한다. 문자열 `"null"`도 제외한다. payload `eventId`는 DB `event_id`와 같아야 한다. `eventVersion`은 숫자 `1`이어야 한다. `eventType`은 DB `event_type`과 같아야 한다. `aggregate_uuid`는 `data.paymentUuid`와 같아야 한다.

`occurredAt`, `approvedAt`, `refundedAt`은 UTC 형식 `YYYY-MM-DDTHH:MM:SS[.fraction]Z`를 유지한다. 소수점 이하 초는 Java `Instant`가 만들 수 있는 1자리에서 9자리까지 허용한다. 형식 검사만으로 유효하다고 보지 않고, 월, 일, 시, 분, 초 범위와 월별 일수, 윤년을 확인한다. `STR_TO_DATE`와 `DATETIME(6)` 파싱은 사용하지 않는다. 7자리 이상 소수점 초를 날짜 파싱이 거부하거나 잘라내지 않게 하기 위해서다.

이미 채워진 `partition_key`, `dedupe_key`도 검증한다. `partition_key`는 `data.tradeUuid`와 같아야 한다. `PAYMENT_SUCCEEDED`의 `dedupe_key`는 `PAYMENT_SUCCEEDED:{paymentUuid}`, `PAYMENT_REFUNDED`의 `dedupe_key`는 `PAYMENT_REFUNDED:{refundUuid}`여야 한다. 키가 아직 NULL인 행은 이 일치 검사에서 제외하고, 키를 채운 뒤 다시 검사한다.

발행 완료 행도 오류 조회에 포함한다. 발행 완료 행의 `event_id`, `payload`, `published_at`, 이미 채워진 `partition_key`, `dedupe_key`는 바꾸지 않고 재발행하지 않는다.

```sql
DROP TEMPORARY TABLE IF EXISTS outbox_migration_invalid;

CREATE TEMPORARY TABLE outbox_migration_invalid AS
SELECT id
FROM outbox_event
WHERE payload IS NULL
   OR COALESCE(aggregate_type, '') <> 'PAYMENT'
   OR COALESCE(event_type, '') NOT IN ('PAYMENT_SUCCEEDED', 'PAYMENT_REFUNDED')
   OR event_id IS NULL
   OR event_id NOT REGEXP '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
   OR COALESCE(JSON_CONTAINS_PATH(payload, 'one', '$.eventId'), 0) <> 1
   OR COALESCE(JSON_TYPE(JSON_EXTRACT(payload, '$.eventId')), 'MISSING') <> 'STRING'
   OR COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.eventId')), '') = ''
   OR LOWER(COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.eventId')), '')) = 'null'
   OR COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.eventId')), '')
        NOT REGEXP '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
   OR NOT (JSON_UNQUOTE(JSON_EXTRACT(payload, '$.eventId')) <=> event_id)
   OR COALESCE(JSON_CONTAINS_PATH(payload, 'one', '$.eventType'), 0) <> 1
   OR COALESCE(JSON_TYPE(JSON_EXTRACT(payload, '$.eventType')), 'MISSING') <> 'STRING'
   OR COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.eventType')), '') = ''
   OR NOT (JSON_UNQUOTE(JSON_EXTRACT(payload, '$.eventType')) <=> event_type)
   OR COALESCE(JSON_CONTAINS_PATH(payload, 'one', '$.eventVersion'), 0) <> 1
   OR COALESCE(JSON_TYPE(JSON_EXTRACT(payload, '$.eventVersion')), 'MISSING')
        NOT IN ('INTEGER', 'UNSIGNED INTEGER')
   OR NOT (JSON_EXTRACT(payload, '$.eventVersion') <=> CAST(1 AS JSON))
   OR COALESCE(JSON_CONTAINS_PATH(payload, 'one', '$.occurredAt'), 0) <> 1
   OR COALESCE(JSON_TYPE(JSON_EXTRACT(payload, '$.occurredAt')), 'MISSING') <> 'STRING'
   OR COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.occurredAt')), '') = ''
   OR COALESCE(
        JSON_UNQUOTE(JSON_EXTRACT(payload, '$.occurredAt'))
            REGEXP '^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?Z$',
        0) <> 1
   OR COALESCE(CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.occurredAt')), 6, 2) AS UNSIGNED), 0)
        NOT BETWEEN 1 AND 12
   OR COALESCE(CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.occurredAt')), 12, 2) AS UNSIGNED), 99)
        NOT BETWEEN 0 AND 23
   OR COALESCE(CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.occurredAt')), 15, 2) AS UNSIGNED), 99)
        NOT BETWEEN 0 AND 59
   OR COALESCE(CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.occurredAt')), 18, 2) AS UNSIGNED), 99)
        NOT BETWEEN 0 AND 59
   OR COALESCE(CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.occurredAt')), 9, 2) AS UNSIGNED), 0) < 1
   OR COALESCE(CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.occurredAt')), 9, 2) AS UNSIGNED), 0)
        > CASE
            WHEN CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.occurredAt')), 6, 2) AS UNSIGNED)
                IN (1, 3, 5, 7, 8, 10, 12) THEN 31
            WHEN CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.occurredAt')), 6, 2) AS UNSIGNED)
                IN (4, 6, 9, 11) THEN 30
            WHEN CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.occurredAt')), 6, 2) AS UNSIGNED) = 2
                AND (
                    (
                        CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.occurredAt')), 1, 4) AS UNSIGNED) % 4 = 0
                        AND CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.occurredAt')), 1, 4) AS UNSIGNED) % 100 <> 0
                    )
                    OR CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.occurredAt')), 1, 4) AS UNSIGNED) % 400 = 0
                ) THEN 29
            WHEN CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.occurredAt')), 6, 2) AS UNSIGNED) = 2 THEN 28
            ELSE 0
          END
   OR COALESCE(JSON_CONTAINS_PATH(payload, 'one', '$.data'), 0) <> 1
   OR COALESCE(JSON_TYPE(JSON_EXTRACT(payload, '$.data')), 'MISSING') <> 'OBJECT'
   OR COALESCE(JSON_CONTAINS_PATH(payload, 'one', '$.data.paymentUuid'), 0) <> 1
   OR COALESCE(JSON_TYPE(JSON_EXTRACT(payload, '$.data.paymentUuid')), 'MISSING') <> 'STRING'
   OR COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.paymentUuid')), '') = ''
   OR LOWER(COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.paymentUuid')), '')) = 'null'
   OR COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.paymentUuid')), '')
        NOT REGEXP '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
   OR NOT (aggregate_uuid <=> JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.paymentUuid')))
   OR COALESCE(JSON_CONTAINS_PATH(payload, 'one', '$.data.tradeUuid'), 0) <> 1
   OR COALESCE(JSON_TYPE(JSON_EXTRACT(payload, '$.data.tradeUuid')), 'MISSING') <> 'STRING'
   OR COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.tradeUuid')), '') = ''
   OR LOWER(COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.tradeUuid')), '')) = 'null'
   OR COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.tradeUuid')), '')
        NOT REGEXP '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
   OR COALESCE(JSON_CONTAINS_PATH(payload, 'one', '$.data.buyerUuid'), 0) <> 1
   OR COALESCE(JSON_TYPE(JSON_EXTRACT(payload, '$.data.buyerUuid')), 'MISSING') <> 'STRING'
   OR COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.buyerUuid')), '') = ''
   OR LOWER(COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.buyerUuid')), '')) = 'null'
   OR COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.buyerUuid')), '')
        NOT REGEXP '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
   OR COALESCE(JSON_CONTAINS_PATH(payload, 'one', '$.data.productUuid'), 0) <> 1
   OR COALESCE(JSON_TYPE(JSON_EXTRACT(payload, '$.data.productUuid')), 'MISSING') <> 'STRING'
   OR COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.productUuid')), '') = ''
   OR LOWER(COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.productUuid')), '')) = 'null'
   OR COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.productUuid')), '')
        NOT REGEXP '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
   OR COALESCE(JSON_CONTAINS_PATH(payload, 'one', '$.data.amount'), 0) <> 1
   OR COALESCE(JSON_TYPE(JSON_EXTRACT(payload, '$.data.amount')), 'MISSING')
        NOT IN ('INTEGER', 'UNSIGNED INTEGER', 'DOUBLE', 'DECIMAL')
   OR COALESCE(JSON_CONTAINS_PATH(payload, 'one', '$.data.currencyCode'), 0) <> 1
   OR COALESCE(JSON_TYPE(JSON_EXTRACT(payload, '$.data.currencyCode')), 'MISSING') <> 'STRING'
   OR COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.currencyCode')), '') = ''
   OR COALESCE(JSON_CONTAINS_PATH(payload, 'one', '$.data.status'), 0) <> 1
   OR COALESCE(JSON_TYPE(JSON_EXTRACT(payload, '$.data.status')), 'MISSING') <> 'STRING'
   OR COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.status')), '') = ''
   OR (
        event_type = 'PAYMENT_SUCCEEDED'
        AND (
            COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.status')), '') <> 'SUCCEEDED'
            OR COALESCE(JSON_CONTAINS_PATH(payload, 'one', '$.data.methodCode'), 0) <> 1
            OR COALESCE(JSON_TYPE(JSON_EXTRACT(payload, '$.data.methodCode')), 'MISSING') <> 'STRING'
            OR COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.methodCode')), '') = ''
            OR COALESCE(JSON_CONTAINS_PATH(payload, 'one', '$.data.approvedAt'), 0) <> 1
            OR COALESCE(JSON_TYPE(JSON_EXTRACT(payload, '$.data.approvedAt')), 'MISSING') <> 'STRING'
            OR COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.approvedAt')), '') = ''
            OR COALESCE(
                JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.approvedAt'))
                    REGEXP '^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?Z$',
                0) <> 1
            OR COALESCE(CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.approvedAt')), 6, 2) AS UNSIGNED), 0)
                NOT BETWEEN 1 AND 12
            OR COALESCE(CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.approvedAt')), 12, 2) AS UNSIGNED), 99)
                NOT BETWEEN 0 AND 23
            OR COALESCE(CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.approvedAt')), 15, 2) AS UNSIGNED), 99)
                NOT BETWEEN 0 AND 59
            OR COALESCE(CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.approvedAt')), 18, 2) AS UNSIGNED), 99)
                NOT BETWEEN 0 AND 59
            OR COALESCE(CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.approvedAt')), 9, 2) AS UNSIGNED), 0) < 1
            OR COALESCE(CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.approvedAt')), 9, 2) AS UNSIGNED), 0)
                > CASE
                    WHEN CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.approvedAt')), 6, 2) AS UNSIGNED)
                        IN (1, 3, 5, 7, 8, 10, 12) THEN 31
                    WHEN CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.approvedAt')), 6, 2) AS UNSIGNED)
                        IN (4, 6, 9, 11) THEN 30
                    WHEN CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.approvedAt')), 6, 2) AS UNSIGNED) = 2
                        AND (
                            (
                                CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.approvedAt')), 1, 4) AS UNSIGNED) % 4 = 0
                                AND CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.approvedAt')), 1, 4) AS UNSIGNED) % 100 <> 0
                            )
                            OR CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.approvedAt')), 1, 4) AS UNSIGNED) % 400 = 0
                        ) THEN 29
                    WHEN CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.approvedAt')), 6, 2) AS UNSIGNED) = 2 THEN 28
                    ELSE 0
                  END
        )
   )
   OR (
        event_type = 'PAYMENT_REFUNDED'
        AND (
            COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.status')), '') <> 'REFUNDED'
            OR COALESCE(JSON_CONTAINS_PATH(payload, 'one', '$.data.refundUuid'), 0) <> 1
            OR COALESCE(JSON_TYPE(JSON_EXTRACT(payload, '$.data.refundUuid')), 'MISSING') <> 'STRING'
            OR COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundUuid')), '') = ''
            OR LOWER(COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundUuid')), '')) = 'null'
            OR COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundUuid')), '')
                NOT REGEXP '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
            OR COALESCE(JSON_CONTAINS_PATH(payload, 'one', '$.data.refundAmount'), 0) <> 1
            OR COALESCE(JSON_TYPE(JSON_EXTRACT(payload, '$.data.refundAmount')), 'MISSING')
                NOT IN ('INTEGER', 'UNSIGNED INTEGER', 'DOUBLE', 'DECIMAL')
            OR COALESCE(JSON_CONTAINS_PATH(payload, 'one', '$.data.refundedAt'), 0) <> 1
            OR COALESCE(JSON_TYPE(JSON_EXTRACT(payload, '$.data.refundedAt')), 'MISSING') <> 'STRING'
            OR COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundedAt')), '') = ''
            OR COALESCE(
                JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundedAt'))
                    REGEXP '^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?Z$',
                0) <> 1
            OR COALESCE(CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundedAt')), 6, 2) AS UNSIGNED), 0)
                NOT BETWEEN 1 AND 12
            OR COALESCE(CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundedAt')), 12, 2) AS UNSIGNED), 99)
                NOT BETWEEN 0 AND 23
            OR COALESCE(CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundedAt')), 15, 2) AS UNSIGNED), 99)
                NOT BETWEEN 0 AND 59
            OR COALESCE(CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundedAt')), 18, 2) AS UNSIGNED), 99)
                NOT BETWEEN 0 AND 59
            OR COALESCE(CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundedAt')), 9, 2) AS UNSIGNED), 0) < 1
            OR COALESCE(CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundedAt')), 9, 2) AS UNSIGNED), 0)
                > CASE
                    WHEN CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundedAt')), 6, 2) AS UNSIGNED)
                        IN (1, 3, 5, 7, 8, 10, 12) THEN 31
                    WHEN CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundedAt')), 6, 2) AS UNSIGNED)
                        IN (4, 6, 9, 11) THEN 30
                    WHEN CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundedAt')), 6, 2) AS UNSIGNED) = 2
                        AND (
                            (
                                CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundedAt')), 1, 4) AS UNSIGNED) % 4 = 0
                                AND CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundedAt')), 1, 4) AS UNSIGNED) % 100 <> 0
                            )
                            OR CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundedAt')), 1, 4) AS UNSIGNED) % 400 = 0
                        ) THEN 29
                    WHEN CAST(SUBSTRING(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundedAt')), 6, 2) AS UNSIGNED) = 2 THEN 28
                    ELSE 0
                  END
        )
   )
   OR (
        partition_key IS NOT NULL
        AND NOT (partition_key <=> JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.tradeUuid')))
   )
   OR (
        dedupe_key IS NOT NULL
        AND event_type = 'PAYMENT_SUCCEEDED'
        AND NOT (
            dedupe_key <=> CONCAT(
                'PAYMENT_SUCCEEDED:',
                JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.paymentUuid')))
        )
   )
   OR (
        dedupe_key IS NOT NULL
        AND event_type = 'PAYMENT_REFUNDED'
        AND NOT (
            dedupe_key <=> CONCAT(
                'PAYMENT_REFUNDED:',
                JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundUuid')))
        )
   );

SELECT o.id, o.event_id, o.event_type, o.status, o.published_at, o.partition_key, o.dedupe_key
FROM outbox_event o
INNER JOIN outbox_migration_invalid i ON i.id = o.id;
```

조회 결과가 있으면 해당 행을 운영자가 확인한다. 미발행 행은 보정 전까지 발행 대상으로 바꾸지 않는다. 발행 완료 행은 상태와 식별자를 유지한 채 확인만 한다. payload를 보정한 뒤에는 이 단계부터 다시 실행한다. 이미 `PENDING`인 미발행 행이 다시 오류로 조회되면 발행 대상에서 제외한다.

```sql
UPDATE outbox_event o
INNER JOIN outbox_migration_invalid i ON i.id = o.id
SET o.status = NULL
WHERE o.published_at IS NULL
  AND o.status = 'PENDING';
```

5. 키를 채우거나 미발행 키를 맞추기 전에 `dedupe_key` UNIQUE 충돌을 확인한다. 아래 조회가 한 건이라도 반환하면 키를 바꾸지 않고 중단한다.

```sql
SELECT expected_dedupe_key, COUNT(*) AS duplicate_count
FROM (
    SELECT
        CASE
            WHEN published_at IS NOT NULL AND dedupe_key IS NOT NULL THEN dedupe_key
            WHEN event_type = 'PAYMENT_SUCCEEDED' THEN CONCAT(
                'PAYMENT_SUCCEEDED:',
                JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.paymentUuid')))
            WHEN event_type = 'PAYMENT_REFUNDED' THEN CONCAT(
                'PAYMENT_REFUNDED:',
                JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundUuid')))
            ELSE dedupe_key
        END AS expected_dedupe_key
    FROM outbox_event
) expected
WHERE expected_dedupe_key IS NOT NULL
GROUP BY expected_dedupe_key
HAVING COUNT(*) > 1;

SELECT dedupe_key, COUNT(*) AS duplicate_count
FROM outbox_event
WHERE dedupe_key IS NOT NULL
GROUP BY dedupe_key
HAVING COUNT(*) > 1;
```

6. 4단계 검증을 통과한 행만 키를 보정한다. 비어 있는 `partition_key`는 유효한 `data.tradeUuid`로, 비어 있는 `dedupe_key`는 이벤트 명세의 생성 규칙으로 채운다. 미발행 행의 기존 키가 payload와 다르면 명세 규칙에 맞게 맞춘다. 발행 완료 행의 기존 키와 식별자는 바꾸지 않는다. 검증에 실패한 행은 값을 채우지 않는다.

```sql
UPDATE outbox_event
SET partition_key = JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.tradeUuid'))
WHERE partition_key IS NULL
  AND id NOT IN (SELECT id FROM outbox_migration_invalid);

UPDATE outbox_event
SET dedupe_key = CONCAT(
        'PAYMENT_SUCCEEDED:',
        JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.paymentUuid')))
WHERE dedupe_key IS NULL
  AND event_type = 'PAYMENT_SUCCEEDED'
  AND id NOT IN (SELECT id FROM outbox_migration_invalid);

UPDATE outbox_event
SET dedupe_key = CONCAT(
        'PAYMENT_REFUNDED:',
        JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundUuid')))
WHERE dedupe_key IS NULL
  AND event_type = 'PAYMENT_REFUNDED'
  AND id NOT IN (SELECT id FROM outbox_migration_invalid);

UPDATE outbox_event
SET partition_key = JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.tradeUuid'))
WHERE published_at IS NULL
  AND partition_key IS NOT NULL
  AND NOT (partition_key <=> JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.tradeUuid')))
  AND COALESCE(JSON_TYPE(JSON_EXTRACT(payload, '$.data.tradeUuid')), 'MISSING') = 'STRING'
  AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.tradeUuid')), '')
        REGEXP '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$';

UPDATE outbox_event
SET dedupe_key = CONCAT(
        'PAYMENT_SUCCEEDED:',
        JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.paymentUuid')))
WHERE published_at IS NULL
  AND event_type = 'PAYMENT_SUCCEEDED'
  AND dedupe_key IS NOT NULL
  AND NOT (
        dedupe_key <=> CONCAT(
            'PAYMENT_SUCCEEDED:',
            JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.paymentUuid')))
  )
  AND COALESCE(JSON_TYPE(JSON_EXTRACT(payload, '$.data.paymentUuid')), 'MISSING') = 'STRING'
  AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.paymentUuid')), '')
        REGEXP '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$';

UPDATE outbox_event
SET dedupe_key = CONCAT(
        'PAYMENT_REFUNDED:',
        JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundUuid')))
WHERE published_at IS NULL
  AND event_type = 'PAYMENT_REFUNDED'
  AND dedupe_key IS NOT NULL
  AND NOT (
        dedupe_key <=> CONCAT(
            'PAYMENT_REFUNDED:',
            JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundUuid')))
  )
  AND COALESCE(JSON_TYPE(JSON_EXTRACT(payload, '$.data.refundUuid')), 'MISSING') = 'STRING'
  AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundUuid')), '')
        REGEXP '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$';
```

키 보정 후 4단계 검증을 다시 실행한다. 이미 채워진 키와 payload의 불일치, 키 누락, UNIQUE 충돌이 남아 있으면 이후 단계로 진행하지 않는다.

```sql
SELECT dedupe_key, COUNT(*) AS duplicate_count
FROM outbox_event
WHERE dedupe_key IS NOT NULL
GROUP BY dedupe_key
HAVING COUNT(*) > 1;
```

7. 4단계 검증을 통과하고 `partition_key`, `dedupe_key`가 payload 및 명세 규칙과 일치하는 미발행 행만 `PENDING`으로 바꾼다. 검증 실패, 키 불일치, 유효하지 않은 타임스탬프가 남은 미발행 행은 `PENDING`으로 바꾸지 않는다. 발행 완료 행의 상태는 바꾸지 않는다.

```sql
UPDATE outbox_event
SET status = 'PENDING'
WHERE published_at IS NULL
  AND (status IS NULL OR status = 'PENDING')
  AND partition_key IS NOT NULL
  AND dedupe_key IS NOT NULL
  AND partition_key = JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.tradeUuid'))
  AND (
        (event_type = 'PAYMENT_SUCCEEDED'
            AND dedupe_key = CONCAT(
                'PAYMENT_SUCCEEDED:',
                JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.paymentUuid'))))
        OR (event_type = 'PAYMENT_REFUNDED'
            AND dedupe_key = CONCAT(
                'PAYMENT_REFUNDED:',
                JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundUuid'))))
  )
  AND id NOT IN (SELECT id FROM outbox_migration_invalid);
```

8. 제약조건을 적용하기 전에 4단계 검증과 5단계 UNIQUE 확인을 다시 실행한다. 아래 조회도 실행한다. 오류 행이 하나라도 있거나, 미발행 행이 `PENDING`이 아니거나, 발행 완료 행이 `PUBLISHED`가 아니면 NOT NULL, UNIQUE, CHECK를 적용하지 않는다. 최종 검증을 통과하지 못한 상태에서는 다음 단계로 진행하지 않는다.

```sql
SELECT id, event_id, event_type, aggregate_type, status, partition_key, dedupe_key, published_at
FROM outbox_event
WHERE partition_key IS NULL
   OR dedupe_key IS NULL
   OR status IS NULL
   OR retry_count IS NULL
   OR COALESCE(aggregate_type, '') <> 'PAYMENT'
   OR COALESCE(event_type, '') NOT IN ('PAYMENT_SUCCEEDED', 'PAYMENT_REFUNDED')
   OR COALESCE(status, '') NOT IN ('PENDING', 'PUBLISHING', 'PUBLISHED', 'FAILED')
   OR retry_count < 0
   OR (published_at IS NOT NULL AND COALESCE(status, '') <> 'PUBLISHED')
   OR (published_at IS NULL AND COALESCE(status, '') <> 'PENDING')
   OR NOT (partition_key <=> JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.tradeUuid')))
   OR (
        event_type = 'PAYMENT_SUCCEEDED'
        AND NOT (
            dedupe_key <=> CONCAT(
                'PAYMENT_SUCCEEDED:',
                JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.paymentUuid')))
        )
   )
   OR (
        event_type = 'PAYMENT_REFUNDED'
        AND NOT (
            dedupe_key <=> CONCAT(
                'PAYMENT_REFUNDED:',
                JSON_UNQUOTE(JSON_EXTRACT(payload, '$.data.refundUuid')))
        )
   )
   OR id IN (SELECT id FROM outbox_migration_invalid);

SELECT dedupe_key, COUNT(*) AS duplicate_count
FROM outbox_event
GROUP BY dedupe_key
HAVING COUNT(*) > 1;
```

9. 확인이 끝나면 컬럼을 현재 정의로 맞춘다. 이 단계는 검증과 보정이 끝난 뒤에만 실행한다.

```sql
ALTER TABLE outbox_event
    MODIFY COLUMN partition_key CHAR(36) NOT NULL,
    MODIFY COLUMN dedupe_key VARCHAR(120) NOT NULL,
    MODIFY COLUMN status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    MODIFY COLUMN retry_count INT NOT NULL DEFAULT 0;
```

10. 고유 키와 조회 인덱스를 추가한다. 이미 있으면 다시 만들지 않는다.

```sql
ALTER TABLE outbox_event
    ADD UNIQUE KEY uk_outbox_dedupe (dedupe_key),
    ADD KEY ix_outbox_claim (status, next_retry_at, claimed_until, id),
    ADD KEY ix_outbox_partition_order (partition_key, id, status);
```

11. CHECK 제약조건을 추가한다. 검증과 보정이 끝난 뒤에만 적용한다. 기존 행이 조건을 만족하지 않으면 이 단계에서 실패하므로, 실패한 제약은 데이터를 고친 뒤 다시 적용한다.

```sql
ALTER TABLE outbox_event
    ADD CONSTRAINT ck_outbox_status
        CHECK (status IN ('PENDING', 'PUBLISHING', 'PUBLISHED', 'FAILED')),
    ADD CONSTRAINT ck_outbox_retry_count
        CHECK (retry_count >= 0),
    ADD CONSTRAINT ck_outbox_aggregate_type
        CHECK (aggregate_type = 'PAYMENT'),
    ADD CONSTRAINT ck_outbox_event_type
        CHECK (event_type IN ('PAYMENT_SUCCEEDED', 'PAYMENT_REFUNDED')),
    ADD CONSTRAINT ck_outbox_published_consistency
        CHECK (
            (status = 'PUBLISHED' AND published_at IS NOT NULL
                AND claim_token IS NULL AND claimed_by IS NULL AND claimed_until IS NULL)
            OR
            (status = 'PUBLISHING' AND published_at IS NULL
                AND claim_token IS NOT NULL AND claimed_by IS NOT NULL AND claimed_until IS NOT NULL)
            OR
            (status IN ('PENDING', 'FAILED') AND published_at IS NULL
                AND claim_token IS NULL AND claimed_by IS NULL AND claimed_until IS NULL)
        );
```

12. 현재 선점 조회에 쓰지 않는 기존 인덱스가 있으면 제거한다.

```sql
ALTER TABLE outbox_event
    DROP INDEX ix_outbox_unpublished;
```

13. `SHOW CREATE TABLE outbox_event` 결과가 현재 CREATE 정의와 같은지 확인한다. 테이블 주석은 필요하면 맞춘다.

```sql
ALTER TABLE outbox_event
    COMMENT = '결제 성공, 환불 완료 아웃박스';
```

### payment_test

`payment_test`는 `ddl-auto: update`를 사용한다. Entity에 매핑된 누락 컬럼은 Hibernate가 추가할 수 있다.

다음은 `update`만으로 보장되지 않으므로 테스트 정확성을 위해 SQL로 유지한다.

- `payment.active_trade_uuid` generated column과 `uk_payment_active_trade`
- CHECK 제약조건
- Entity에 선언되지 않은 조회 인덱스 `ix_outbox_claim`, `ix_outbox_partition_order`

`processed_event`는 결제 이벤트 발행 테스트에 필요하지 않다.

구버전 `outbox_event`가 있고 보존할 데이터가 없으면, 조회 결과를 확인한 뒤에만 테이블을 다시 만든다. 데이터가 있으면 DROP하지 않는다.

### 환불 사후 실패와 후속 정책

환불 성공 시 `PAYMENT_REFUNDED`를 기록한다. 이후 Stripe가 사후 실패를 확정하면 Payment는 `SUCCEEDED`로 복구되지만, 보정 이벤트는 아직 없다.

- 구매 서비스가 이미 환불 완료로 반영했다면 결제 상태와 어긋날 수 있다.
- 사후 실패 후 재환불이 성공하면 `dedupe_key`는 새 `refundUuid` 기준이라 새 이벤트를 만들 수 있다. 이전 `PAYMENT_REFUNDED`를 되돌리는 이벤트는 없다.
- 이 계약은 구매·배송 서비스와 협의한 뒤 별도 작업으로 정한다.

## 로컬 확인 순서

1. MySQL 버전과 `payment`, `payment_test` 스키마를 맞춘다.
2. `.env`에 확인된 Local Broker 주소를 `KAFKA_BOOTSTRAP_SERVERS`로 넣는다.
3. Topic `payment.events`를 준비한다.
4. Config Server, Eureka, MySQL, Kafka를 기동한 뒤 결제 서비스를 실행한다.
5. Checkout 결제 승인 후 `outbox_event`에 `PAYMENT_SUCCEEDED`가 생기는지 확인한다.
6. Scheduler 발행 후 상태가 `PUBLISHED`인지, Consumer가 `tradeUuid` key로 수신하는지 확인한다.
7. 환불 API 즉시 성공과 환불 웹훅 성공 각각에서 `PAYMENT_REFUNDED`가 한 번만 생기는지 확인한다.
8. Broker를 중지한 뒤 이벤트가 `PENDING`으로 재시도되고, 결제 상태는 유지되는지 확인한다.

## 운영 공개 전 남은 사항

다음 정책은 구현하지 않았다. 운영 공개 전에 결정한다.

- `CANCELED` 거래에서 결제가 성공한 경우의 처리
- 환불 완료 이후 거래 phase 변경
- 환불 완료 시각의 별도 저장
- 환불 성공 이후 실패 정정 보정 이벤트
- Consumer 상태 충돌 및 실패 이벤트 처리

구매 서비스 Consumer와 구매 DB 스키마는 구매 서비스 담당 범위다.
