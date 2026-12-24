# ERD

> 상태: 설계 단계. 금액은 원 단위 정수(`bigint`)다. 시각은 전부 `timestamptz`이고 DB의 `now()`로 채운다.

## 목차

1. payment DB
2. 테이블 설명과 제약
3. 인덱스
4. pgmock DB (벤더마다 하나)
5. 불변식과 제약의 대응

---

## 1. payment DB

```mermaid
erDiagram
    wallet ||--o{ wallet_ledger : "변동 기록"
    wallet ||--o{ wallet_transfer : "보낸 송금, 받은 송금"
    payment ||--o{ payment_attempt : "PG 호출 기록"
    payment ||--o{ side_effect : "커밋 뒤 실행할 외부 호출"
    payment ||--o{ reconciliation_diff : "대사 차이"
    reconciliation_run ||--o{ reconciliation_diff : "실행별 차이"

    wallet {
        bigint id PK
        bigint member_id UK
        bigint balance "CHECK >= 0"
        bigint held "CHECK >= 0"
        bigint version "낙관적 락 구현에서만 사용"
        timestamptz created_at
        timestamptz updated_at
    }

    wallet_ledger {
        bigint id PK
        bigint wallet_id FK
        varchar entry_type "CHARGE, HOLD, CAPTURE, RELEASE, REFUND, TRANSFER_OUT, TRANSFER_IN"
        bigint balance_delta
        bigint held_delta
        varchar ref_type "PAYMENT, CHARGE_KEY, TRANSFER"
        varchar ref_id
        timestamptz created_at
    }

    wallet_transfer {
        bigint id PK
        bigint from_wallet_id FK
        bigint to_wallet_id FK "CHECK from 과 다름"
        bigint amount "CHECK > 0"
        varchar idempotency_key "from_wallet_id 와 묶어 유니크"
        timestamptz created_at
    }

    payment {
        bigint id PK
        varchar idempotency_key "member_id 와 묶어 유니크"
        varchar order_id
        bigint member_id
        bigint point_amount "CHECK >= 0"
        bigint card_amount "CHECK >= 0"
        varchar status "REQUESTED, UNKNOWN, APPROVED, FAILED, CANCEL_REQUESTED, CANCELED"
        varchar pg_vendor "A 또는 B, 만들 때 정하고 바뀌지 않는다"
        varchar pg_transaction_key
        varchar failure_reason
        timestamptz requested_at
        timestamptz status_changed_at
    }

    payment_attempt {
        bigint id PK
        bigint payment_id FK
        varchar pg_vendor
        varchar operation "APPROVE, CANCEL, QUERY"
        varchar caller "REQUEST, CALLBACK, RECOVERY, SIDE_EFFECT, RECONCILIATION"
        varchar result "APPROVED, DECLINED, CANCELED, NOT_FOUND, UNKNOWN"
        integer elapsed_ms
        timestamptz created_at
    }

    pg_callback_inbox {
        bigint id PK
        varchar pg_vendor "pg_event_id 와 묶어 유니크"
        varchar pg_event_id
        varchar pg_transaction_key
        text payload
        varchar status "PENDING, PROCESSING, RETRY, DONE, FAILED, DEAD"
        uuid claim_token
        varchar claimed_by
        timestamptz claimed_at
        timestamptz locked_until
        timestamptz next_attempt_at
        integer attempt
        varchar last_error
        timestamptz received_at
        timestamptz processed_at
    }

    side_effect {
        bigint id PK
        varchar effect_type "PG_CANCEL"
        bigint payment_id FK
        varchar status "PENDING, PROCESSING, RETRY, DONE, FAILED, DEAD"
        uuid claim_token
        varchar claimed_by
        timestamptz claimed_at
        timestamptz locked_until
        timestamptz next_attempt_at
        integer attempt
        varchar last_error
        timestamptz created_at
        timestamptz processed_at
    }

    reconciliation_run {
        bigint id PK
        varchar pg_vendor "target_date 와 묶어 유니크"
        date target_date
        timestamptz started_at
        timestamptz finished_at
        integer compared_count
        integer diff_count
    }

    reconciliation_diff {
        bigint id PK
        bigint run_id FK
        bigint payment_id FK "PG 에만 있으면 null"
        varchar pg_transaction_key
        varchar kind "ONLY_IN_PG, ONLY_INTERNAL, STATUS_MISMATCH, AMOUNT_MISMATCH"
        varchar subject "payment:ID 또는 tx:거래 키. run_id, kind 와 묶어 유니크"
        varchar internal_value
        varchar pg_value
        varchar handling "AUTO_FIXED, NEEDS_REVIEW, RESOLVED"
        varchar note
        timestamptz created_at
    }

    job_lock {
        varchar name PK
        timestamptz locked_until
        timestamptz locked_at
        varchar locked_by "얻을 때마다 새로 만든 토큰"
    }

    vendor_health_event {
        bigint id PK
        varchar pg_vendor
        varchar instance
        varchar from_state "CLOSED, OPEN, HALF_OPEN"
        varchar to_state
        varchar reason
        timestamptz created_at
    }
```

