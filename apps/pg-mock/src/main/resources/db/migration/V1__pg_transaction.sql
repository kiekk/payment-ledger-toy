-- PG 의 내부 장부. 이 벤더가 실제로 승인·거절·취소한 내용이다.
CREATE TABLE pg_transaction (
    id                     BIGSERIAL PRIMARY KEY,
    transaction_key        VARCHAR(64)  NOT NULL,
    merchant_payment_id    VARCHAR(64)  NOT NULL,
    merchant_order_id      VARCHAR(64)  NOT NULL,
    amount                 BIGINT       NOT NULL,
    status                 VARCHAR(16)  NOT NULL,
    decline_reason         VARCHAR(32),
    idempotency_key        VARCHAR(128),
    idempotency_expires_at TIMESTAMPTZ,
    callback_url           VARCHAR(512),
    approved_at            TIMESTAMPTZ,
    canceled_at            TIMESTAMPTZ,
    created_at             TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uk_pg_transaction_key UNIQUE (transaction_key),
    -- 만료된 키는 NULL 로 비운다. NULL 은 여러 행에 있을 수 있다.
    CONSTRAINT uk_pg_transaction_idempotency_key UNIQUE (idempotency_key),
    CONSTRAINT ck_pg_transaction_amount CHECK (amount > 0),
    CONSTRAINT ck_pg_transaction_status CHECK (status IN ('APPROVED', 'DECLINED', 'CANCELED'))
);

CREATE INDEX ix_pg_transaction_merchant_payment ON pg_transaction (merchant_payment_id);
CREATE INDEX ix_pg_transaction_approved_at ON pg_transaction (approved_at);
CREATE INDEX ix_pg_transaction_canceled_at ON pg_transaction (canceled_at);

-- 콜백을 보냈는지(또는 일부러 보내지 않았는지)의 기록
CREATE TABLE pg_callback_log (
    id             BIGSERIAL PRIMARY KEY,
    transaction_id BIGINT      NOT NULL REFERENCES pg_transaction (id),
    event_id       VARCHAR(64) NOT NULL,
    event_type     VARCHAR(16) NOT NULL,
    copy_no        INTEGER     NOT NULL,
    delivery       VARCHAR(16) NOT NULL,
    scheduled_at   TIMESTAMPTZ NOT NULL,
    sent_at        TIMESTAMPTZ,
    CONSTRAINT ck_pg_callback_log_event_type CHECK (event_type IN ('APPROVED', 'DECLINED', 'CANCELED')),
    CONSTRAINT ck_pg_callback_log_delivery CHECK (delivery IN ('SENT', 'DROPPED', 'FAILED'))
);

CREATE INDEX ix_pg_callback_log_transaction ON pg_callback_log (transaction_id);
