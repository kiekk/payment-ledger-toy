-- 지갑 간 송금. 한 행이 송금 한 건이고, 원장의 나간 줄과 들어온 줄이 이 행의 id 를 참조한다.
CREATE TABLE wallet_transfer (
    id              BIGSERIAL PRIMARY KEY,
    from_wallet_id  BIGINT      NOT NULL REFERENCES wallet (id),
    to_wallet_id    BIGINT      NOT NULL REFERENCES wallet (id),
    amount          BIGINT      NOT NULL,
    idempotency_key VARCHAR(64) NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- 멱등 키는 보내는 지갑별로 본다.
    CONSTRAINT uk_wallet_transfer_idempotency_key UNIQUE (from_wallet_id, idempotency_key),
    CONSTRAINT ck_wallet_transfer_amount_positive CHECK (amount > 0),
    CONSTRAINT ck_wallet_transfer_not_self CHECK (from_wallet_id <> to_wallet_id)
);

ALTER TABLE wallet_ledger DROP CONSTRAINT ck_wallet_ledger_entry_type;
ALTER TABLE wallet_ledger ADD CONSTRAINT ck_wallet_ledger_entry_type
    CHECK (entry_type IN ('CHARGE', 'HOLD', 'CAPTURE', 'RELEASE', 'REFUND', 'TRANSFER_OUT', 'TRANSFER_IN'));

ALTER TABLE wallet_ledger DROP CONSTRAINT ck_wallet_ledger_ref_type;
ALTER TABLE wallet_ledger ADD CONSTRAINT ck_wallet_ledger_ref_type
    CHECK (ref_type IN ('PAYMENT', 'CHARGE_KEY', 'TRANSFER'));
