# payment-ledger-toy

포인트 지갑과 카드 결제를 가진 작은 결제 서버를 만들고, **장애를 일부러 내는 PG mock** 앞에서 돈이 맞는지를 검사기로 증명하는 학습용 프로젝트.

> 상태: **0~9단계 완료** (뼈대, PG mock, 포인트 지갑, 카드 결제, 콜백 수신함, 복합 결제와 환불, 대사, 벤더 이중화와 자동 전환, 서버 2대 시험, Kafka 비교). 완료 기준 1, 2번을 [서버 2대 시험](docs/measurements/08-two-servers.md)으로 확인했다. 설계 문서를 먼저 쓰고 단계별로 구현한다.

## 왜 만드나

결제 코드에 대해 이런 질문을 받았고, 말로만 답할 수 있었다.

- 왜 비관적 락인가. 다른 방법은 없나. 충돌이 실제로 얼마나 일어나는지 재 봤나.
- PG 호출이 타임아웃 나면 어떻게 하나. 처리는 됐는데 응답만 못 받은 것이면.
- 트랜잭션 안에서 외부 API를 부르면 무엇이 문제인가.
- 콜백이 중복되거나 순서가 바뀌면. 콜백을 메모리 큐에 두다 서버가 죽으면.
- 서버가 2대면, 배포 중에 구·신 버전이 겹치면 무엇이 달라지나.
- 대사에서 무엇을 자동으로 고치고 무엇을 사람이 보나.
- PG 한 곳이 통째로 죽으면 다른 PG로 넘길 수 있나. 넘기는 순간 진행 중이던 결제는 어떻게 되나.

이 프로젝트는 그 답을 **만들어서 재 본 결과**로 바꾸는 것이 목적이다.

## 완료 기준

1. 장애 주입(벤더 한 곳의 전체 장애 포함)을 켠 PG mock 두 곳 앞에서 결제·환불 10,000건을 결제 서버 2대로 처리한 뒤, 불변식 검사기가 위반 0건을 낸다.
2. 처리 중인 결제 서버를 강제 종료해도 위반 0건이고, 남은 건이 다른 서버로 넘어가 끝난다.
3. 단계마다 "고른 것, 버린 대안과 이유, 전 숫자와 후 숫자"가 기록돼 있다.

## 핵심 설계

| 원칙 | 내용 |
|---|---|
| 불변식 먼저 | 코드보다 검사기를 먼저 만든다. 모든 단계의 완료 기준이 "검사기 위반 0건"이다 |
| 타임아웃은 실패가 아니다 | 결과를 모르는 상태(`UNKNOWN`)로 두고 조회로 확정한다 |
| 적용 함수 하나 | PG 응답, 콜백, 복구, 대사가 같은 함수로 상태를 반영한다. 어느 경로가 먼저 오든, 몇 번 오든 결과가 같다 |
| 트랜잭션에는 DB 작업만 | 외부 호출은 트랜잭션 앞이나 커밋 뒤에 둔다 |
| 정합성은 DB에 | 서버 메모리의 큐, 락, 순서에 기대지 않는다. 유니크 제약, 조건부 UPDATE, 선점과 선점 토큰을 쓴다 |
| 원장은 추가만 | 잔액은 원장의 합과 항상 같아야 한다 |
| 결제의 벤더는 바뀌지 않는다 | 벤더 전환은 새 결제에만 적용한다. 결과를 모르는 결제는 다른 벤더로 다시 보내지 않고 원래 벤더의 조회로 확정한다 |

## 불변식

| # | 불변식 |
|---|---|
| V1 | 지갑의 잔액과 보류 금액은 원장의 합과 같다 |
| V2 | 잔액과 보류 금액은 음수가 아니다 |
| V3 | 주문 하나에 진행 중이거나 승인된 결제는 최대 1건이다 |
| V4 | 벤더별로, 내부의 승인 금액 합은 그 벤더가 실제로 승인한 금액 합과 같다 |
| V5 | 같은 멱등 키로 만들어진 결제는 1건이다 |
| V6 | 취소된 결제의 환불 원장은 정확히 한 줄이고 금액이 맞다 |
| V7 | 끝나지 않은 결제가 정해진 시간을 넘겨 남아 있지 않다 |
| V8 | 보류 금액은 아직 확정되지 않은 결제의 포인트 합과 같다 |
| V9 | 주문 하나에 대해 취소되지 않은 PG 승인은 모든 벤더를 통틀어 최대 1건이다 |

## 구조

