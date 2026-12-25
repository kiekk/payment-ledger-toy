# 시퀀스 다이어그램

> 상태: 설계 단계. 요구사항 ID는 [01-requirements.md](01-requirements.md) 기준이다.

## 목차

1. 포인트 충전
2. 복합 결제 (정상)
3. 처리된 뒤 타임아웃 → 결과 모름 → 복구
4. 콜백 수신과 처리
5. 리스 만료와 선점 토큰
6. 환불
7. 대사
8. 벤더 장애와 자동 전환

공통 표기: `TX`로 묶인 구간만 DB 트랜잭션이다. PG 호출은 항상 그 밖에 있다. 1~7번의 `pg-mock`은 그 결제를 맡은 벤더 하나를 뜻한다. 벤더가 둘일 때의 흐름은 8번에 있다.

---

## 1. 포인트 충전

요구사항: W-1~W-3, W-5

```mermaid
sequenceDiagram
    autonumber
    actor M as 회원
    participant API as payment-api
    participant DB as PostgreSQL

    M->>API: POST /wallets/charge (Idempotency-Key, 금액)
    rect rgb(235, 245, 255)
    note over API,DB: TX
    API->>DB: 지갑 INSERT ON CONFLICT (member_id) DO NOTHING
    API->>DB: 원장 INSERT (CHARGE, ref = 멱등 키) ON CONFLICT DO NOTHING
    alt 원장 1행 추가됨
        API->>DB: UPDATE wallet SET balance = balance + 금액
    else 0행 (이미 처리된 키)
        note over API,DB: 잔액을 바꾸지 않는다
    end
    end
    API-->>M: 200 잔액
```

- 지갑이 없을 때의 "조회 후 없으면 생성"을 `ON CONFLICT`로 대신한다(W-2).
- 멱등은 원장의 유니크 제약이 지킨다. 원장이 추가됐을 때만 잔액을 바꾼다(W-3).

---

## 2. 복합 결제 (정상)

요구사항: P-1~P-7, T-1, T-3

```mermaid
sequenceDiagram
    autonumber
    actor M as 회원
    participant API as payment-api
    participant DB as PostgreSQL
    participant PG as pg-mock

    M->>API: POST /payments (Idempotency-Key, 주문, 포인트 3000, 카드 7000)

    rect rgb(235, 245, 255)
    note over API,DB: TX 1 (요청 저장)
    API->>DB: 결제 INSERT (REQUESTED) ON CONFLICT (idempotency_key) DO NOTHING
    alt 0행 (같은 키의 결제가 이미 있음)
        API-->>M: 기존 결제를 그대로 응답
    end
    API->>DB: UPDATE wallet SET balance = balance - 3000, held = held + 3000 WHERE balance >= 3000
    alt 0행 (잔액 부족)
        note over API,DB: 롤백. 결제를 만들지 않는다
        API-->>M: 422 잔액 부족
    end
    API->>DB: 원장 INSERT (HOLD, ref = 결제 ID)
    end

    note over API,PG: 트랜잭션 밖. 타임아웃 명시
    API->>PG: POST /pg/v1/payments (Idempotency-Key = 결제 ID, 7000)
    PG-->>API: 200 승인 (transactionKey)

    rect rgb(235, 245, 255)
    note over API,DB: TX 2 (적용 함수)
    API->>DB: UPDATE payment SET status = APPROVED WHERE id = ? AND status IN (REQUESTED, UNKNOWN)
    alt 1행
        API->>DB: UPDATE wallet SET held = held - 3000
        API->>DB: 원장 INSERT (CAPTURE, ref = 결제 ID)
    else 0행 (콜백이나 복구가 먼저 적용함)
        note over API,DB: 아무것도 하지 않는다
    end
    end
    API-->>M: 200 APPROVED

    PG-)API: 콜백 (나중에 따로 도착, 4번 흐름)
```

