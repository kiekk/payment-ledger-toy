-- 벤더의 차단과 복귀 기록. 건강 판정 자체는 서버의 메모리에 있고, 여기에는 상태가 바뀐 순간만 남긴다.
-- 전환 횟수를 세는 원본이다.
CREATE TABLE vendor_health_event (
    id         BIGSERIAL PRIMARY KEY,
    pg_vendor  VARCHAR(16)  NOT NULL,
    -- 판정한 서버. 판정은 서버마다 따로 한다.
    instance   VARCHAR(64)  NOT NULL,
    from_state VARCHAR(16)  NOT NULL,
    to_state   VARCHAR(16)  NOT NULL,
    reason     VARCHAR(200) NOT NULL,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ck_vendor_health_event_state
        CHECK (from_state IN ('CLOSED', 'OPEN', 'HALF_OPEN') AND to_state IN ('CLOSED', 'OPEN', 'HALF_OPEN'))
);

CREATE INDEX ix_vendor_health_event_vendor ON vendor_health_event (pg_vendor, created_at);
