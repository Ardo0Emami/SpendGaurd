plugins {
    java
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.dependency.management)
}

group = "ai.spendguard"
version = providers.gradleProperty("appVersion").getOrElse("0.1.0-SNAPSHOT")

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

repositories { mavenCentral() }

dependencyManagement {
    imports {
        mavenBom(libs.modulith.bom.get().toString())
        mavenBom(libs.testcontainers.bom.get().toString())
    }
}

// Integration tests (real SQL Server via Testcontainers) live in their own source set.
sourceSets {
    create("integrationTest") {
        compileClasspath += sourceSets.main.get().output + sourceSets.test.get().output
        runtimeClasspath += sourceSets.main.get().output + sourceSets.test.get().output
    }
}
configurations["integrationTestImplementation"].extendsFrom(configurations.testImplementation.get())
configurations["integrationTestRuntimeOnly"].extendsFrom(configurations.testRuntimeOnly.get())

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-security")
    // Spring Data JDBC chosen over JPA: concurrency paths are native SQL (hints, applocks) via JdbcClient.
    implementation("org.springframework.boot:spring-boot-starter-data-jdbc")
    implementation("org.springframework.session:spring-session-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1") // Argon2 for Spring Security Argon2PasswordEncoder
    implementation("org.flywaydb:flyway-core")
    implementation(libs.flyway.sqlserver)
    implementation(libs.modulith.core)
    implementation(libs.springdoc.openapi)
    implementation(libs.logstash.encoder)
    runtimeOnly(libs.mssql.jdbc)

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.security:spring-security-test")
    testImplementation(libs.modulith.test)
    testImplementation(libs.archunit)
    testImplementation(libs.awaitility)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    "integrationTestImplementation"(libs.testcontainers.mssql)
    "integrationTestImplementation"(libs.testcontainers.junit)
    "integrationTestImplementation"("org.springframework.boot:spring-boot-starter-jdbc")
}

tasks.bootJar { archiveFileName = "app.jar" }
tasks.jar { enabled = false } // only the executable jar is produced

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = false
    }
}

val integrationTest = tasks.register<Test>("integrationTest") {
    description = "Integration + concurrency tests on a real SQL Server 2022 (Testcontainers, RCSI ON)."
    group = "verification"
    testClassesDirs = sourceSets["integrationTest"].output.classesDirs
    classpath = sourceSets["integrationTest"].runtimeClasspath
    shouldRunAfter(tasks.test)
    // Ryuk image is not always pullable on this workstation; the support class installs a shutdown hook instead.
    environment("TESTCONTAINERS_RYUK_DISABLED", "true")
    systemProperty("spendguard.repo-root", rootDir.parentFile.absolutePath)
    // Docker Desktop 29 rejects the API version docker-java defaults to (1.32); pin a supported one.
    systemProperty("api.version", "1.44")
    maxHeapSize = "1g"
}

// LLM evaluation suite (09, AC-09.8): deterministic fake provider; empty until the explanation module ships its @Tag("llm-eval") tests.
tasks.register<Test>("llmEvalTest") {
    description = "LLM evaluation suite with the deterministic fake provider (CI job llm-eval)."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("llm-eval") }
}
// the default unit run excludes it so it is not executed twice
tasks.test { useJUnitPlatform { excludeTags("llm-eval") } }

// `./gradlew build` = unit tests only; integration is an explicit gate (CI job `backend`).
tasks.named("check") { dependsOn(tasks.test) }
