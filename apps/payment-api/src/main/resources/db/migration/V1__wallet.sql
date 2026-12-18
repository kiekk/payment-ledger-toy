CREATE TABLE wallet (
    id         BIGSERIAL PRIMARY KEY,
    member_id  BIGINT      NOT NULL,
    balance    BIGINT      NOT NULL DEFAULT 0,
    held       BIGINT      NOT NULL DEFAULT 0,
    version    BIGINT      NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uk_wallet_member UNIQUE (member_id),
    CONSTRAINT ck_wallet_balance_non_negative CHECK (balance >= 0),
    CONSTRAINT ck_wallet_held_non_negative CHECK (held >= 0)
);

-- 추가만 한다. UPDATE, DELETE 를 하지 않는다.
CREATE TABLE wallet_ledger (
    id            BIGSERIAL PRIMARY KEY,
    wallet_id     BIGINT      NOT NULL REFERENCES wallet (id),
    entry_type    VARCHAR(16) NOT NULL,
    balance_delta BIGINT      NOT NULL,
    held_delta    BIGINT      NOT NULL,
    ref_type      VARCHAR(16) NOT NULL,
    ref_id        VARCHAR(64) NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_wallet_ledger_entry_type
        CHECK (entry_type IN ('CHARGE', 'HOLD', 'CAPTURE', 'RELEASE', 'REFUND')),
    CONSTRAINT ck_wallet_ledger_ref_type
        CHECK (ref_type IN ('PAYMENT', 'CHARGE_KEY')),
    -- 같은 참조로 같은 종류의 변동이 두 번 기록되지 않는다.
    CONSTRAINT uk_wallet_ledger_ref UNIQUE (wallet_id, entry_type, ref_type, ref_id)
);

CREATE INDEX ix_wallet_ledger_wallet_created ON wallet_ledger (wallet_id, created_at);