- 주문당 1건(P-3)은 결제 테이블의 부분 유니크 인덱스가 지킨다. 같은 주문의 두 번째 INSERT는 제약 위반으로 실패한다.
- 포인트 보류는 조건부 UPDATE 한 문장이다. 이 프로젝트는 같은 차감을 비관적 락, 낙관적 락으로도 구현해 비교한다(W-7).
- 응답으로 적용하든 콜백으로 적용하든 같은 적용 함수를 탄다. 먼저 온 쪽이 1행을 바꾸고 나머지는 0행이다(X-4).

---

## 3. 처리된 뒤 타임아웃 → 결과 모름 → 복구

요구사항: P-9, R-1~R-3, T-5, X-9. 주입 장애: E-4

```mermaid
sequenceDiagram
    autonumber
    actor M as 회원
    participant API as payment-api
    participant DB as PostgreSQL
    participant PG as pg-mock
    participant RW as 복구 워커

    M->>API: POST /payments
    note over API,DB: TX 1. REQUESTED 저장, 포인트 보류 (2번과 같음)
    API->>PG: 승인 요청
    note over PG: 승인 처리는 끝났다
    PG--xAPI: 응답 없음 (타임아웃)

    rect rgb(235, 245, 255)
    note over API,DB: TX
    API->>DB: UPDATE payment SET status = UNKNOWN WHERE id = ? AND status = REQUESTED
    end
    API-->>M: 202 확인 중
    note over API,DB: 포인트 보류는 그대로 둔다. 실패로 처리하지 않는다

    loop 주기적으로
        RW->>DB: UNKNOWN 이거나 오래된 REQUESTED 인 결제 조회
        RW->>PG: GET /pg/v1/payments?merchantPaymentId=결제 ID
        alt PG 승인 상태
            PG-->>RW: 승인 (transactionKey)
            note over RW,DB: 적용 함수. APPROVED, 포인트 확정
        else PG 거절 상태
            PG-->>RW: 거절
            note over RW,DB: 적용 함수. FAILED, 포인트 해제
        else PG 에 기록 없음
            PG-->>RW: 404
            alt 요청 후 기준 시간이 지남
                note over RW,DB: 적용 함수. FAILED, 포인트 해제
            else 아직 안 지남
                note over RW: 다음 주기에 다시 본다
            end
        end
    end
```

- 타임아웃은 "실패"가 아니라 "모름"이다. 조회로 확정한다.
- 결제 서버가 PG 호출 직후에 죽어 `UNKNOWN`으로 바꾸지도 못한 경우는 "오래된 REQUESTED"로 복구 워커가 집는다(X-9).
- "기록 없음 + 시간 경과"로 실패 처리한 뒤 PG 승인이 뒤늦게 확인되면, 결제를 되살리지 않고 PG 취소를 부수효과로 기록한다(R-4).

---

## 4. 콜백 수신과 처리

요구사항: C-1~C-6, C-9, X-4, X-5, X-7. 주입 장애: E-6, E-7

```mermaid
sequenceDiagram
    autonumber
    participant PG as pg-mock
    participant A as payment-api A
    participant B as payment-api B
    participant DB as PostgreSQL

    PG->>A: 콜백 (eventId = e1)
    rect rgb(235, 245, 255)
    note over A,DB: TX (수신)
    A->>DB: 수신함 INSERT (e1, PENDING) ON CONFLICT (pg_event_id) DO NOTHING
    end
    A-->>PG: 200
    note over A: 커밋 뒤 자기 워커를 깨운다 (메모리 신호, 잃어도 된다)

    PG->>B: 같은 콜백 재전송 (e1)
    B->>DB: INSERT ... ON CONFLICT DO NOTHING (0행)
    B-->>PG: 200

    par A 의 워커 (신호)
        A->>DB: 선점 UPDATE (PROCESSING, claim_token = t1, locked_until = now + 5분) RETURNING
        DB-->>A: 1행
    and B 의 워커 (폴링)
        B->>DB: 선점 UPDATE (같은 조건)
        DB-->>B: 0행. 처리하지 않는다
    end

    note over A,PG: 트랜잭션 밖
    A->>PG: GET /pg/v1/payments?merchantPaymentId={결제 ID}
    PG-->>A: 현재 상태

    rect rgb(235, 245, 255)
    note over A,DB: TX (적용)
    A->>DB: 적용 함수 (조건부 전이, 원장)
    A->>DB: UPDATE inbox SET status = DONE WHERE id = ? AND status = PROCESSING AND claim_token = t1
    alt 0행 (선점 토큰 불일치)
        note over A,DB: 롤백
    end
    end
```

