# 테스트 규약

- 프레임워크: JUnit 5 + kotlin-test 단언. 테스트 이름은 백틱으로 쓴 한글 문장이고, 요구사항 ID 나 완료 기준 번호를 주석으로 남긴다.
- 통합 테스트는 `IntegrationTestSupport` 를 상속한다. 실제 PostgreSQL(Testcontainers)과 실제 pg-mock 프로세스를 쓴다. DB 와 PG 를 mock 하지 않는다.
- pg-mock 의 장애는 각본 모드(`pgScenario`)로만 낸다. 확률 모드는 테스트에 쓰지 않는다.
- 워커(복구, 콜백, 부수효과)는 테스트 설정에서 꺼 두고 `recoverOnce()`, `processOnce()` 를 직접 부른다. 주기·신호 경로만 워커를 켠 별도 클래스에서 확인한다.
- 워커의 기본 스레드 수는 3 이고 이때는 한 건씩 선점한다. 한 묶음을 선점해 둔 상태를 전제하는 테스트(종료 때 선점 반납 등)는 그 클래스에서 `ledger.callback.worker.concurrency=1` 로 고정한다.
- 동시성은 `runConcurrently` 로 실제 스레드를 겹친다. 시간을 기다려야 하는 조건(기한, 리스, 재시도 시각)은 sleep 대신 DB 의 시각 컬럼을 과거로 옮긴다.
- 돈이 움직이는 각본의 끝에는 `assertInvariantsHold()` 로 불변식 위반 0 을 확인한다.
- 측정은 `@Tag("benchmark")` 를 붙여 빌드에서 뺀다.
