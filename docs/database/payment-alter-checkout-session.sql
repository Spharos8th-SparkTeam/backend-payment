-- 기존 payment DB에 Checkout Session 식별자 및 활성 거래 UNIQUE를 추가한다.
-- Local / Dev / Prod 실제 적용은 사용자가 수행한다. AI/배포 스크립트가 자동 실행하지 않는다.

-- 1) Checkout Session ID
ALTER TABLE payment
    ADD COLUMN provider_session_id VARCHAR(255) NULL AFTER provider_name;

ALTER TABLE payment
    ADD CONSTRAINT uk_payment_provider_session
        UNIQUE (provider_name, provider_session_id);

-- 2) 동시 결제 방지용 생성 컬럼 (READY/PROCESSING/SUCCEEDED/REFUNDED 일 때만 trade_uuid 유지)
-- 이미 active_trade_uuid 가 있으면 이 구간은 건너뛴다.
ALTER TABLE payment
    ADD COLUMN active_trade_uuid CHAR(36)
    GENERATED ALWAYS AS (
        CASE
            WHEN status IN ('READY', 'PROCESSING', 'SUCCEEDED', 'REFUNDED')
            THEN trade_uuid
            ELSE NULL
        END
    ) STORED;

ALTER TABLE payment
    ADD CONSTRAINT uk_payment_active_trade
        UNIQUE (active_trade_uuid);
