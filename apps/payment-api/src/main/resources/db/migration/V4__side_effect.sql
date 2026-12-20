-- 커밋된 뒤에 실행할 외부 호출(아웃박스). 결제 상태를 바꾸는 트랜잭션에서 함께 기록한다.
-- 선점 규칙은 pg_callback_inbox 와 같다.
CREATE TABLE side_effect (
    id              BIGSERIAL PRIMARY KEY,
    effect_type     VARCHAR(16) NOT NULL,
    payment_id      BIGINT      NOT NULL REFERENCES payment (id),
    status          VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    claim_token     UUID,
    claimed_by      VARCHAR(64),
    claimed_at      TIMESTAMPTZ,
    locked_until    TIMESTAMPTZ,
    next_attempt_at TIMESTAMPTZ,
    attempt         INTEGER     NOT NULL DEFAULT 0,
    last_error      VARCHAR(200),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    processed_at    TIMESTAMPTZ,
    -- 한 결제에 같은 종류의 부수효과는 하나다. 환불을 여러 번 요청해도 PG 취소는 한 번 기록된다.
    CONSTRAINT uk_side_effect_payment UNIQUE (effect_type, payment_id),
    CONSTRAINT ck_side_effect_type CHECK (effect_type IN ('PG_CANCEL')),
    CONSTRAINT ck_side_effect_status
        CHECK (status IN ('PENDING', 'PROCESSING', 'RETRY', 'DONE', 'FAILED', 'DEAD'))
);

CREATE INDEX ix_side_effect_claimable ON side_effect (created_at)
    WHERE status IN ('PENDING', 'RETRY', 'PROCESSING');