```mermaid
flowchart LR
    C([클라이언트]) --> API
    subgraph repo["payment-ledger-toy"]
        API["payment-api<br/>결제 서버"]
        MOCK["pg-mock<br/>장애를 주입하는 PG"]
    end
    MOCK -. "설정만 바꿔 두 개 실행" .-> VA["벤더 A"]
    MOCK -. "설정만 바꿔 두 개 실행" .-> VB["벤더 B"]
    API -- "승인 · 취소 · 조회 · 정산 (평소 가중치대로)" --> VA
    API -- "승인 · 취소 · 조회 · 정산 (A 장애 시 새 결제 전환)" --> VB
    VA -- "콜백 (중복 · 역전 · 유실 · 지연)" --> API
    VB -- "콜백" --> API
    API --> DB1[("payment DB")]
    VA --> DB2[("pgmock A DB")]
    VB --> DB3[("pgmock B DB")]
```

| 모듈 | 역할 |
|---|---|
| `payment-api` | 지갑, 결제, 벤더 라우팅과 자동 전환, 콜백 수신함, 복구·부수효과 워커, 대사, 불변식 검사기 |
| `pg-mock` | 승인·취소·조회·정산 API와 콜백 발송. 각본 모드와 확률 모드로 장애를 낸다 |

두 모듈은 따로 실행되는 앱이고 DB도 다르다. HTTP 계약만 공유한다. `pg-mock`은 설정만 바꿔 벤더 A, B 두 개를 띄우고, 각자 자기 DB와 장부를 가진다.

## PG mock이 내는 장애

| 장애 | 드러내려는 문제 |
|---|---|
| 명확한 거절 | 기본 실패 처리 |
| 응답 지연 | 트랜잭션 안에서 호출하면 커넥션 풀이 마른다 |
| 처리하지 않고 타임아웃 | 재시도해도 안전한 경우 |
| **처리한 뒤 타임아웃** | 실패로 처리하면 돈만 나간다 |
| 5xx | 재시도와 간격 |
| 콜백 중복 · 순서 역전 · 유실 · 지연 | 수신 멱등, 순서에 기대지 않는 적용, 복구와 대사 |
| 멱등 키 만료 | 만료 뒤의 재시도 |
| 정산 파일 불일치 | 대사의 분류 |
| 벤더 전체 장애 | 다른 벤더로의 자동 전환, 전환 순간 진행 중이던 결제 |
| 벤더 부분 장애 (일부만 느리거나 실패) | 일시적인 지연을 장애로 오판해 왔다 갔다 하는 전환 |

- **각본 모드**: "이 결제의 첫 승인은 처리 후 타임아웃, 콜백은 2번"처럼 지정한다. 테스트는 전부 이 모드를 쓴다.
- **확률 모드**: 장애별 확률과 시드를 준다. 부하 시험에 쓰고, 위반이 나오면 같은 시드로 다시 돌린다.

## 단계

| # | 단계 | 상태 |
|---|---|---|
| 0 | 뼈대, 불변식 검사기 틀 (V1, V2) | 완료 |
| 1 | PG mock (장애 주입, 각본·확률 모드) | 완료 |
| 2 | 포인트 지갑 (차감 방식 세 가지 비교) | 완료 · [측정 결과](docs/measurements/02-wallet-deduction.md) |
| 3 | 카드 결제 (상태 기계, 멱등 키, 결과 모름, 복구) | 완료 |
| 4 | 콜백 수신함 (DB 큐, 선점·리스·선점 토큰) | 완료 |
| 5 | 복합 결제와 환불 (포인트 보류·확정·해제, 아웃박스로 PG 취소) | 완료 |
| 6 | 대사 (정산 파일 비교, 차이 분류, 단일 실행 잠금) | 완료 |
| 7-1 | 벤더 이중화와 자동 전환 (가중 라우팅, 건강 판정, 차단과 복귀) | 완료 |
| 7-2 | 확인 중인 결제의 정책 비교 (`WAIT`, `RETRY_OTHER_VENDOR`), 전환 횟수 측정 | 완료 · [측정 결과](docs/measurements/07-vendor-failover.md) |
| 8 | 서버 2대, 강제 종료 시험 (종료 처리, 장애 주입 속 1만 건) | 완료 · [측정 결과](docs/measurements/08-two-servers.md) |
| 9 | 콜백 처리를 Kafka로 바꿔 비교 (`ledger.callback.transport`) | 완료 · [측정 결과](docs/measurements/09-callback-kafka.md) |
| 10 | 워커 수를 맞춘 재측정, 메모리 큐 방식과 강제 종료 비교 | 완료 · [측정 결과](docs/measurements/10-callback-memory-queue.md) |
| 11 | 부하 중에 서버를 한 대씩 내렸다 올리기(6번) | 완료 · [측정 결과](docs/measurements/11-rolling-deploy.md) |
| 12 | 지갑 간 송금 (두 지갑을 ID 순서로 잠금, 멱등 키, 불변식 V10) | 완료 |
| 13 | 워커가 여럿인 DB 큐가 밀리던 원인 확인과 수정 (스레드마다 한 건씩 선점) | 완료 · [측정 결과](docs/measurements/12-callback-worker-claim.md) |
| 14 | 두 워커가 주기마다 한 묶음이 아니라 빌 때까지 처리, 부수효과 워커 수 설정 | 완료 · [측정 결과](docs/measurements/13-worker-drain.md) |
| 15 | 송금을 섞은 서버 2대 시험, 세 지갑 고리 송금과 차감 방식별 송금 테스트 | 완료 · [측정 결과](docs/measurements/14-transfer-load.md) |
| 16 | 기본 워커 수 3, 워커와 복구의 PG 호출 속도 제한 (`ledger.pg.background-rate-limit`) | 완료 · [측정 결과](docs/measurements/15-worker-defaults-rate-limit.md) |
| 17 | 종료 전 대기 시간(`ledger.shutdown.drain-delay`)과 준비 상태를 보고 보내는 롤링 배포 | 완료 · [측정 결과](docs/measurements/16-rolling-readiness.md) |

