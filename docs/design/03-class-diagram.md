# 클래스 다이어그램

> 상태: 설계 단계. 이름과 시그니처는 구현하면서 바뀔 수 있다.

## 목차

1. 모듈 구조
2. payment-api: 결제
3. payment-api: 지갑
4. payment-api: 콜백 수신함, 부수효과, 복구, 대사
5. payment-api: 벤더 라우팅
6. pg-mock
7. 설계 메모

---

## 1. 모듈 구조

```mermaid
flowchart LR
    subgraph repo["payment-ledger-toy (Gradle 멀티 모듈)"]
        API["apps/payment-api<br/>결제 서버 (실행 앱)"]
        MOCK["apps/pg-mock<br/>PG 모의 서버 (실행 앱)"]
        TEST["supports/testing<br/>테스트 지원 (테스트에서만 사용)"]
    end
    VA["벤더 A<br/>(pg-mock 실행 1)"]
    VB["벤더 B<br/>(pg-mock 실행 2)"]
    DB1[("PostgreSQL<br/>payment DB")]
    DB2[("PostgreSQL<br/>pgmock_a DB")]
    DB3[("PostgreSQL<br/>pgmock_b DB")]

    MOCK -. "설정만 바꿔 실행" .-> VA
    MOCK -. "설정만 바꿔 실행" .-> VB
    API -- "HTTP 승인·취소·조회·정산" --> VA
    API -- "HTTP 승인·취소·조회·정산" --> VB
    VA -- "HTTP 콜백" --> API
    VB -- "HTTP 콜백" --> API
    API -. "테스트" .-> TEST
    MOCK -. "테스트" .-> TEST
    API --> DB1
    VA --> DB2
    VB --> DB3
```

- 두 앱은 서로의 코드를 의존하지 않는다. HTTP 계약만 공유한다.
- `supports/testing`은 테스트 지원 전용이다(Testcontainers PostgreSQL 설정, DB 비우기, 동시 실행 도우미). 도메인 타입과 API 요청·응답 타입은 넣지 않는다. 넣는 순간 두 앱이 계약을 코드로 공유하게 된다.
- 모든 모듈에 같은 빌드 설정(플러그인, JDK, Kotlin 옵션, 테스트)은 루트 `build.gradle.kts`에 둔다. 커넥션 풀 같은 실행 설정은 앱마다 따로 둔다. 실험에서 바꾸는 값이기 때문이다.
- DB도 나눈다. 결제 서버가 PG의 내부 장부를 직접 읽을 수 없어야 대사가 의미를 가진다.
- `pg-mock`은 모듈 하나를 설정(벤더 이름, 포트, DB)만 바꿔 두 번 실행한다. 7단계 전까지는 A 하나만 띄운다.

**payment-api 패키지**

| 패키지 | 내용 |
|---|---|
| `interfaces` | 컨트롤러, 요청·응답 DTO |
| `application` | 유스케이스 조립, 트랜잭션 경계, 워커 |
| `domain` | 엔티티, 상태, 규칙, 저장소·PG 인터페이스 |
| `infrastructure` | 저장소 구현(SQL), PG HTTP 클라이언트 |

---

## 2. payment-api: 결제