- `pg_callback_inbox`는 `payment`에 외래 키를 걸지 않는다. 결제 행보다 콜백이 먼저 도착할 수 있고, 모르는 거래의 콜백도 저장은 해야 한다.
- `job_lock`은 대사 작업의 단일 실행 잠금용이다. ShedLock 라이브러리 대신 같은 원리를 한 문장으로 직접 구현했다.
- `vendor_health_event`는 차단과 복귀의 기록이다. 건강 상태 자체는 서버 메모리에 있고, 이 테이블은 전환 횟수를 세는 측정용이다.

---

## 2. 테이블 설명과 제약

| 테이블 | 역할 | 제약 |
|---|---|---|
| `wallet` | 회원의 현재 잔액과 보류 금액 | `member_id` 유니크. `balance >= 0`, `held >= 0` CHECK |
| `wallet_ledger` | 지갑 변동의 추가 전용 기록 | (`wallet_id`, `entry_type`, `ref_type`, `ref_id`) 유니크. UPDATE·DELETE를 하지 않는다 |
| `wallet_transfer` | 지갑 간 송금 한 건. 원장의 나간 줄과 들어온 줄이 이 행의 `id` 를 `ref_id` 로 가진다 | (`from_wallet_id`, `idempotency_key`) 유니크. `amount > 0`, 두 지갑이 다름 CHECK. 실패한 송금은 남지 않는다 |
| `payment` | 결제 한 건과 그 상태 | (`member_id`, `idempotency_key`) 유니크. `point_amount + card_amount > 0` CHECK. 주문당 살아 있는 결제 1건(3장의 부분 유니크 인덱스) |
| `payment_attempt` | PG 호출 한 번이 한 줄 | 측정의 원본. 결제 상태에 영향을 주지 않는다 |
| `pg_callback_inbox` | 받은 콜백의 원문이자 처리 대기열 | (`pg_vendor`, `pg_event_id`) 유니크. 벤더마다 이벤트 ID 체계가 다르다 |
| `side_effect` | 커밋 뒤에 실행할 외부 호출 | (`effect_type`, `payment_id`) 유니크 |
| `reconciliation_run` | 대사 실행 기록. 벤더별로 돈다 | |
| `vendor_health_event` | 벤더 차단·복귀 기록 | 측정용. 결제 상태에 영향을 주지 않는다 |
| `reconciliation_diff` | 대사에서 찾은 차이 | (`run_id`, `pg_transaction_key`, `kind`) 유니크 |

**원장 한 줄의 규칙** (`entry_type`별)

| entry_type | balance_delta | held_delta | ref_type |
|---|---|---|---|
| CHARGE | +a | 0 | CHARGE_KEY (충전 요청의 멱등 키) |
| HOLD | -a | +a | PAYMENT |
| CAPTURE | 0 | -a | PAYMENT |
| RELEASE | +a | -a | PAYMENT |
| REFUND | +a | 0 | PAYMENT |

- 결제 하나는 HOLD를 한 줄 갖고, 그 뒤 CAPTURE와 RELEASE 가운데 하나만 갖는다. CAPTURE가 있는 결제만 REFUND를 가질 수 있다.
- 유니크 제약이 "같은 결제로 같은 종류의 변동이 두 번 기록되지 않는다"를 지킨다. CAPTURE와 RELEASE가 함께 생기지 않는 것은 결제 상태의 조건부 전이가 지킨다.

---

## 3. 인덱스

| 테이블 | 인덱스 | 목적 |
|---|---|---|
| `payment` | 유니크 (`order_id`) WHERE `status IN ('REQUESTED','UNKNOWN','APPROVED','CANCEL_REQUESTED')` | 주문당 진행 중이거나 승인된 결제 1건 (V3) |
| `payment` | (`status`, `status_changed_at`) WHERE `status IN ('REQUESTED','UNKNOWN','CANCEL_REQUESTED')` | 복구 워커의 조회, V7 검사 |
| `payment` | (`pg_vendor`, `pg_transaction_key`) | 콜백과 대사에서 결제 찾기 |
| `payment` | (`member_id`, `status`) | V8 검사 |
| `wallet_ledger` | (`wallet_id`, `created_at`) | 지갑별 이력, V1 검사 |
| `pg_callback_inbox` | (`received_at`) WHERE `status IN ('PENDING','RETRY','PROCESSING')` | 선점 후보 찾기. 끝난 행(DONE, FAILED, DEAD)이 대부분이라 작게 유지된다 |
| `side_effect` | (`created_at`) WHERE `status IN ('PENDING','RETRY','PROCESSING')` | 위와 같음 |
| `payment_attempt` | (`payment_id`, `created_at`) | 결제별 호출 이력 |
| `reconciliation_diff` | (`handling`) WHERE `handling = 'NEEDS_REVIEW'` | 사람이 볼 건 조회 |

**선점 문장 (수신함과 부수효과 공통)**