## 설계 문서

| 문서 | 내용 |
|---|---|
| [요구사항 정의서](docs/design/01-requirements.md) | 기능 요구사항, 상태 전이, 불변식, 동시성 요구사항, PG mock 요구사항 |
| [시퀀스 다이어그램](docs/design/02-sequence-diagrams.md) | 충전, 결제, 결과 모름과 복구, 콜백, 리스 만료, 환불, 대사, 벤더 자동 전환 |
| [클래스 다이어그램](docs/design/03-class-diagram.md) | 모듈 구조와 주요 클래스, 설계 결정과 버린 대안 |
| [ERD](docs/design/04-erd.md) | 테이블, 제약, 인덱스, 불변식과 제약의 대응 |
| [구조와 흐름 그림](docs/design/05-diagrams.drawio) | draw.io 8쪽: 아키텍처, 결제 흐름과 상태, 정합성, 콜백 처리, 환불, 대사, 벤더 자동 전환, 배포 구성(설계안). 쪽마다 내보낸 이미지는 `docs/design/diagrams/` |

## 기술 스택

| 항목 | 선택 |
|---|---|
| 언어 | Kotlin |
| 프레임워크 | Spring Boot 4.x |
| JDK | 21 |
| DB | PostgreSQL |
| 마이그레이션 | Flyway |
| 메시지 브로커 | Kafka (9단계의 비교용. 기본 설정에서는 쓰지 않는다) |
| 테스트 | JUnit 5, Testcontainers |
| 빌드 | Gradle (Kotlin DSL), 멀티 모듈 |

## 범위 밖

회원 가입과 인증, 상품·재고·쿠폰, 부분 환불, 정기 결제, 지갑 밖으로 나가는 송금·출금(출금 계좌 전환 포함), 실제 PG 연동, 프런트엔드.

## 실행 방법

JDK 21과 Docker가 필요하다.

