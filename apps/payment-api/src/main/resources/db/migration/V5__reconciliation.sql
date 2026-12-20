-- 한 번에 한 서버에서만 돌아야 하는 작업의 잠금. 이름마다 한 행이다.
-- locked_until 이 지난 행만 다른 서버가 가져갈 수 있다. 서버가 죽어도 그 시각 뒤에는 풀린다.
CREATE TABLE job_lock (
    name         VARCHAR(64) PRIMARY KEY,
    locked_until TIMESTAMPTZ NOT NULL,
    locked_at    TIMESTAMPTZ NOT NULL,
    locked_by    VARCHAR(64) NOT NULL
);

-- 대사 실행 기록. 벤더와 날짜마다 한 행이고, 다시 돌리면 같은 행을 갱신한다.
CREATE TABLE reconciliation_run (
    id             BIGSERIAL PRIMARY KEY,
    pg_vendor      VARCHAR(16) NOT NULL,
    target_date    DATE        NOT NULL,
    started_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- 끝까지 돌지 못했으면 null 이다.
    finished_at    TIMESTAMPTZ,
    compared_count INTEGER     NOT NULL DEFAULT 0,
    diff_count     INTEGER     NOT NULL DEFAULT 0,
    CONSTRAINT uk_reconciliation_run UNIQUE (pg_vendor, target_date)
);

CREATE TABLE reconciliation_diff (
    id                 BIGSERIAL PRIMARY KEY,
    run_id             BIGINT       NOT NULL REFERENCES reconciliation_run (id),
    -- PG 에만 있는 건은 null 이다.
    payment_id         BIGINT REFERENCES payment (id),
    pg_transaction_key VARCHAR(64),
    kind               VARCHAR(20)  NOT NULL,
    -- 차이의 대상. 'payment:12' 또는 'tx:A-...'. 다시 돌려도 같은 차이가 두 번 남지 않게 한다.
    subject            VARCHAR(80)  NOT NULL,
    internal_value     VARCHAR(64),
    pg_value           VARCHAR(64),
    handling           VARCHAR(16)  NOT NULL,
    note               VARCHAR(200),
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uk_reconciliation_diff UNIQUE (run_id, kind, subject),
    CONSTRAINT ck_reconciliation_diff_kind
        CHECK (kind IN ('ONLY_IN_PG', 'ONLY_INTERNAL', 'STATUS_MISMATCH', 'AMOUNT_MISMATCH')),
    CONSTRAINT ck_reconciliation_diff_handling
        CHECK (handling IN ('AUTO_FIXED', 'NEEDS_REVIEW', 'RESOLVED'))
);

CREATE INDEX ix_reconciliation_diff_review ON reconciliation_diff (run_id) WHERE handling = 'NEEDS_REVIEW';