```sql
UPDATE pg_callback_inbox i
SET status       = 'PROCESSING',
    claim_token  = :token,
    claimed_by   = :instance,
    claimed_at   = now(),
    locked_until = now() + :lease,
    attempt      = i.attempt + 1
WHERE i.id IN (
    SELECT id
    FROM pg_callback_inbox
    WHERE (status IN ('PENDING', 'RETRY') AND (next_attempt_at IS NULL OR next_attempt_at <= now()))
       OR (status = 'PROCESSING' AND locked_until < now())
    ORDER BY received_at
    LIMIT :batch
    FOR UPDATE SKIP LOCKED
)
RETURNING i.id, i.pg_vendor, i.pg_event_id, i.payload, i.claim_token, i.attempt;
```

---

## 4. pgmock DB (벤더마다 하나)

결제 서버와 다른 데이터베이스다. 결제 서버는 여기에 접속하지 않는다. 벤더 A와 B가 같은 스키마의 DB를 각자 가진다(`pgmock_a`, `pgmock_b`).

```mermaid
erDiagram
    pg_transaction ||--o{ pg_callback_log : "보낸 콜백"

    pg_transaction {
        bigint id PK
        varchar transaction_key UK
        varchar merchant_payment_id
        varchar merchant_order_id "V9 검사용"
        bigint amount
        varchar status "APPROVED, DECLINED, CANCELED"
        varchar decline_reason
        varchar idempotency_key UK
        timestamptz idempotency_expires_at
        varchar callback_url
        timestamptz approved_at
        timestamptz canceled_at
        timestamptz created_at
    }

    pg_callback_log {
        bigint id PK
        bigint transaction_id FK
        varchar event_id
        varchar event_type "APPROVED, DECLINED, CANCELED"
        integer copy_no
        integer attempt_no "1이 첫 전송, 2부터 재전송"
        varchar delivery "SENT, DROPPED, FAILED"
        timestamptz scheduled_at
        timestamptz sent_at
    }
```

- `pg_transaction`이 PG의 진실이다. 일별 정산 파일은 이 테이블에서 만들고, 불변식 V4는 이 테이블의 합과 결제 서버의 합을 비교한다.
- `pg_callback_log`는 "보냈다고 한 콜백"의 기록이다. 유실 각본에서 실제로 보내지 않았음을 확인하는 데 쓴다. 재전송은 시도마다 한 줄씩 남는다.
- 각본, 호출 횟수, 확률 설정, 장애 구간, 정산 불일치는 테이블이 아니라 pg-mock 프로세스의 메모리에 둔다. 시험이 끝나면 버리는 설정이고 pg-mock 은 벤더마다 한 프로세스라서 DB 에 둘 이유가 없다. pg-mock 을 다시 띄우면 지워진다.
- 만료된 멱등 키는 `idempotency_key` 를 NULL 로 비운다. 그래서 같은 키의 다음 요청이 유니크 제약에 걸리지 않고 새 행으로 들어간다.

---

## 5. 불변식과 제약의 대응

불변식마다 "DB가 구조로 막는 것"과 "검사기가 사후에 확인하는 것"을 나눈다.

| # | 불변식 | DB가 막는 것 | 검사기가 확인하는 것 |
|---|---|---|---|
| V1 | 잔액·보류 = 원장 합 | 없음 (두 쓰기가 한 트랜잭션이라는 코드 규칙) | 지갑별 `SUM(balance_delta)`, `SUM(held_delta)`와 비교 |
| V2 | 잔액·보류 ≥ 0 | CHECK 제약 | 위반 행 조회 (제약이 살아 있는지 확인) |
| V3 | 주문당 살아 있는 결제 1건 | 부분 유니크 인덱스 | 주문별 건수 |
| V4 | 벤더별 내부 승인 합 = 그 벤더의 승인 합 | 없음 | 벤더마다 pg-mock의 장부 API와 비교 |
| V5 | 회원의 멱등 키당 결제 1건 | 유니크 제약 | 회원·키별 건수 |
| V6 | 취소된 결제의 환불 원장 1줄, 금액 일치 | 원장 유니크 제약 (1줄 이하) | `CANCELED` 결제와 REFUND 원장 조인 |
| V7 | 미완료 결제가 오래 남지 않음 | 없음 | 가장 오래된 미완료 건의 나이 |
| V8 | 보류 금액 = 미확정 결제의 포인트 합 | 없음 | 회원별 `held`와 `REQUESTED`·`UNKNOWN` 결제의 `point_amount` 합 비교 |
| V9 | 주문당 취소되지 않은 PG 승인은 벤더 통틀어 1건 이하 | 없음 (벤더가 서로 다른 DB) | 두 벤더의 장부를 `merchant_order_id`로 합쳐 주문별 승인 수 |

- 구조로 막을 수 있는 것은 제약으로 막는다. 검사기는 제약이 막지 못하는 것(여러 테이블에 걸친 합, 외부와의 일치, 시간)을 본다.
