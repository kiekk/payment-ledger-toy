CREATE TABLE payment (
    id                 BIGSERIAL PRIMARY KEY,
    member_id          BIGINT      NOT NULL,
    idempotency_key    VARCHAR(64) NOT NULL,
    order_id           VARCHAR(64) NOT NULL,
    point_amount       BIGINT      NOT NULL DEFAULT 0,
    card_amount        BIGINT      NOT NULL DEFAULT 0,
    status             VARCHAR(20) NOT NULL,
    -- 만들 때 정하고 바뀌지 않는다. 조회·취소·대사는 이 벤더로만 간다.
    pg_vendor          VARCHAR(16) NOT NULL,
    pg_transaction_key VARCHAR(64),
    failure_reason     VARCHAR(64),
    requested_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    status_changed_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- 멱등 키는 회원별로 본다 (V5)
    CONSTRAINT uk_payment_idempotency_key UNIQUE (member_id, idempotency_key),
    CONSTRAINT ck_payment_point_amount CHECK (point_amount >= 0),
    CONSTRAINT ck_payment_card_amount CHECK (card_amount >= 0),
    CONSTRAINT ck_payment_amount_positive CHECK (point_amount + card_amount > 0),
    CONSTRAINT ck_payment_status
        CHECK (status IN ('REQUESTED', 'UNKNOWN', 'APPROVED', 'FAILED', 'CANCEL_REQUESTED', 'CANCELED'))
);

-- 주문 하나에 진행 중이거나 승인된 결제는 최대 1건이다 (V3).
-- 끝난 결제(FAILED, CANCELED)는 빠지므로, 실패한 주문은 다시 결제할 수 있다.
CREATE UNIQUE INDEX uk_payment_live_order ON payment (order_id)
    WHERE status IN ('REQUESTED', 'UNKNOWN', 'APPROVED', 'CANCEL_REQUESTED');

-- 복구 워커가 확인할 결제를 찾는다.
CREATE INDEX ix_payment_unsettled ON payment (requested_at)
    WHERE status IN ('REQUESTED', 'UNKNOWN');

-- PG 호출 한 번마다 한 줄. 추가만 한다.
CREATE TABLE payment_attempt (
    id         BIGSERIAL PRIMARY KEY,
    payment_id BIGINT      NOT NULL REFERENCES payment (id),
    pg_vendor  VARCHAR(16) NOT NULL,
    operation  VARCHAR(16) NOT NULL,
    caller     VARCHAR(16) NOT NULL,
    result     VARCHAR(16) NOT NULL,
    elapsed_ms INTEGER     NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_payment_attempt_operation CHECK (operation IN ('APPROVE', 'CANCEL', 'QUERY')),
    CONSTRAINT ck_payment_attempt_caller
        CHECK (caller IN ('REQUEST', 'CALLBACK', 'RECOVERY', 'SIDE_EFFECT', 'RECONCILIATION')),
    CONSTRAINT ck_payment_attempt_result
        CHECK (result IN ('APPROVED', 'DECLINED', 'CANCELED', 'NOT_FOUND', 'UNKNOWN'))
);

CREATE INDEX ix_payment_attempt_payment ON payment_attempt (payment_id);