```mermaid
classDiagram
    direction LR

    class PaymentController {
        +request(memberId, idempotencyKey, body) PaymentResponse
        +get(paymentId) PaymentResponse
        +cancel(paymentId) PaymentResponse
    }

    class PaymentFacade {
        +requestPayment(command) Payment
        +cancelPayment(paymentId) Payment
    }

    class PaymentRequestService {
        +createWithHold(command) Payment
    }

    class PaymentApplier {
        +apply(paymentId, pgResult) ApplyOutcome
    }

    class Payment {
        +Long id
        +String orderId
        +Long memberId
        +long pointAmount
        +long cardAmount
        +PaymentStatus status
        +PgVendor pgVendor
        +String pgTransactionKey
        +String idempotencyKey
    }

    class PaymentStatus {
        <<enumeration>>
        REQUESTED
        UNKNOWN
        APPROVED
        FAILED
        CANCEL_REQUESTED
        CANCELED
    }

    class PgResult {
        <<sealed>>
    }
    class Approved {
        +String transactionKey
    }
    class Declined {
        +String reason
    }
    class Canceled
    class NotFound
    class Unknown {
        +String cause
    }

    class ApplyOutcome {
        <<enumeration>>
        APPLIED
        ALREADY_APPLIED
        IGNORED
    }

    class PgClient {
        <<interface>>
        +approve(paymentId, amount, card) PgResult
        +cancel(transactionKey) PgResult
        +findByMerchantPaymentId(paymentId) PgResult
        +findByTransactionKey(transactionKey) PgResult
        +settlements(date) List~SettlementRow~
    }

    class HttpPgClient {
        -connectTimeout
        -readTimeout
    }

    class PaymentRepository {
        <<interface>>
        +insertIfAbsent(payment) Payment
        +transition(id, from, to) int
        +findById(id) Payment
        +findUnfinishedOlderThan(duration) List~Payment~
    }

    class PaymentAttemptRecorder {
        +record(paymentId, kind, result, elapsedMs)
    }

    PaymentController --> PaymentFacade
    PaymentFacade --> PaymentRequestService : TX 1
    PaymentFacade --> PgClient : 트랜잭션 밖
    PaymentFacade --> PaymentApplier : TX 2
    PaymentFacade --> PaymentAttemptRecorder
    PaymentRequestService --> PaymentRepository
    PaymentRequestService --> WalletService : 보류
    PaymentApplier --> PaymentRepository
    PaymentApplier --> WalletService : 확정, 해제, 환불
    PaymentApplier ..> PgResult
    PaymentApplier ..> ApplyOutcome
    Payment --> PaymentStatus
    PgResult <|-- Approved
    PgResult <|-- Declined
    PgResult <|-- Canceled
    PgResult <|-- NotFound
    PgResult <|-- Unknown
    PgClient <|.. HttpPgClient
    PgClient ..> PgResult

    class WalletService
```

- `PaymentFacade`는 트랜잭션을 갖지 않는다. TX 1(`PaymentRequestService`) → PG 호출 → TX 2(`PaymentApplier`) 순서를 조립만 한다.
- `PaymentApplier.apply`가 적용 함수다. 응답, 콜백 워커, 복구 워커, 부수효과 워커, 대사가 전부 이것을 호출한다.
- `PgClient`는 예외를 던지지 않고 `PgResult`로 돌려준다. 타임아웃과 5xx는 `Unknown`이다. 호출하는 쪽이 "실패"와 "모름"을 타입으로 구분하게 한다.
- `PaymentRepository.transition`은 바뀐 행 수를 돌려주는 조건부 UPDATE다.
- 구현하면서 달라진 이름(3단계): `PaymentFacade`와 `PaymentRequestService`는 `PaymentService` 하나로 합쳤다. 결제 행 저장이 INSERT 한 문장이라 트랜잭션을 여는 클래스를 따로 둘 이유가 없었다. `PgResult`는 승인용 `PgApproveResult`와 조회용 `PgQueryResult`로 나눴다. 조회에만 "기록 없음"이 있기 때문이다. `PaymentAttemptRecorder`는 `PgCallRecorder`, `RecoveryWorker`는 `PaymentRecovery`다.
- `PgClient`의 구현체는 벤더마다 하나씩 있다. 어느 것을 쓸지는 `PgRouter`가 정한다(5장).

---

## 3. payment-api: 지갑