- 수신은 저장만 한다. 응답의 뜻은 "처리됐다"가 아니라 "저장됐다"이다.
- 워커는 콜백의 내용이 아니라 PG의 현재 상태를 적용한다. 그래서 콜백의 순서가 바뀌어도 결과가 같다(X-7).
- 조회는 콜백에 적힌 거래 키가 아니라 결제 ID로 한다. 복구가 쓰는 조회와 같고, 콜백에 적힌 키를 믿지 않아도 된다.
- PG가 "취소됨"이라고 답하면 환불 요청이 없었어도 결제를 `CANCELED`로 바꾼다(끝난 결제는 제외). 기준은 PG의 현재 상태다.
- 선점 문장은 `FOR UPDATE SKIP LOCKED`로 후보를 고르는 한 문장이다. 처리하는 동안에는 DB 잠금을 쥐지 않는다.
- 신호와 폴링은 워커의 스레드를 깨우기만 한다. 깨어난 스레드는 선점할 행이 없을 때까지 선점과 처리를 되풀이한다(C-11). 그림은 그중 한 건이다.
- 워커의 PG 조회는 벤더별 속도 제한을 거친다(S-17). 한도를 넘으면 조회 전에 차례를 기다린다.

---

## 5. 리스 만료와 선점 토큰

요구사항: C-6, C-7, X-6, Q-3

```mermaid
sequenceDiagram
    autonumber
    participant A as 워커 A
    participant B as 워커 B
    participant DB as PostgreSQL
    participant PG as pg-mock

    A->>DB: 선점 (claim_token = t1, locked_until = 12:05)
    A->>PG: 조회
    note over A: 멈춤 (GC, 네트워크 지연, 또는 프로세스 종료)

    note over B,DB: 12:05 가 지남
    B->>DB: 선점 (status = PROCESSING AND locked_until < now 인 행)
    DB-->>B: 1행 (claim_token = t2)
    B->>PG: 조회
    rect rgb(235, 245, 255)
    note over B,DB: TX
    B->>DB: 적용 함수
    B->>DB: UPDATE inbox SET status = DONE WHERE claim_token = t2 (1행)
    end

    note over A: 다시 깨어남
    rect rgb(255, 240, 240)
    note over A,DB: TX
    A->>DB: 적용 함수 (조건부 전이는 0행)
    A->>DB: UPDATE inbox SET status = DONE WHERE claim_token = t1 (0행)
    note over A,DB: 롤백
    end
```

- 리스만으로는 둘이 처리하는 것을 막지 못한다. 선점 토큰이 늦게 온 쪽의 커밋을 거부한다.
- 그래도 안전한 마지막 이유는 적용 함수가 멱등이기 때문이다. 토큰은 불필요한 쓰기를 줄이고 "누가 처리했는가"를 분명히 한다.
- 정상 종료 때는 못 끝낸 선점을 반납한다(`status = PENDING WHERE claim_token = 내 토큰`). 반납하지 못하고 죽으면 리스 시간이 최대 지연이다.

---

## 6. 환불

요구사항: F-1~F-7, X-8