```bash
# 빌드와 테스트 (테스트는 Testcontainers 로 PostgreSQL 을 띄운다)
./gradlew build

# 로컬 실행
docker compose up -d                       # PostgreSQL (payment, pgmock_a, pgmock_b DB)
./gradlew :apps:payment-api:bootRun        # http://localhost:8080
./gradlew :apps:pg-mock:bootRun            # 벤더 A, http://localhost:8090

# 벤더 B 를 하나 더 띄운다 (이름, 포트, DB 만 바꾼다). 결제 서버는 A 와 B 에 90:10 으로 나눠 보낸다.
PGMOCK_VENDOR=B PGMOCK_PORT=8091 PGMOCK_DB=pgmock_b ./gradlew :apps:pg-mock:bootRun

# 확인
curl localhost:8080/actuator/health
curl localhost:8080/actuator/health/readiness   # 준비 상태. 종료 신호를 받으면 먼저 내려간다
curl localhost:8090/actuator/health
curl localhost:8080/internal/invariants    # 불변식 검사
curl localhost:8080/internal/vendors       # 이 서버가 판정한 벤더별 상태와 지금 가중치
curl localhost:8090/pg/admin/ledger        # 벤더 A 의 내부 장부

# 지표 (queue 는 callback, side_effect / result 는 APPROVED, FAILED, CANCELED)
curl 'localhost:8080/actuator/metrics/ledger.queue.oldest.unfinished.age?tag=queue:callback'   # 가장 오래된 미처리 건의 나이(초)
curl 'localhost:8080/actuator/metrics/ledger.queue.claim.token.mismatch?tag=queue:callback'    # 선점 토큰 불일치로 롤백한 수
curl 'localhost:8080/actuator/metrics/ledger.payment.unknown.settle?tag=result:APPROVED'       # UNKNOWN 이 확정되기까지의 시간

# 포인트 충전과 조회
curl -X POST localhost:8080/api/v1/wallets/charge -H 'Content-Type: application/json' \
  -H 'X-Member-Id: 1' -H 'Idempotency-Key: charge-1' -d '{"amount":10000}'
curl localhost:8080/api/v1/wallets/me -H 'X-Member-Id: 1'

# 다른 회원에게 포인트 보내기. 받는 회원도 지갑이 있어야 한다. 잔액이 모자라면 422 다
curl -X POST localhost:8080/api/v1/wallets/transfer -H 'Content-Type: application/json' \
  -H 'X-Member-Id: 1' -H 'Idempotency-Key: transfer-1' -d '{"toMemberId":2,"amount":3000}'

# 결제와 조회. 승인·실패는 200, 확인 중이면 202 와 PENDING 이다
# pointAmount 는 생략하면 0 이다. 잔액이 모자라면 422 이고 결제를 만들지 않는다
# 같은 Idempotency-Key 로 다시 보내면 같은 결제를 돌려준다. 같은 키인데 주문이나 금액이 다르면 422 다
curl -X POST localhost:8080/api/v1/payments -H 'Content-Type: application/json' \
  -H 'X-Member-Id: 1' -H 'Idempotency-Key: pay-key-1' \
  -d '{"orderId":"order-1","cardAmount":7000,"pointAmount":3000}'
curl localhost:8080/api/v1/payments/1 -H 'X-Member-Id: 1'

# 전액 환불. 202 PENDING 으로 돌아오고, 워커가 PG 취소를 끝내면 CANCELED 가 되며 포인트가 돌아온다
curl -X POST localhost:8080/api/v1/payments/1/cancel -H 'X-Member-Id: 1'

# 측정과 시험 (빌드에는 포함되지 않는다)
./gradlew :apps:payment-api:benchmark                                  # 전부
./gradlew :apps:payment-api:benchmark --tests '*TwoServerChaos*'       # 서버 2대, 장애 주입, 강제 종료 (약 7분)

# 콜백을 Kafka 로 받는다 (기본은 DB 수신함). 브로커가 먼저 떠 있어야 한다.
docker compose up -d kafka
./gradlew :apps:payment-api:bootRun --args='--ledger.callback.transport=KAFKA'

# 결제 서버를 한 대 더 띄운다 (포트와 이름만 바꾼다). 같은 DB 와 같은 PG 를 쓴다.
LEDGER_INSTANCE_ID=api-2 ./gradlew :apps:payment-api:bootRun --args='--server.port=8081'
```

5432 포트를 이미 쓰고 있으면 `POSTGRES_PORT=5433 docker compose up -d` 로 띄우고, 앱을 실행할 때도 `POSTGRES_PORT=5433` 을 붙인다.

## 모듈 구조

```
apps/
  payment-api/      결제 서버
  pg-mock/          PG 모의 서버 (벤더마다 한 프로세스)
supports/
  testing/          테스트 지원 (Testcontainers PostgreSQL, DB 비우기, 동시 실행 도우미, pg-mock 프로세스 실행)
```

- 두 앱은 HTTP 계약만 공유한다. 코드와 DB 를 공유하지 않는다. 결제 서버의 테스트도 pg-mock 의 코드를 의존하지 않고 빌드된 실행 파일을 별도 프로세스로 띄운다.
- `supports/testing` 에는 기술 설정만 둔다. 도메인 타입과 API 요청·응답 타입은 넣지 않는다.
- 플러그인, JDK, Kotlin 옵션, 테스트 설정처럼 모든 모듈에 같은 빌드 설정은 루트 `build.gradle.kts` 에 있다.

## PG mock 으로 장애 내기

각본 모드는 결제 ID 별로 "몇 번째 호출에 어떤 장애"를 정한다. 아래는 승인을 처리한 뒤 응답만 타임아웃으로 떨어뜨리는 각본이다.