```mermaid
classDiagram
    direction LR

    class WalletController {
        +charge(memberId, idempotencyKey, amount) WalletResponse
        +me(memberId) WalletResponse
    }

    class WalletService {
        +charge(memberId, amount, idempotencyKey) Wallet
        +hold(memberId, amount, paymentId)
        +capture(memberId, amount, paymentId)
        +release(memberId, amount, paymentId)
        +refund(memberId, amount, paymentId)
    }

    class PointDeductionStrategy {
        <<interface>>
        +hold(memberId, amount) boolean
    }
    class ConditionalUpdateDeduction
    class PessimisticLockDeduction
    class OptimisticLockDeduction {
        -maxRetries
    }

    class Wallet {
        +Long id
        +Long memberId
        +long balance
        +long held
        +long version
    }

    class WalletLedgerEntry {
        +Long id
        +Long walletId
        +LedgerEntryType type
        +long balanceDelta
        +long heldDelta
        +String refType
        +String refId
    }

    class LedgerEntryType {
        <<enumeration>>
        CHARGE
        HOLD
        CAPTURE
        RELEASE
        REFUND
    }

    class WalletRepository {
        <<interface>>
    }
    class WalletLedgerRepository {
        <<interface>>
        +insertIfAbsent(entry) boolean
    }

    class InvariantChecker {
        +checkAll() List~InvariantViolation~
        +check(invariantId) List~InvariantViolation~
    }
    class InvariantViolation {
        +String invariantId
        +String subject
        +String detail
    }

    WalletController --> WalletService
    WalletService --> PointDeductionStrategy
    WalletService --> WalletRepository
    WalletService --> WalletLedgerRepository
    PointDeductionStrategy <|.. ConditionalUpdateDeduction
    PointDeductionStrategy <|.. PessimisticLockDeduction
    PointDeductionStrategy <|.. OptimisticLockDeduction
    WalletLedgerEntry --> LedgerEntryType
    Wallet "1" --> "*" WalletLedgerEntry
    InvariantChecker ..> InvariantViolation
```

- `PointDeductionStrategy`는 비교 측정을 위한 것이다(W-7). 구현 셋을 설정으로 바꿔 같은 부하를 돌린다. 측정이 끝나면 하나만 남기는 것도 선택지다.
- `WalletLedgerRepository.insertIfAbsent`가 `false`를 돌려주면 이미 반영된 변동이므로 잔액을 건드리지 않는다.
- `Wallet.version`은 낙관적 락 구현에서만 쓴다.

---

## 4. payment-api: 콜백 수신함, 부수효과, 복구, 대사

```mermaid
classDiagram
    direction LR

    class PgCallbackController {
        +receive(body) 2xx
    }

    class CallbackInbox {
        +Long id
        +String pgEventId
        +String payload
        +QueueStatus status
        +String claimToken
        +Instant lockedUntil
        +Instant nextAttemptAt
        +int attempt
    }

    class SideEffect {
        +Long id
        +SideEffectType type
        +Long paymentId
        +QueueStatus status
        +String claimToken
        +Instant lockedUntil
        +Instant nextAttemptAt
        +int attempt
    }

    class QueueStatus {
        <<enumeration>>
        PENDING
        PROCESSING
        RETRY
        DONE
        FAILED
        DEAD
    }

    class SideEffectType {
        <<enumeration>>
        PG_CANCEL
    }

    class ClaimableQueue~T~ {
        <<interface>>
        +claim(batch, lease) List~Claimed~
        +complete(id, claimToken) boolean
        +retryLater(id, claimToken, nextAttemptAt) boolean
        +fail(id, claimToken, reason) boolean
        +release(claimToken) int
    }

    class Claimed~T~ {
        +T item
        +String claimToken
        +Instant claimedAt
    }

    class CallbackWorker {
        +wake()
        +poll()
        -process(claimed)
    }

    class SideEffectWorker {
        +poll()
        -process(claimed)
    }

    class RecoveryWorker {
        +run()
    }

    class FailureClassifier {
        +classify(throwable) FailureKind
    }
    class FailureKind {
        <<enumeration>>
        TRANSIENT
        PERMANENT
    }
    class BackoffPolicy {
        +nextAttemptAt(attempt) Instant
    }

    class ReconciliationJob {
        +run(date) ReconciliationRun
    }
    class ReconciliationRun {
        +Long id
        +LocalDate targetDate
        +Instant startedAt
        +Instant finishedAt
    }
    class ReconciliationDiff {
        +Long runId
        +Long paymentId
        +DiffKind kind
        +DiffHandling handling
    }
    class DiffKind {
        <<enumeration>>
        ONLY_IN_PG
        ONLY_INTERNAL
        STATUS_MISMATCH
        AMOUNT_MISMATCH
    }
    class DiffHandling {
        <<enumeration>>
        AUTO_FIXED
        NEEDS_REVIEW
        RESOLVED
    }
    class SingleRunLock {
        <<interface>>
        +tryRun(name, maxDuration, block) boolean
    }

    PgCallbackController --> CallbackInbox : 저장만
    PgCallbackController ..> CallbackWorker : wake
    CallbackWorker --> ClaimableQueue
    SideEffectWorker --> ClaimableQueue
    ClaimableQueue ..> Claimed
    CallbackInbox --> QueueStatus
    SideEffect --> QueueStatus
    SideEffect --> SideEffectType
    CallbackWorker --> PgClient
    CallbackWorker --> PaymentApplier
    CallbackWorker --> FailureClassifier
    CallbackWorker --> BackoffPolicy
    SideEffectWorker --> PgClient
    SideEffectWorker --> PaymentApplier
    RecoveryWorker --> PaymentRepository
    RecoveryWorker --> PgClient
    RecoveryWorker --> PaymentApplier
    FailureClassifier ..> FailureKind
    ReconciliationJob --> SingleRunLock
    ReconciliationJob --> PgClient
    ReconciliationJob --> PaymentApplier
    ReconciliationJob ..> ReconciliationRun
    ReconciliationRun "1" --> "*" ReconciliationDiff
    ReconciliationDiff --> DiffKind
    ReconciliationDiff --> DiffHandling

    class PgClient {
        <<interface>>
    }
    class PaymentApplier
    class PaymentRepository {
        <<interface>>
    }
```