```mermaid
sequenceDiagram
    autonumber
    actor M as 회원
    participant API as payment-api
    participant DB as PostgreSQL
    participant SW as 부수효과 워커
    participant PG as pg-mock

    M->>API: POST /payments/{id}/cancel
    rect rgb(235, 245, 255)
    note over API,DB: TX
    API->>DB: UPDATE payment SET status = CANCEL_REQUESTED WHERE id = ? AND status = APPROVED
    alt 0행
        API-->>M: 현재 상태를 그대로 응답 (이미 요청됐거나 취소됨)
    end
    API->>DB: side_effect INSERT (PG_CANCEL, 결제 ID) ON CONFLICT DO NOTHING
    end
    API-->>M: 202 환불 진행 중

    SW->>DB: side_effect 선점 (선점 토큰, 리스)
    note over SW,PG: 트랜잭션 밖
    SW->>PG: GET 현재 상태
    alt 이미 취소됨
        PG-->>SW: CANCELED
    else 승인 상태
        SW->>PG: POST /cancel
        alt 성공
            PG-->>SW: 200
        else 타임아웃 또는 5xx
            PG--xSW: 실패
            note over SW,DB: RETRY 로 두고 다음 시도 시각을 적는다. 다음에도 조회부터 한다
        end
    end

    rect rgb(235, 245, 255)
    note over SW,DB: TX (PG 취소가 확정됐을 때만)
    SW->>DB: UPDATE payment SET status = CANCELED WHERE id = ? AND status = CANCEL_REQUESTED
    SW->>DB: UPDATE wallet SET balance = balance + 포인트 금액
    SW->>DB: 원장 INSERT (REFUND, ref = 결제 ID)
    SW->>DB: side_effect DONE (선점 토큰 일치할 때만)
    end
```

- 취소 호출의 타임아웃도 "모름"이다. 다시 부르기 전에 조회해서 이미 취소됐으면 성공으로 본다(F-3).
- 포인트 환불은 PG 취소가 확정된 뒤, 상태 전이와 같은 트랜잭션에서 한다. 카드는 취소되지 않았는데 포인트만 돌려주는 일이 없다.
- 계속 실패하면 `CANCEL_REQUESTED`로 남기고 알린다. 시스템이 임의로 승인 상태로 되돌리지 않는다(F-7).

---

## 7. 대사

요구사항: N-1~N-6, X-10. 주입 장애: E-8, E-11

```mermaid
sequenceDiagram
    autonumber
    participant S as 대사 작업
    participant DB as PostgreSQL
    participant PG as pg-mock
    actor O as 운영자

    S->>DB: 단일 실행 잠금 획득 시도
    alt 못 얻음
        note over S: 이번 회차는 건너뛴다
    end
    S->>DB: 실행 기록 INSERT (run_id, 대상 날짜)
    S->>PG: GET /pg/v1/settlements?date=
    PG-->>S: 그날의 승인·취소 목록
    S->>DB: 그날의 내부 결제 조회

    loop 결제별 비교
        alt 양쪽 일치
            note over S: 넘어간다
        else 상태가 다름 (예: 내부 UNKNOWN, PG 승인)
            note over S,DB: 적용 함수로 맞추고 diff 에 AUTO_FIXED 로 기록
        else 내부에만 있음 (내부 APPROVED, PG 기록 없음)
            S->>DB: diff 기록 (NEEDS_REVIEW)
        else PG 에만 있음
            S->>DB: diff 기록 (NEEDS_REVIEW)
        else 금액이 다름
            S->>DB: diff 기록 (NEEDS_REVIEW)
        end
    end

    S->>DB: 실행 기록 갱신 (끝난 시각, 건수)
    S-)O: NEEDS_REVIEW 건수 알림
    O->>DB: 건별 확인과 처리 기록
```

- 자동으로 고치는 범위는 "상태 차이를 PG 기준으로 맞추는 것"까지다. 돈의 액수가 다르거나 한쪽에만 있는 건은 사람이 본다.
- 대사가 고치는 경로도 적용 함수다. 대사만의 별도 쓰기 경로를 두지 않는다.
- 잠금은 "대체로 한 번"만 보장한다. 그래서 두 번 돌아도 결과가 같게 만든다. 실행 기록은 벤더와 날짜마다 한 행이고, 차이는 (실행, 종류, 대상)으로 유니크다.
- 상태가 다른 건은 정산 파일을 그대로 적용하지 않는다. PG를 조회해서 얻은 결과를 적용 함수에 넘긴다. 조회 결과가 정산 파일과 어긋나면 사람이 본다.
- 잠금은 라이브러리 없이 `job_lock` 테이블 한 행을 "없으면 넣고, 만료됐을 때만 가져오는" 한 문장으로 얻는다.

---