```bash
curl -X PUT localhost:8090/pg/admin/scenarios/pay-1 -H 'Content-Type: application/json' -d '{
  "steps": [
    { "operation": "APPROVE", "onCall": 1,
      "plan": { "responseFault": "TIMEOUT", "processBeforeFault": true } }
  ]
}'

# 응답은 504 로 늦게 오지만 장부에는 승인이 남는다
curl -X POST localhost:8090/pg/v1/payments -H 'Content-Type: application/json' -H 'Idempotency-Key: pay-1' \
  -d '{"merchantPaymentId":"pay-1","merchantOrderId":"order-1","amount":3000}'
curl 'localhost:8090/pg/v1/payments?merchantPaymentId=pay-1'
```

| 장애 | 각본의 `plan` |
|---|---|
| 거절 | `"responseFault": "DECLINE_LIMIT"` 또는 `"DECLINE_INVALID_CARD"` |
| 응답 지연 | `"responseDelayMs": 3000` |
| 처리하지 않고 타임아웃 | `"responseFault": "TIMEOUT"` |
| 처리한 뒤 타임아웃 | `"responseFault": "TIMEOUT", "processBeforeFault": true` |
| 5xx | `"responseFault": "SERVER_ERROR"` |
| 콜백 중복 | `"callback": { "copies": 3 }` |
| 콜백 지연, 순서 역전 | `"callback": { "delayMs": 5000 }` (승인 콜백을 늦추면 취소 콜백이 먼저 간다) |
| 콜백 유실 | `"callback": { "drop": true }` |

콜백 전송이 실패했을 때의 재전송은 각본이 아니라 벤더 전체 설정이다. 기본은 재전송 없음이고, 아래처럼 켜면 그 뒤에 생기는 콜백부터 실패할 때마다 같은 `eventId` 로 다시 보낸다.

```bash
# 1초 간격으로 3번까지 다시 보낸다 (첫 전송까지 모두 4번)
curl -X PUT localhost:8090/pg/admin/callback-retry -H 'Content-Type: application/json' \
  -d '{"maxRetries": 3, "intervalMs": 1000}'
```

확률 모드(`PUT /pg/admin/chaos`)는 각본이 없는 결제에 적용된다. 시드, 결제 ID, 호출 순번이 같으면 같은 장애가 나온다. 벤더 장애 구간(`PUT /pg/admin/outage`)은 각본과 확률 모드보다 먼저 적용된다.

### "처리됐는데 응답만 못 받은" 결제를 직접 보기

```bash
# 2번 결제의 승인을 PG 가 처리한 뒤 응답만 타임아웃으로 떨어뜨린다. 콜백도 잃어버린다
curl -X PUT localhost:8090/pg/admin/scenarios/2 -H 'Content-Type: application/json' -d '{
  "steps": [{ "operation": "APPROVE", "onCall": 1,
              "plan": { "responseFault": "TIMEOUT", "processBeforeFault": true,
                        "callback": { "drop": true } } }]
}'

# 두 번째로 만드는 결제가 3초 뒤 202 PENDING 으로 돌아온다. 실패가 아니다
curl -X POST localhost:8080/api/v1/payments -H 'Content-Type: application/json' \
  -H 'X-Member-Id: 1' -H 'Idempotency-Key: pay-key-2' -d '{"orderId":"order-2","cardAmount":5000}'

curl localhost:8080/internal/invariants          # V4 위반: PG 는 승인했고 내부는 아직 모른다
sleep 6                                           # 복구 워커(5초 주기)가 PG 를 조회해 확정한다
curl localhost:8080/api/v1/payments/2 -H 'X-Member-Id: 1'   # APPROVED
curl localhost:8080/internal/invariants          # 위반 없음
```

콜백을 잃지 않으면(`"callback"` 을 빼면) 복구를 기다릴 필요가 없다. 콜백이 먼저 확정해서 요청이 3초 뒤 200 APPROVED 로 돌아온다.

장애 설정은 메모리에 있어서 pg-mock 을 다시 띄우면 지워진다. 장부(`pg_transaction`)와 콜백 기록(`pg_callback_log`)만 DB 에 남는다.

### 콜백만으로 확정되는 것 보기

결제 서버는 승인 요청에 자기 콜백 주소(`ledger.callback.base-url`)를 실어 보낸다. PG 가 보낸 콜백은 `pg_callback_inbox` 에 저장만 하고, 워커가 선점해서 PG 를 조회한 뒤 결제에 적용한다.

워커는 서버마다 스레드 3개(`ledger.callback.worker.concurrency`)이고, 깨어나면 선점할 행이 없을 때까지 한 건씩 선점해 처리한다. 부수효과 워커도 같다(`ledger.side-effect.worker.concurrency`). 워커와 복구가 벤더 하나를 부르는 속도는 서버마다 초당 100번(`ledger.pg.background-rate-limit`)으로 제한하고, 회원의 승인 요청은 제한하지 않는다. 0 이면 제한하지 않는다. 워커 수와 제한에 따른 차이는 [측정 15](docs/measurements/15-worker-defaults-rate-limit.md)에 있다.

