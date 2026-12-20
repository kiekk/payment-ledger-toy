plugins {
    id("org.springframework.boot")
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-kafka")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.flywaydb:flyway-database-postgresql")
    implementation("tools.jackson.module:jackson-module-kotlin")
    runtimeOnly("org.postgresql:postgresql")
    testImplementation("org.springframework.boot:spring-boot-starter-actuator-test")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
    testImplementation("org.springframework.boot:spring-boot-starter-jdbc-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation(testFixtures(project(":supports:testing")))
}

// 테스트는 pg-mock 을 코드로 의존하지 않고 빌드된 실행 파일을 별도 프로세스로 띄운다.
// 두 앱이 HTTP 계약만 공유한다는 원칙을 테스트에서도 지킨다.
tasks.withType<Test> {
    dependsOn(":apps:pg-mock:bootJar")
    systemProperty("pgmock.jar", rootProject.file("apps/pg-mock/build/libs/pg-mock-$version.jar").absolutePath)
}

// 측정은 빌드에 넣지 않는다. 숫자가 기계마다 달라 통과·실패 기준이 될 수 없다.
tasks.test {
    useJUnitPlatform { excludeTags("benchmark") }
}

// ./gradlew :apps:payment-api:benchmark
tasks.register<Test>("benchmark") {
    description = "빌드에서 뺀 측정과 시험(차감 방식, 벤더 장애, 서버 2대)을 돌린다. 결과는 build/reports/benchmark 에 남는다."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("benchmark") }
    // 서버 2대 시험은 결제 서버의 실행 파일도 별도 프로세스로 띄운다.
    dependsOn(tasks.bootJar)
    systemProperty("paymentapi.jar", tasks.bootJar.get().archiveFile.get().asFile.absolutePath)
    outputs.upToDateWhen { false }
    testLogging { showStandardStreams = true }
}