## 8. 벤더 장애와 자동 전환

요구사항: S-3, S-6, S-7, S-10, S-11, X-11. 주입 장애: E-12

```mermaid
sequenceDiagram
    autonumber
    actor M as 회원
    participant API as payment-api
    participant H as 벤더 건강 판정
    participant DB as PostgreSQL
    participant A as 벤더 A
    participant B as 벤더 B
    participant RW as 복구 워커

    note over A: 전체 장애 시작

    M->>API: 결제 요청 (주문 1)
    API->>H: 보낼 벤더 선택
    H-->>API: A (아직 차단 전)
    note over API,DB: TX 1. REQUESTED 저장 (pg_vendor = A), 포인트 보류
    API->>A: 승인 요청
    A--xAPI: 타임아웃
    API->>H: A 실패 기록
    note over API,DB: 주문 1 결제를 UNKNOWN 으로. 포인트 보류 유지
    API-->>M: 202 확인 중

    note over H: 실패율이 기준을 넘는 상태가 지속 시간 이상 이어짐
    H->>DB: 차단 기록 (A, CLOSED 에서 OPEN)

    M->>API: 결제 요청 (주문 2)
    API->>H: 보낼 벤더 선택
    H-->>API: B (A 는 후보에서 빠짐)
    note over API,DB: TX 1. REQUESTED 저장 (pg_vendor = B), 포인트 보류
    API->>B: 승인 요청
    B-->>API: 승인
    note over API,DB: TX 2. 적용 함수. APPROVED
    API-->>M: 200 APPROVED

    loop 복구 주기
        RW->>DB: UNKNOWN 인 주문 1 결제 조회 (pg_vendor = A)
        RW->>H: A 에 보내도 되는가
        H-->>RW: 차단 중
        note over RW: 쉰다. B 로 보내지 않는다. 재시도 횟수도 쓰지 않는다
    end

    note over A: 장애 종료
    H->>A: 대기 시간 뒤 일부 요청으로 확인
    A-->>H: 정상
    H->>DB: 복귀 기록 (A, OPEN 에서 HALF_OPEN, 이어서 CLOSED)

    RW->>A: 주문 1 결제 조회
    alt A 가 승인해 둔 상태
        A-->>RW: 승인
        note over RW,DB: 적용 함수. APPROVED, 포인트 확정
    else A 에 기록 없음
        A-->>RW: 404
        note over RW,DB: 기준 시간이 지났으면 적용 함수. FAILED, 포인트 해제
    end
```

- 전환은 새 결제(주문 2)에만 일어난다. 진행 중이던 결제(주문 1)는 벤더가 A로 고정돼 있어 A가 돌아올 때까지 기다린다.
- 주문 1을 B로 다시 보내면, A가 실제로는 승인해 둔 경우 두 벤더에서 모두 승인된다. 이것이 V9가 막으려는 것이다.
- 기본 정책(`WAIT`)에서는 주문 1의 회원이 A의 복귀까지 기다린다. `RETRY_OTHER_VENDOR` 정책은 이 대기를 없애는 대신 이중 승인이 생겼다가 취소되는 경우를 감수한다(S-14). 두 정책을 같은 각본에서 비교한다.
- `RETRY_OTHER_VENDOR` 는 기존 결제를 실패로 바꾸는 것, 새 결제를 만드는 것, 기존 벤더에 대한 PG 취소 기록을 한 트랜잭션에 묶는다. 같은 주문의 요청이 동시에 와도 조건부 전이에 성공한 하나만 새 결제를 만든다. 취소는 벤더가 돌아온 뒤 부수효과 워커가 조회부터 해서 승인이 있을 때만 보낸다.
- 복귀 확인은 따로 요청을 만들지 않는다. 줄인 가중치로 들어오는 새 결제와, 그 벤더를 기다리던 복구·콜백·부수효과의 조회가 확인 호출이 된다.
- 차단은 순간적인 실패가 아니라 지속 시간 조건을 넘을 때만 한다(S-6). 부분 장애(E-13) 각본에서 이 조건이 있을 때와 없을 때의 전환 횟수를 비교한다.