복구를 끄고(`--ledger.recovery.enabled=false`) 위의 "처리한 뒤 타임아웃" 각본을 걸면, 승인 요청이 타임아웃을 기다리는 동안 콜백이 먼저 결제를 확정한다.

```sql
-- 콜백 한 건이 어떻게 처리됐는지
SELECT pg_event_id, status, attempt, claimed_by, last_error, processed_at - received_at AS took
FROM pg_callback_inbox;

-- 누가 PG 를 불렀는지. caller 가 CALLBACK 인 QUERY 가 워커의 조회다
SELECT payment_id, operation, caller, result, elapsed_ms FROM payment_attempt ORDER BY id;
```

| 수신함 상태 | 뜻 |
|---|---|
| `PENDING` | 받아 두었고 아직 아무도 집지 않았다 |
| `PROCESSING` | 워커가 선점했다. `locked_until` 이 지나면 다른 워커가 다시 집는다 |
| `RETRY` | PG 조회가 실패했다. `next_attempt_at` 뒤에 다시 시도한다 (간격은 2초부터 두 배씩) |
| `DONE` | PG 의 현재 상태를 결제에 적용했다 (이미 적용돼 있었던 경우 포함) |
| `FAILED` | 다시 해도 소용없다: 모르는 결제, 읽을 수 없는 본문, PG 에 기록이 없는 콜백 |
| `DEAD` | 재시도 한도(5번)를 넘었다. 결제는 건드리지 않았고 복구가 확정한다 |

### 콜백을 Kafka 로 받기

`ledger.callback.transport=KAFKA` 면 콜백을 수신함 테이블 대신 벤더별 토픽(`pg-callbacks.A`, `pg-callbacks.B`)에 넣고, 소비자 그룹이 읽어 처리한다. 콜백을 보고 무엇을 적용할지 판단하는 코드는 DB 수신함과 같다.

- 브로커가 기록했다고 답한 뒤에 PG 에 200 을 준다. 넣지 못하면 5xx 를 주고 PG 가 다시 보낸다.
- 중복은 걸러 내지 않는다. 처리할 때마다 PG 를 조회해 현재 상태를 적용하므로 여러 번 처리해도 결과가 같다.
- PG 조회가 실패하면 그 파티션을 멈추고 간격을 늘려 다시 읽는다. 한도(5번)를 넘거나 다시 해도 소용없는 콜백은 포기 토픽(`pg-callbacks.<벤더>.dlt`)으로 옮긴다.
- 오프셋은 처리를 끝낸 뒤에 커밋한다. 처리 중에 서버가 죽으면 다른 서버가 다시 읽는다.

같은 서버 2대 시험을 두 방식으로 돌린 결과와 두 방식의 차이는 [측정 09](docs/measurements/09-callback-kafka.md)에 있다. 둘 다 불변식 위반 0 이었다.

### 콜백을 메모리 큐로 넘기기 (비교용)

`ledger.callback.transport=MEMORY_QUEUE` 면 콜백을 수신함 테이블에 저장한 뒤, 그 행의 ID 를 프로세스 안의 큐에 넣고 전용 스레드가 꺼내 처리한다. 수신함을 주기적으로 훑지 않는다. DB 큐 방식에서 폴링을 뺀 모양이고, 무엇을 잃는지 보려고 넣었다.

- 저장이 커밋된 뒤에 큐에 넣는다. 큐가 가득 차도(`memory-queue.capacity`) PG 에는 200 을 주고, 그 행은 수신함에 `PENDING` 으로 남는다.
- PG 조회가 실패하면 간격을 두고 큐에 다시 넣는다. 이 대기도 메모리에만 있다.
- 정상 종료에서는 큐에 남은 것을 정해진 시간(`memory-queue.drain-timeout`) 동안 비우고, 비우지 못한 수를 로그에 남긴다.
- 강제 종료되면 큐에 있던 콜백은 수신함에 남은 채 아무도 집지 않는다. 결제는 복구가 PG 조회로 확정하므로 돈은 맞지만, 그 콜백은 처리되지 않는다.

세 방식을 같은 시험으로 돌린 결과는 [측정 10](docs/measurements/10-callback-memory-queue.md)에 있다.

### 환불이 어떻게 끝나는지 보기

