plugins {
    id("org.springframework.boot") version "4.2.1"
    id("io.spring.dependency-management") version "1.1.6"
    kotlin("jvm") version "1.9.25"
    kotlin("plugin.spring") version "1.9.25"
    kotlin("plugin.jpa") version "1.9.25"
}

group = "com.ticketrush"
version = "0.0.1-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    // 웹/검증
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-validation")

    // 영속성 (좌석/예약/결제처럼 정합성이 중요한 데이터)
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    runtimeOnly("org.postgresql:postgresql")

    // 스키마 마이그레이션 (docs/adr/0010). PostgreSQL 지원은 Flyway 10부터 별도 모듈이다.
    implementation("org.flywaydb:flyway-core")
    runtimeOnly("org.flywaydb:flyway-database-postgresql")

    // Redis (대기열 ZSET, 추후 좌석 선점 TTL/분산 락에 사용 예정)
    implementation("org.springframework.boot:spring-boot-starter-data-redis")

    // 인증 (1단계: 회원가입/로그인 + JWT)
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("io.jsonwebtoken:jjwt-api:0.12.6")
    runtimeOnly("io.jsonwebtoken:jjwt-impl:0.12.6")
    runtimeOnly("io.jsonwebtoken:jjwt-jackson:0.12.6")

    // 관측성: Actuator(health·prometheus), Micrometer Prometheus 지표, JSON(구조화) 로그
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    runtimeOnly("io.micrometer:micrometer-registry-prometheus")
    implementation("net.logstash.logback:logstash-logback-encoder:8.0")

    // Kotlin 연동
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("org.jetbrains.kotlin:kotlin-reflect")

    // 테스트
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.security:spring-security-test")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict")
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
    // 캐시된 테스트 컨텍스트마다 커넥션 풀(10개)이 남는다. PostgreSQL 기본 한도(100개)를 넘지 않게 오래된 컨텍스트부터 닫는다.
    systemProperty("spring.test.context.cache.maxSize", "6")
    // 캐시된 다른 컨텍스트의 주기 작업이 같은 DB의 결제를 먼저 확인하지 않게 한다. 확인은 테스트에서 직접 부른다.
    systemProperty("payment.unknown-sweep-interval-ms", "3600000")
}