- 구현하면서 달라진 이름(4단계): `PgCallbackController`는 `CallbackController`, `CallbackInbox`와 `ClaimableQueue`는 `CallbackInboxRepository` 하나다(`claim`, `finish`). 부수효과 큐가 생기는 5단계에 공통 부분을 뽑는다. `FailureClassifier`와 `BackoffPolicy`는 따로 두지 않고 `CallbackWorker` 안의 분기와 식 한 줄이다. 완료·재시도·실패·포기는 `finish` 하나이고 선점 토큰이 일치할 때만 성공한다.
- 구현하면서 달라진 이름(5단계): `ClaimableQueue`는 테이블 이름을 받는 클래스 하나이고(`claim`, `finish`, `retryOrGiveUp`, `fail`) 수신함·부수효과 저장소가 하나씩 갖는다. 반납은 8단계에 넣는다. 포인트 이동(보류·확정·해제·환불)은 `PaymentPoints`가 맡고 `PaymentApplier`만 부른다. 환불 요청은 따로 클래스를 두지 않고 `PaymentService.requestCancel`이다.
- 구현하면서 달라진 이름(6단계): `ReconciliationJob`은 `ReconciliationService`(비교와 적용)와 `ReconciliationScheduler`(예약)로 나뉘었다. `SingleRunLock`은 `JobLock`이다.
- 수신함과 부수효과는 같은 선점 규칙을 쓴다. `ClaimableQueue`가 선점·완료·재시도·반납을 맡고, 완료류 메서드는 전부 선점 토큰을 받아 일치할 때만 성공한다.
- 워커 넷(`CallbackWorker`, `SideEffectWorker`, `RecoveryWorker`, `ReconciliationJob`)의 쓰기는 모두 `PaymentApplier`를 거친다.
- 단일 실행 잠금은 `ReconciliationJob`에만 건다. 나머지 워커는 겹쳐도 결과가 같게 만들었으므로 걸지 않는다.
- 구현하면서 달라진 것(13~14단계): `CallbackWorker`와 `SideEffectWorker`는 스레드 묶음인 `QueueDrainers`를 하나씩 갖는다. `wake()`와 폴링은 쉬는 스레드를 깨우기만 하고, 깨어난 스레드가 선점할 행이 없을 때까지 선점과 처리를 되풀이한다. 테스트가 부르는 `processOnce()`는 스레드를 깨우고 모두 끝날 때까지 기다린다. 스레드가 1개면 한 묶음씩, 2개 이상이면 한 건씩 선점한다(C-11, F-9).

---

## 5. payment-api: 벤더 라우팅