환불 요청은 PG 를 부르지 않는다. 결제를 `CANCEL_REQUESTED` 로 바꾸고 "PG 취소를 해야 한다"는 행을 같은 트랜잭션에서 `side_effect` 에 남긴다. 워커가 커밋 뒤에 그 행을 선점해 PG 를 조회하고, 승인 상태면 취소를 부르고, 취소가 확정된 뒤에만 결제를 `CANCELED` 로 바꾸며 포인트를 돌려준다.

```sql
SELECT effect_type, status, attempt, last_error FROM side_effect;
SELECT entry_type, balance_delta, held_delta, ref_id FROM wallet_ledger ORDER BY id;   -- HOLD, CAPTURE, REFUND
```

PG 취소를 "처리한 뒤 타임아웃"으로 만들어도(`"operation": "CANCEL"` 각본) 취소는 한 번만 나간다. 다음 시도가 조회부터 해서 이미 취소된 것을 보기 때문이다. PG 취소가 계속 실패하면 부수효과는 `DEAD`, 결제는 `CANCEL_REQUESTED` 로 남는다. 카드는 취소되지 않았는데 포인트만 돌려주는 일은 없다.

### 대사 돌려 보기

대사는 PG 의 일별 정산 파일과 내부 결제를 비교한다. 매일 00:10 UTC 에 전날 치를 돌고, 직접 돌릴 수도 있다.

```bash
curl -X POST "localhost:8080/internal/reconciliations?vendor=A&date=$(date -u +%F)"   # 벤더 A 의 오늘(UTC) 치를 지금 돌린다
curl localhost:8080/internal/reconciliations/1                              # 실행 기록과 차이 목록
```

| 차이 | 처리 |
|---|---|
| 상태가 다름 (`STATUS_MISMATCH`) | PG 를 조회한 결과를 적용 함수로 맞추고 `AUTO_FIXED` 로 남긴다. 정산 파일을 그대로 믿지 않는다 |
| 금액이 다름 (`AMOUNT_MISMATCH`) | 고치지 않는다. `NEEDS_REVIEW` |
| PG 에만 있음 (`ONLY_IN_PG`) | 고치지 않는다. `NEEDS_REVIEW` |
| 내부에만 있음 (`ONLY_INTERNAL`) | 고치지 않는다. `NEEDS_REVIEW` |

정산 파일의 불일치는 pg-mock 에 `PUT /pg/admin/settlement-tamper` 로 만든다(금액 바꿈, 행 빠짐, 없는 행 추가). 콜백을 잃고 복구도 돌지 않은 결제(위의 각본에 `"callback": {"drop": true}`)를 대사가 맞추는 것도 볼 수 있다.

대사는 한 번에 한 서버에서만 돈다. `job_lock` 테이블의 행을 만료 시각과 함께 잡고, 못 잡은 쪽은 409 로 건너뛴다. 잠금은 "대체로 한 번"만 보장하므로, 같은 날짜로 다시 돌려도 실행 기록과 차이 행이 늘지 않게 했다.

### 벤더 장애와 자동 전환 보기

새 결제는 벤더 A 와 B 에 가중치(90:10)대로 나뉜다. 결제를 맡은 벤더는 결제 행을 만들 때 기록되고 바뀌지 않는다. 조회, 취소, 콜백 처리, 대사는 모두 그 벤더로만 간다.

```bash
# 벤더 A 를 20초 동안 전체 장애로 만든다 (날짜 계산은 macOS 기준)
curl -X PUT localhost:8090/pg/admin/outage -H 'Content-Type: application/json' \
  -d "{\"startsAt\":\"$(date -u +%FT%TZ)\",\"endsAt\":\"$(date -u -v+20S +%FT%TZ)\",\"fault\":\"SERVER_ERROR\"}"

curl localhost:8080/internal/vendors       # 결제를 계속 보내면서 상태가 바뀌는 것을 본다
```

| 상태 | 뜻 |
|---|---|
| `CLOSED` | 정상. 가중치대로 받는다 |
| `OPEN` | 차단. 새 결제를 받지 않는다. 이 벤더가 맡은 결제의 조회·취소·콜백 처리·대사도 쉬고, 그동안 재시도 횟수를 쓰지 않는다 |
| `HALF_OPEN` | 확인 중. 줄인 가중치로 일부만 받고, 실패율이 기준 아래면 단계적으로 되돌린다. 기준 이상이면 다시 차단한다 |

