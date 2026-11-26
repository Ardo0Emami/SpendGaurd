# SpendGuard AI - Core API (backend)

Spring Boot 3.3 / Java 21 / Gradle (Kotlin DSL, wrapper, version catalog `gradle/libs.versions.toml`). Package root
`ai.spendguard` with one package per module: `platform`, `identity`, `policy`, `expense`, `assessment`, `review`,
`explanation`, `modelregistry`, `monitoring`, `audit`, `shared`. Boundaries (Spring Modulith `verify()` + ArchUnit) are tests,
see `ModularityTests` / `ArchitectureRulesTest`. Persistence is Spring `JdbcClient` (native SQL: lock hints and applocks are
part of the design); the schema is the Flyway migrations in `src/main/resources/db/migration` (V001-V012, Doc/04).

## Prerequisites

- JDK 17+ on the PATH only to start the wrapper; Gradle provisions the **Java 21 toolchain** itself (foojay resolver).
- Docker for the integration tests (real `mcr.microsoft.com/mssql/server:2022-latest`; never H2).

## Commands (run from `backend/`)

| Command | What it does |
|---|---|
| `./gradlew build` | compile, unit tests (money, ids, problem details, correlation id, config, Modulith, ArchUnit), boot jar |
| `./gradlew integrationTest` | SQL Server concurrency + schema suites and the application smoke test (Testcontainers) |
| `./gradlew integrationTest --tests 'ai.spendguard.db.OutboxClaimIT'` | one suite (the D2 gate) |
| `./gradlew llmEvalTest` | LLM evaluation suite with the fake provider (empty until the explanation module lands) |
| `python3 ../scripts/assert_gate_reports.py build/test-results/integrationTest` | CI gate: the required suites ran, 0 skipped |
| `./gradlew bootRun` | run locally (profile `local`; needs the compose SQL Server, see below) |

Integration test notes (this workstation): the `integrationTest` task disables Ryuk (`TESTCONTAINERS_RYUK_DISABLED=true`;
the Ryuk image is not always pullable) - the support class stops the container in a JVM shutdown hook instead - and pins
`api.version=1.44` because Docker Desktop 29 rejects the API version docker-java uses by default. The local SQL Server
image is used as is; nothing is pulled when it is present.

## Test suites

| Suite | Proves |
|---|---|
| `OutboxClaimIT` | production claim SQL `UPDLOCK, READPAST, READCOMMITTEDLOCK` runs under RCSI; two claimers over 1,000 iterations get disjoint sets and lose no rows; a claimer holding its tx open does not block the other; reaper resets expired leases / `DEAD` at max attempts; a stale worker is fenced (0 rows) |
| `RevisionLockIT` | `SELECT ... FROM expense_revision WITH (UPDLOCK, READCOMMITTEDLOCK)` blocks a concurrent ML completion until the decision commits; the decision keeps the ML state it observed; 200 reassess-vs-decision and 200 retry-vs-decision runs with 0 deadlock victims |
| `BootstrapConcurrencyIT` | C1: `sp_getapplock` (transaction owner) + `READCOMMITTEDLOCK` check: 20 concurrent bootstraps give exactly one admin (10 rounds); a control without the applock creates two |
| `DuplicateApplockIT` | an applock on the duplicate match key serializes identical submissions: exactly the later committer is flagged (50 iterations); a control without it flags neither |
| `MigrationIT` | bootstrap script + 12 migrations apply on a clean database; table matrix is exact; reference data; append-only / immutability triggers; `DENY UPDATE/DELETE` for `spendguard_app`; composite tenant FKs; read-only login cannot read hashes |
| `AppSmokeIT` | the application boots against the real DB (Flyway as owner, runtime as `spendguard_app`, Spring Session JDBC), health, problem+json 401/403 |

Every DB suite asserts `sys.databases.is_read_committed_snapshot_on = 1` first.

## Database logins

`deploy/db/bootstrap.sql` (run by the compose `db-init` service, and by the tests) creates the database with
`READ_COMMITTED_SNAPSHOT ON` and the logins `spendguard_owner` (DDL/Flyway), `spendguard_app` (runtime, restricted by
migration V011) and `spendguard_readonly`. The core API runs Flyway with the owner login
(`SPRING_FLYWAY_USER/PASSWORD`) and serves requests with the app login (`SPRING_DATASOURCE_USERNAME/PASSWORD`).

## Run locally

```bash
cp ../.env.example ../.env            # then replace the CHANGE_ME values
docker compose --env-file ../.env -f ../deploy/docker-compose.yml up -d sqlserver
docker compose --env-file ../.env -f ../deploy/docker-compose.yml up db-init
SPRING_PROFILES_ACTIVE=local ./gradlew bootRun   # defaults match the local passwords of application-local.yml
```

Profiles: `local` (pretty logs, fake LLM), `test`, `demo` (compose default, JSON logs), `prod` (no credential defaults, Secure
cookie, `StartupConfigValidator` refuses `fake` LLM / insecure cookie / demo reset). Configuration keys are `spendguard.*`
(Doc/03 section 16/16.1, `SpendGuardProperties`); timeout ordering is validated at startup.

## Container image

`docker build -t spendguard/core-api backend` (multi-stage, layered jar, non-root UID 10001, internal readiness probe on 8082).
Full stack: see `deploy/docker-compose.yml` (sqlserver, db-init, core-api, ml-service, gateway).