```mermaid
classDiagram
    direction LR

    class PgRouter {
        +selectForNewPayment() PgVendor
        +clientOf(vendor) PgClient
        +isCallable(vendor) boolean
    }

    class PgVendor {
        <<enumeration>>
        A
        B
    }

    class VendorProperties {
        +PgVendor vendor
        +String baseUrl
        +int weight
        +Duration connectTimeout
        +Duration readTimeout
    }

    class VendorHealthRegistry {
        +record(vendor, callOutcome, elapsed)
        +stateOf(vendor) HealthState
        +allowProbe(vendor) boolean
    }

    class VendorHealth {
        -slidingWindow
        -failureRateThreshold
        -slowCallRateThreshold
        -minOpenCondition Duration
        -waitInOpen Duration
        +HealthState state
    }

    class HealthState {
        <<enumeration>>
        CLOSED
        OPEN
        HALF_OPEN
    }

    class CallOutcome {
        <<enumeration>>
        SUCCESS
        BUSINESS_DECLINE
        FAILURE
    }

    class WeightedSelector {
        +pick(candidates) PgVendor
    }

    class VendorHealthEventRecorder {
        +record(vendor, from, to, reason)
    }

    class UnknownPaymentPolicy {
        <<interface>>
        +onNewRequestForSameOrder(existing) PolicyDecision
    }
    class WaitPolicy
    class RetryOtherVendorPolicy
    class PolicyDecision {
        <<enumeration>>
        RETURN_EXISTING
        FAIL_EXISTING_AND_CREATE_NEW
    }

    PgRouter --> VendorHealthRegistry
    PgRouter --> WeightedSelector
    PgRouter --> VendorProperties
    PgRouter ..> PgVendor
    VendorHealthRegistry "1" --> "*" VendorHealth
    VendorHealth --> HealthState
    VendorHealthRegistry ..> CallOutcome
    VendorHealthRegistry --> VendorHealthEventRecorder
    UnknownPaymentPolicy <|.. WaitPolicy
    UnknownPaymentPolicy <|.. RetryOtherVendorPolicy
    UnknownPaymentPolicy ..> PolicyDecision
    RetryOtherVendorPolicy --> PgRouter : 원래 벤더가 차단 중인지
    PaymentRequestService --> PgRouter : 새 결제의 벤더 선택
    PaymentRequestService --> UnknownPaymentPolicy
    PaymentFacade --> PgRouter : clientOf(payment.pgVendor)
    RecoveryWorker --> PgRouter : isCallable, clientOf
    SideEffectWorker --> PgRouter : isCallable, clientOf

    class PaymentRequestService
    class PaymentFacade
    class RecoveryWorker
    class SideEffectWorker
```

- 벤더를 고르는 곳은 `selectForNewPayment` 하나뿐이고, 새 결제를 만들 때만 불린다. 그 밖의 모든 호출은 결제에 기록된 벤더로 `clientOf`를 부른다.
- `CallOutcome.BUSINESS_DECLINE`(카드 거절)은 벤더의 건강과 무관하므로 실패로 세지 않는다(S-5).
- `VendorHealth`는 직접 구현한다. 라이브러리의 서킷 브레이커를 쓰면 "지속 시간 조건"(S-6)과 "가중치를 단계적으로 되돌리는 복귀"(S-9)를 넣기 어렵고, 판정 과정을 재서 보여 주는 것이 이 단계의 목적이기 때문이다.
- 구현하면서 달라진 이름(7-1단계): `PgRouter`는 `VendorRouter`(`pick`), `clientOf`는 `PgClients.get`이다. `VendorHealthRegistry`와 벤더별 `VendorHealth`는 `VendorHealth` 하나로 합쳤다(벤더별 상태는 안쪽에 둔다). `CallOutcome` 대신 `record(vendor, failed, elapsed)`로 받고, `VendorHealthEventRecorder`는 상태가 바뀔 때 불리는 콜백이다.
- 7-2단계: 정책은 `PendingPolicy`(설정 `ledger.pg.pending-policy`)이고 `PaymentService.retryOnOtherVendor` 가 처리한다. 포기한 PG 취소 기록(FAILED, DEAD)은 뒤늦은 승인이 확인되면 `SideEffectRepository.insertOrRearm` 으로 다시 실행 대상이 된다.
- 9단계: 콜백을 쌓아 두는 곳을 `CallbackIntake` 로 뺐다(`DbQueueCallbackIntake`, `KafkaCallbackIntake`). 콜백을 보고 무엇을 적용할지는 `CallbackResolver` 가 판단하고, DB 큐의 `CallbackWorker` 와 Kafka 의 `CallbackKafkaConsumer` 가 같이 쓴다.
- 8단계: `ServerInstance` 가 서버 이름(`ledger.instance-id`)과 종료 여부를 갖는다. 워커와 복구는 종료가 시작되면 새로 집지 않고, 선점해 둔 나머지를 `release` 로 돌려놓는다. 확인 단계(HALF_OPEN)는 실패 한 건이 아니라 단계의 실패율로 판정한다.
- 16단계: PG 호출을 기록하는 `PgCallRecorder`가 `BackgroundRateLimiter`를 갖는다. 호출한 쪽이 회원 요청이 아니면(워커, 복구) 벤더별로 초당 횟수만큼만 내보내고, 넘으면 차례를 기다린다(S-17). 기다린 시간은 PG 응답 시간에 넣지 않는다.
- 17단계: `ServerInstance`는 종료 신호를 받으면 `ledger.shutdown.drain-delay`만큼 기다린 뒤에 종료 여부를 켠다. 그동안 워커와 복구는 계속 돈다(Q-3).
- 가중치 0 은 대기 벤더다. 평소에는 받지 않고 다른 벤더가 모두 차단일 때만 받는다.
- 차단 중인 벤더의 수신함·부수효과 행은 `ClaimableQueue.release`로 선점을 반납한다. 시도 횟수를 되돌린다.
- 건강 상태는 서버 메모리에 둔다. 잃어도 결과가 같고(다시 관측하면 된다), 서버마다 달라도 결제마다 벤더가 기록돼 있어 정합성에 영향이 없다(X-13).