- 차단 조건은 두 겹이다. 시간 창(10초) 안의 실패율이나 느린 호출 비율이 기준을 넘고, 그 상태가 5초 이상 이어져야 한다. 타임아웃·5xx·연결 실패만 실패로 세고, PG 가 받아 보고 거절한 것은 세지 않는다.
- 전환은 새 결제에만 일어난다. A 에 나갔다가 결과를 모르는 결제는 B 로 다시 보내지 않고 A 가 돌아온 뒤 A 의 조회로 확정한다. B 로 다시 보내면 A 가 실제로는 승인해 둔 경우 돈이 두 번 나간다(V9).
- 모든 벤더가 차단이면 결제를 만들지 않고 503 이다.
- 확인 단계에서는 단계마다 최소 5초를 머문다. 그 벤더를 기다리던 조회가 한꺼번에 성공해도 복귀가 한순간에 끝나지 않는다.

A 에 묶여 결과를 모르는 결제가 있는 주문에 회원이 다시 결제를 요청하면 어떻게 할지는 `ledger.pg.pending-policy` 로 고른다.

| 정책 | 동작 | 치르는 값 |
|---|---|---|
| `WAIT` (기본) | 그 결제가 확정될 때까지 409 | 회원이 벤더가 돌아올 때까지 기다린다 |
| `RETRY_OTHER_VENDOR` | 그 결제를 실패로 확정하고 다른 벤더로 새 결제를 만든다. 같은 트랜잭션에 "원래 벤더의 승인을 취소해야 한다"는 기록을 남긴다 | 원래 벤더가 승인해 둔 경우, 그 벤더가 돌아와 취소가 나갈 때까지 돈이 두 번 승인돼 있다 |

같은 각본으로 잰 결과(주문 20건, 그중 10건은 A 가 실제로 승인): `WAIT` 는 장애 중 승인 0건·이중 승인 0건, `RETRY_OTHER_VENDOR` 는 장애 중 승인 20건·이중 승인 10건(뒤에 모두 취소). 지속 시간 조건의 효과와 함께 [측정 결과](docs/measurements/07-vendor-failover.md)에 적었다.
- 판정은 서버의 메모리에만 있다. 서버마다 판정이 달라도 결제마다 벤더가 기록돼 있어 결과가 같다. 차단과 복귀는 `vendor_health_event` 에 남는다.

### 서버 여러 대와 종료

결제 서버는 여러 대가 같은 DB 를 쓴다. 정합성을 지키는 상태는 모두 DB 에 있고, 서버 메모리에는 잃어도 되는 것(깨우기 신호, 벤더 판정)만 있다.

- 종료 신호(SIGTERM)를 받으면 새 요청과 새 선점을 멈추고, 진행 중인 요청과 하던 건을 끝낸 뒤 내려간다. 이미 선점해 둔 나머지 행은 돌려놓아서 다른 서버가 리스를 기다리지 않고 집는다.
- 종료 신호를 받으면 준비 상태(`/actuator/health/readiness`)가 먼저 내려간다. `ledger.shutdown.drain-delay`(기본 0)를 주면 그 시간 동안은 준비 상태만 내린 채 요청을 계속 받고, 그 뒤에 위의 종료 절차에 들어간다. 로드밸런서가 준비 상태를 읽고 이 서버를 빼는 시간을 벌기 위한 값이다. 부하 중에 서버를 한 대씩 교체하면서 잰 결과는 [측정 11](docs/measurements/11-rolling-deploy.md)과 [측정 16](docs/measurements/16-rolling-readiness.md)에 있다. 준비 상태를 보고 보내면 연결 실패로 다시 보낸 요청이 0 이었다.
- 강제로 죽으면(SIGKILL) 선점한 행이 그대로 남는다. 리스가 지난 뒤 다른 서버가 다시 선점한다. 확정하지 못한 결제는 복구가 PG 를 조회해 끝낸다.
- 서버 2대에 결제와 환불 약 1만 건을 보내면서 벤더 장애, 강제 종료, 정상 종료를 일으킨 결과는 [측정 08](docs/measurements/08-two-servers.md)에 있다. 불변식 위반 0, 대기열에 남은 행 0 이었다.

## 불변식 검사기

`GET /internal/invariants` 는 불변식마다 위반한 대상의 목록을 돌려준다. 위반이 없으면 `passed` 가 `true` 다.

```json
{
  "results": [
    {
      "id": "V1",
      "description": "지갑의 잔액과 보류 금액은 원장의 합과 같다",
      "violations": [
        { "invariantId": "V1", "subject": "wallet:1", "detail": "balance=100 ledger_balance=0 held=0 ledger_held=0" }
      ],
      "passed": false
    }
  ],
  "passed": false
}
```

검사기 자체도 시험한다. 원장 한 줄을 지우거나 잔액을 직접 바꾼 데이터에서 위반을 찾는지 테스트로 확인한다. 0건이 "문제없음"인지 "검사가 돌지 않은 것"인지 구분하기 위해서다.
