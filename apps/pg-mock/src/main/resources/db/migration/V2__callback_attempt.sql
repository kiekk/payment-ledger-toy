-- 콜백 재전송: 같은 콜백을 몇 번째로 보낸 것인지 남긴다. 1 이 첫 전송이다.
ALTER TABLE pg_callback_log ADD COLUMN attempt_no INTEGER NOT NULL DEFAULT 1;