---

## 6. pg-mock

```mermaid
classDiagram
    direction LR

    class PgPaymentController {
        +approve(idempotencyKey, body)
        +cancel(transactionKey)
        +get(transactionKey)
        +findByMerchantPaymentId(merchantPaymentId)
        +settlements(date)
    }

    class PgAdminController {
        +putScenario(merchantPaymentId, steps)
        +putChaos(config)
        +putOutage(window)
        +putSettlementTamper(tamper)
        +putIdempotencyTtl(ttl)
        +resetFaults()
        +ledger()
    }

    class PgPaymentService {
        +approve(command) Outcome
        +cancel(transactionKey) Outcome
        +findByTransactionKey(transactionKey) Outcome
        +findByMerchantPaymentId(merchantPaymentId) Outcome
    }

    class FaultDecider {
        +decide(merchantPaymentId, operation) FaultPlan
        +chaosPlan(chaos, merchantPaymentId, operation, callCount)$ FaultPlan
    }

    class MockState {
        <<메모리>>
        +putScenario(merchantPaymentId, steps)
        +scenarioOf(merchantPaymentId) List~ScenarioStep~
        +nextCallCount(merchantPaymentId, operation) int
        +ChaosConfig chaos
        +OutageWindow outage
        +SettlementTamper settlementTamper
        +reset()
    }

    class ScenarioStep {
        +Operation operation
        +int onCall
        +FaultPlan plan
    }

    class ChaosConfig {
        +long seed
        +Map~ChaosFault, Double~ probabilities
    }

    class OutageWindow {
        +Instant startsAt
        +Instant endsAt
        +double affectedRatio
        +ResponseFault fault
        +long extraDelayMs
    }

    class FaultPlan {
        +ResponseFault responseFault
        +boolean processBeforeFault
        +long responseDelayMs
        +CallbackPlan callback
    }

    class ResponseFault {
        <<enumeration>>
        NONE
        DECLINE_LIMIT
        DECLINE_INVALID_CARD
        TIMEOUT
        SERVER_ERROR
    }

    class CallbackPlan {
        +int copies
        +long delayMs
        +boolean drop
    }

    class PgTransaction {
        +String transactionKey
        +String merchantPaymentId
        +long amount
        +PgTransactionStatus status
        +String idempotencyKey
        +Instant idempotencyExpiresAt
        +String callbackUrl
    }

    class PgTransactionStatus {
        <<enumeration>>
        APPROVED
        DECLINED
        CANCELED
    }

    class CallbackDispatcher {
        +schedule(transaction, eventType, plan)
    }

    class SettlementService {
        +daily(date) List~SettlementRow~
    }
    class SettlementTamper {
        +Map~String, Long~ amountOverrides
        +Set~String~ omittedTransactionKeys
        +List~SettlementRow~ extraRows
    }

    PgPaymentController --> PgPaymentService
    PgPaymentController --> SettlementService
    PgAdminController --> MockState
    PgPaymentService --> FaultDecider
    PgPaymentService --> CallbackDispatcher
    PgPaymentService --> PgTransaction
    FaultDecider --> MockState
    MockState --> ChaosConfig
    MockState --> OutageWindow
    MockState --> SettlementTamper
    FaultDecider ..> FaultPlan
    MockState "1" --> "*" ScenarioStep
    ScenarioStep --> FaultPlan
    FaultPlan --> ResponseFault
    FaultPlan --> CallbackPlan
    PgTransaction --> PgTransactionStatus
    CallbackDispatcher ..> CallbackPlan
    SettlementService --> MockState
```

