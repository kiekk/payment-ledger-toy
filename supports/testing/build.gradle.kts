// 테스트 지원 전용 모듈. 기술 설정만 둔다.
// 도메인 타입과 API 요청·응답 타입은 넣지 않는다. 두 앱은 HTTP 계약만 공유한다.
plugins {
    `java-test-fixtures`
}

dependencies {
    testFixturesApi("org.springframework.boot:spring-boot-starter-jdbc")
    testFixturesApi("org.springframework.boot:spring-boot-starter-test")
    testFixturesApi("org.springframework.boot:spring-boot-testcontainers")
    testFixturesApi("org.testcontainers:testcontainers-junit-jupiter")
    testFixturesApi("org.testcontainers:testcontainers-postgresql")
}
