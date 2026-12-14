
CREATE TABLE `payment` (
    `id` BIGINT NOT NULL AUTO_INCREMENT,
    `payment_uuid` CHAR(36) NOT NULL UNIQUE,
    `trade_uuid` CHAR(36) NOT NULL,
    `buyer_uuid` CHAR(36) NOT NULL,
    `product_uuid` CHAR(36) NOT NULL,
    `amount` DECIMAL(12,2) NOT NULL,
    `currency_code` CHAR(3) NOT NULL DEFAULT 'USD',
    `method_code` VARCHAR(20) NOT NULL,
    `status` VARCHAR(20) NOT NULL DEFAULT 'READY',
    `active_trade_uuid` CHAR(36)
    GENERATED ALWAYS AS (
        CASE
            WHEN status IN ('READY', 'PROCESSING', 'SUCCEEDED', 'REFUNDED')
            THEN trade_uuid
            ELSE NULL
        END
    ) STORED,
    `provider_name` VARCHAR(20) NOT NULL DEFAULT 'STRIPE',
    `provider_session_id` VARCHAR(255) NULL,
    `provider_intent_id` VARCHAR(255) NULL,
    `provider_charge_id` VARCHAR(255) NULL,
    `product_name_snapshot` VARCHAR(100) NOT NULL,
    `terms_code` VARCHAR(40) NOT NULL,
    `terms_version` VARCHAR(40) NOT NULL,
    `terms_agreed_at` DATETIME(6) NOT NULL,
    `idempotency_key` VARCHAR(120) NOT NULL UNIQUE,
    `approved_at` DATETIME(6) NULL,
    `failed_at` DATETIME(6) NULL,
    `canceled_at` DATETIME(6) NULL,
    `failure_code` VARCHAR(100) NULL,
    `failure_reason` VARCHAR(500) NULL,
    `version` BIGINT NOT NULL DEFAULT 0,
    `created_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    `updated_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),

    PRIMARY KEY (id),

    CONSTRAINT uk_payment_active_trade
        UNIQUE (active_trade_uuid),

    CONSTRAINT uk_payment_provider_session
        UNIQUE (provider_name, provider_session_id),

    CONSTRAINT uk_payment_provider_intent
        UNIQUE (provider_name, provider_intent_id),

    CONSTRAINT ck_payment_amount CHECK (amount > 0 AND amount <= 1000000.00),
    CONSTRAINT ck_payment_currency CHECK (currency_code = 'USD'),
    CONSTRAINT ck_payment_method CHECK (method_code IN ('CARD', 'MOBILE', 'PAYPAL', 'APPLE_PAY', 'GOOGLE_PAY')),
    CONSTRAINT ck_payment_status CHECK (status IN ('READY', 'PROCESSING', 'SUCCEEDED', 'FAILED', 'CANCELED', 'REFUNDED')),

    INDEX idx_payment_trade_uuid (trade_uuid),
    INDEX idx_payment_buyer_created_at (buyer_uuid, created_at),
    INDEX idx_payment_product_uuid (product_uuid)
) COMMENT='결제 시도 원장. 재시도는 새 행과 새 멱등 키로 남긴다';

-- PG 웹훅 수신 및 처리 관리
CREATE TABLE `payment_webhook` (
    `provider_event_id` VARCHAR(255) NOT NULL,
    `payment_uuid` CHAR(36) NULL,
    `event_type` VARCHAR(100) NOT NULL,
    `status` VARCHAR(20) NOT NULL DEFAULT 'RECEIVED',
    `error_message` VARCHAR(500) NULL,
    `received_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    `processed_at` DATETIME(6) NULL,

    PRIMARY KEY (provider_event_id),

    CONSTRAINT ck_payment_webhook_status CHECK (status IN ('RECEIVED', 'PROCESSED', 'FAILED')),

    INDEX idx_webhook_payment_uuid (payment_uuid)
) COMMENT='PG 웹훅 수신 멱등 키. 본문 원문은 결제 서비스 로그에 두고 여기에는 처리 여부만 둔다';

-- 결제와 환불의 생명주기 분리
CREATE TABLE `payment_refund` (
    `id` BIGINT NOT NULL AUTO_INCREMENT,
    `refund_uuid` CHAR(36) NOT NULL UNIQUE,
    `payment_uuid` CHAR(36) NOT NULL,
    `amount` DECIMAL(12,2) NOT NULL,
    `currency_code` CHAR(3) NOT NULL DEFAULT 'USD',
    `status` VARCHAR(20) NOT NULL DEFAULT 'READY',
    `reason` VARCHAR(500) NOT NULL,
    `provider_refund_id` VARCHAR(255) NULL UNIQUE,
    `idempotency_key` VARCHAR(120) NOT NULL UNIQUE,
    `failure_reason` VARCHAR(500) NULL,
    `completed_at` DATETIME(6) NULL,
    `created_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    `updated_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),

    PRIMARY KEY (id),

    CONSTRAINT chk_payment_refund_amount
        CHECK (amount > 0 AND amount <= 1000000.00),
    CONSTRAINT ck_payment_refund_status CHECK (status IN ('READY', 'PROCESSING', 'SUCCEEDED', 'FAILED')),

    INDEX idx_refund_payment_uuid (payment_uuid)
);

-- 결제 상태 변경 이력.
CREATE TABLE `payment_status_log` (
    `id` BIGINT NOT NULL AUTO_INCREMENT,
    `payment_uuid` CHAR(36) NOT NULL,
    `previous_status` VARCHAR(20) NULL,
    `current_status` VARCHAR(20) NOT NULL,
    `change_source` VARCHAR(30) NOT NULL,
    `reason` VARCHAR(500) NULL,
    `created_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),

    PRIMARY KEY (id),

    CONSTRAINT ck_payment_status_log_previous_status
        CHECK (previous_status IN ('READY', 'PROCESSING', 'SUCCEEDED', 'FAILED', 'CANCELED', 'REFUNDED')),

    CONSTRAINT ck_payment_status_log_current_status
        CHECK (current_status IN ('READY', 'PROCESSING', 'SUCCEEDED', 'FAILED', 'CANCELED', 'REFUNDED')),

    CONSTRAINT ck_payment_status_log_change_source
        CHECK (change_source IN ('USER', 'SYSTEM', 'WEBHOOK', 'ADMIN', 'BATCH')),

    INDEX idx_payment_status_log_uuid_created_at (payment_uuid, created_at)
) COMMENT='결제 상태 변경 이력';

-- 다른 서비스로 전달할 이벤트 관리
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

-- 다른 서비스에서 수신한 이벤트의 중복 처리 방지
CREATE TABLE processed_event (
    `event_id` CHAR(36) NOT NULL,
    `event_type` VARCHAR(80) NOT NULL,
    `source_service` VARCHAR(40) NOT NULL,
    `processed_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),

    PRIMARY KEY (event_id)
) COMMENT='거래 취소에 따른 결제 취소 이벤트의 멱등 키';