- `OutageWindow`가 벤더 전체 장애(E-12, 영향 비율 1.0)와 부분 장애(E-13, 영향 비율 일부)를 만든다. 장애 구간 안에서는 각본과 확률보다 먼저 적용된다.
- `FaultDecider`는 각본이 있으면 각본을, 없으면 확률 설정을 따른다(M-9). 확률 모드의 난수는 시드, 가맹점 결제 ID, 호출 종류, 호출 순번으로 만들어, 요청 순서가 달라져도 같은 결제는 같은 장애를 받게 한다.
- `MockState`는 각본, 호출 횟수, 확률 설정, 장애 구간, 정산 불일치를 메모리에 둔다. 시험이 끝나면 버리는 설정이라 DB에 두지 않았다.
- 콜백 순서 역전(E-7)은 따로 만들지 않았다. 승인 콜백을 늦추는 각본(`CallbackPlan.delayMs`)과 취소를 이어 붙이면 취소 콜백이 먼저 도착한다.
- `FaultPlan.processBeforeFault`가 "처리하지 않고 타임아웃"(E-3)과 "처리한 뒤 타임아웃"(E-4)을 가른다.
- `PgTransaction` 테이블이 PG의 내부 장부다. 불변식 V4가 이것과 결제 서버의 기록을 비교한다.
- `SettlementTamper`는 정산 파일에만 불일치를 넣는다(E-11). 내부 장부는 건드리지 않는다.

---

## 7. 설계 메모

| 결정 | 고른 것 | 버린 대안과 이유 |
|---|---|---|
| 적용 경로 | 적용 함수 하나 | 경로마다 따로 반영: 경로 수만큼 멱등 규칙을 다시 만들어야 하고, 하나가 어긋나면 찾기 어렵다 |
| PG 결과 표현 | sealed 타입 (`Unknown` 포함) | 예외: 타임아웃을 catch에서 실패로 처리하는 실수가 쉽게 나온다 |
| 상태 전이 | 조건부 UPDATE | 엔티티를 읽어 바꾸고 저장: 읽은 뒤 바뀐 상태를 덮어쓴다 |
| 콜백 대기열 | DB 테이블과 선점 | 인메모리 큐: 서버가 죽으면 유실된다. 메시지 브로커: 저장과 발행을 맞추는 장치가 하나 더 필요하다 (8단계에서 비교) |
| 차감 방식 | 세 가지를 인터페이스 뒤에 | 처음부터 하나로 고정: 근거가 될 측정값이 없다 |
| 주기 작업 잠금 | 대사에만 | 모든 워커에 잠금: 잠금은 새기도 하므로 어차피 멱등해야 하고, 멱등하면 잠금이 필요 없다 |
| 벤더 전환의 대상 | 새 결제만 | 결과 모름 결제를 다른 벤더로 재전송: 원래 벤더가 승인해 둔 경우 두 곳에서 승인된다 |
| 전환 경로의 검증 | 평소에도 가중치대로 나눠 보냄 | 장애 때만 쓰는 대기 경로: 검증되지 않은 채 장애 순간에 처음 실행된다 |
| 건강 상태의 위치 | 서버 메모리, 서버마다 따로 | 공유 저장소: 장애 지점이 하나 늘고, 결제마다 벤더가 기록돼 있어 공유할 이유가 없다 |
| 건강 판정 구현 | 직접 구현 | 라이브러리 서킷 브레이커: 지속 시간 조건과 단계적 복귀를 넣기 어렵고 판정 과정을 재기 어렵다 |
