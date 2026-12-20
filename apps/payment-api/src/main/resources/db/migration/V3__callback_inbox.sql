-- 받은 콜백의 원문이자 처리 대기열.
-- payment 에 외래 키를 걸지 않는다. 모르는 거래의 콜백도 저장은 해야 한다.
CREATE TABLE pg_callback_inbox (
    id                 BIGSERIAL PRIMARY KEY,
    pg_vendor          VARCHAR(16) NOT NULL,
    pg_event_id        VARCHAR(64) NOT NULL,
    pg_transaction_key VARCHAR(64),
    payload            TEXT        NOT NULL,
    status             VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    -- 선점한 워커가 적는다. 완료 표시는 이 값이 일치할 때만 된다.
    claim_token        UUID,
    claimed_by         VARCHAR(64),
    claimed_at         TIMESTAMPTZ,
    -- 이 시각이 지나면 다른 워커가 다시 선점할 수 있다.
    locked_until       TIMESTAMPTZ,
    next_attempt_at    TIMESTAMPTZ,
    attempt            INTEGER     NOT NULL DEFAULT 0,
    last_error         VARCHAR(200),
    received_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    processed_at       TIMESTAMPTZ,
    -- 같은 콜백이 여러 번 와도 한 행만 남는다. 이벤트 ID 체계는 벤더마다 다르다.
    CONSTRAINT uk_pg_callback_inbox_event UNIQUE (pg_vendor, pg_event_id),
    CONSTRAINT ck_pg_callback_inbox_status
        CHECK (status IN ('PENDING', 'PROCESSING', 'RETRY', 'DONE', 'FAILED', 'DEAD'))
);

-- 선점 후보 찾기. 끝난 행이 대부분이라 작게 유지된다.
CREATE INDEX ix_pg_callback_inbox_claimable ON pg_callback_inbox (received_at)
    WHERE status IN ('PENDING', 'RETRY', 'PROCESSING');
