# SpendGuard AI - Core API (backend)

Spring Boot 3.3 / Java 21 / Gradle (Kotlin DSL, wrapper, version catalog `gradle/libs.versions.toml`). Package root
`ai.spendguard` with one package per module: `platform`, `identity`, `policy`, `expense`, `assessment`, `review`,
`explanation`, `modelregistry`, `monitoring`, `audit`, `shared`. Boundaries (Spring Modulith `verify()` + ArchUnit) are tests,
see `ModularityTests` / `ArchitectureRulesTest`. Persistence is Spring `JdbcClient` (native SQL: lock hints and applocks are
part of the design); the schema is the Flyway migrations in `src/main/resources/db/migration` (V001-V012 Doc/04, V020 identity security tables).

## Prerequisites

- JDK 17+ on the PATH only to start the wrapper; Gradle provisions the **Java 21 toolchain** itself (foojay resolver).
- Docker for the integration tests (real `mcr.microsoft.com/mssql/server:2022-latest`; never H2).

## Commands (run from `backend/`)

| Command | What it does |
|---|---|
| `./gradlew build` | compile, unit tests (money, ids, problem details, correlation id, config, Modulith, ArchUnit), boot jar |
| `./gradlew integrationTest` | SQL Server concurrency + schema suites and the application smoke test (Testcontainers) |
| `./gradlew integrationTest --tests 'ai.spendguard.db.OutboxClaimIT'` | one suite (the D2 gate) |
| `./gradlew llmEval` | LLM evaluation suite E01-E32 with the fake provider (JUnit XML + markdown in `build/reports/llm-eval`) |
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
| `MigrationIT` | bootstrap script + 13 migrations apply on a clean database; table matrix is exact; reference data; append-only / immutability triggers; `DENY UPDATE/DELETE` for `spendguard_app`; composite tenant FKs; read-only login cannot read hashes |
| `AuthSessionIT` | login/logout, session fixation, cookie flags, idle + absolute timeout, CSRF, lockout, enumeration, password change, Argon2id rehash (SEC-AUTH-*, SEC-CSRF-*) |
| `TenantIsolationIT` | 404 for foreign/unknown tenants and ids across get/update/list/search, vertical escalation, suspension, deactivation, role removal, no tenant credential reset, composite FKs (SEC-TEN-*, SEC-AUTHZ-*) |
| `InvitationIT` | invitation lifecycle: uniform responses, NEW/EXISTING redemption, takeover prevention, single use, expiry, reissue, revoke, 5-failure lock, concurrent redemption (SEC-INV-*) |
| `MembershipAdminIT` | last-admin rule (sequential + concurrent), scope limits, privilege-change audit, filters/paging, org-unit tree |
| `PlatformIT` | tenant create/list/get/patch/suspend/activate (audited, immutable fields), platform admins, credential setup and reset |
| `AuditIT` | append-only DENY, no write routes, atomic audit, independent DENIED/CONFLICT, admin vs auditor scoping, cursor paging, expense journey |
| `LogRedactionIT` | canary passwords, tokens, session/CSRF values and emails absent from logs and audit rows; no stack traces in problem bodies |
| `BootstrapApiIT` | first platform admin over HTTP: wrong token 401, 20 concurrent bootstraps give one 201 and 19 x 404, last platform admin protected (own database) |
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

## Identity, tenancy and audit (P3)

Request pipeline (Doc/03 section 6.1, Doc/05 section 5): `CorrelationIdFilter` -> Spring Session JDBC -> `SessionGuardFilter` (absolute 8 h
timeout, fresh account read) -> CSRF (cookie `XSRF-TOKEN` echoed in `X-XSRF-TOKEN`) -> authorization -> `TenantAccessFilter` (path tenant, fresh
membership + tenant status + roles on every request, 404 / `TENANT_SUSPENDED`) / `PlatformAdminFilter`. Controllers get the tenant from
`TenantContext.current()` and the user from `CurrentUser.current()` (package `shared.security`), never from the URL or body.

Authorization for new endpoints (later phases): inject `Authorizer` (shared kernel) and call `authz.require(Permission.X)` after the resource was
looked up in scope (not found = 404 first, missing permission = 403, audited as an independent DENIED event). `Permission` is the full 05 section 6.3
matrix (`PermissionMatrixTest` compares it with the document table). Self-review: `Authorizer.assertNotOwnExpense(actorUserId, ownerUserId)`
throws 403 `SELF_REVIEW_FORBIDDEN`. Offset/cursor helpers: `Params` (unknown parameters, size clamp, sort allow-list), `PageResponse`, `CursorCodec`.

Audit: inject `AuditService`; `record(entry)` joins the caller's transaction, `recordIndependent(entry)` commits on its own connection (DENIED /
CONFLICT / FAILURE). Payloads go through the `Redactor` allow-list per `resource_type`; new resource types must be added to `Redactor.ALLOWED`.
`GET {t}/audit-events` (TENANT_ADMIN: administrative types only, AUDITOR: all) and `GET {t}/expenses/{id}/audit-events` (AUDITOR only, drafts hidden)
read `audit_event` generically (`expense_id`, `revision_no`).

Configuration: `spendguard.security.*` (Argon2id memory/iterations/parallelism, hash concurrency, lockout thresholds; the `test` profile lowers the Argon2
cost and raises the per-IP limit), `spendguard.bootstrap.email` / `token-sha256` (env `SPENDGUARD_BOOTSTRAP_EMAIL`, `SPENDGUARD_BOOTSTRAP_TOKEN_SHA256`; blank
= bootstrap endpoint closed), session cookie `SG_SESSION`.

Applock rule: `sp_getapplock` must be issued inside an already-open transaction (mssql-jdbc does not start an implicit transaction on `EXEC`, result -999
otherwise); `Applock.tryExclusive` opens it first.

## Test support for API-level integration tests

`ai.spendguard.support` (integrationTest source set):

- `ApiIntegrationTest`: extend it to get the whole app on a random port against the real database `sg_api` (RCSI asserted before each test); one shared Spring context.
- `TestFixtures fx`: `fx.tenant()`, `fx.member(tenant, AppRole...)` (ACTIVE membership with roles and a known password), `fx.user()`, `fx.platformAdmin()`,
  `fx.addMembership(...)`, `fx.invite(adminClient, tenant, email, roles...)`, `fx.suspend/activate(platformClient, tenant)`, `fx.path(tenant, "/suffix")`.
- `ApiClient`: one simulated browser (real HTTP, cookie jar, CSRF echo). `ApiClient c = fx.login(user);` then `c.get/post/put/patch/delete(path[, body])` returns
  `Response` (`status()`, `code()`, `json("a","b")`, `node(...)`, `header(...)`); `postNoCsrf` / `postWithCsrf` control the CSRF header.

```java
class MyIT extends ApiIntegrationTest {
    @Test void reviewerSeesQueue() {
        TenantFx t = fx.tenant();
        ApiClient reviewer = fx.login(fx.member(t, AppRole.REVIEWER));
        assertThat(reviewer.get(fx.path(t, "/review-queue")).status()).isEqualTo(200);
    }
}
```
Add seeding methods for new tables (expenses, policies, ...) to `TestFixtures`; `Fixtures` (db package suites) already has raw expense rows.

## Explanation module and LLM (Doc/09)

Package `ai.spendguard.explanation`: `core` (snapshot-v1 builder with C3 escaping and canonical SHA-256, `Rules` = finding catalogue, `FactRenderer` =
server-rendered facts and the deterministic evidence summary, `PromptBuilder`, versioned `prompts/*` resources pinned by a unit test), `gate`
(`OutputValidator`, checks G1-G9), `provider` (port, `fake`, `disabled`, `claude` over the official `com.anthropic:anthropic-java`), `service`
(use cases, JDBC repository, rate limiter, REST controller). Rows in `explanation` are insert-only; currentness (`current`, `stale`, `staleReason`) is
derived on read from the latest submitted revision and the snapshot hash recomputed from the persisted assessments. No idempotency key: duplicates are
absorbed by the snapshot-hash cache and in-process single-flight.

| Endpoint | Permission | Notes |
|---|---|---|
| `POST {t}/expenses/{id}/revisions/{n}/explanations` | `EXPLANATION_GENERATE` (REVIEWER, not own expense) | 201 new row (GENERATED, WITHHELD or UNAVAILABLE), 200 cache hit, 409 `REVISION_NOT_CURRENT`, 429 `EXPLANATION_RATE_LIMITED` / `EXPLANATION_BUDGET_EXCEEDED`; empty body only |
| `GET .../revisions/{n}/explanations`, `.../explanations/current`, `GET {t}/explanations/{id}` | `EXPLANATION_READ` (REVIEWER, AUDITOR) | `rawOutput` only with `EXPLANATION_RAW_READ` (AUDITOR) |
| `GET .../revisions/{n}/evidence-summary` | `EVIDENCE_READ` (not EMPLOYEE) | `{items:[{evidenceRef, fact}]}`, always available |

Configuration: `spendguard.llm.provider` = `fake` (default, deterministic test provider) | `claude` | `disabled`; `spendguard.llm.attempt-timeout` (12 s),
`max-attempts` (2), `backoff` (1 s), `provider-budget` (28 s), `spendguard.explanation.deadline` (35 s), `spendguard.llm.model` or
`spendguard.explanation.claude.model` (default `claude-sonnet-5-5`; the model id returned by the API is stored). The key is read from the environment
variable `ANTHROPIC_API_KEY` only (never logged, stored or returned); without it the result is `UNAVAILABLE` / `MISSING_CREDENTIALS`.
`spendguard.explanation.claude.allowed-tenant-slugs` (default `maple`, `demo`) is the egress allowlist: other tenants get `UNAVAILABLE` /
`PROVIDER_NOT_PERMITTED_FOR_TENANT` and nothing is sent. Limits: `spendguard.explanation.limits.*` (5 per user and 20 per tenant per minute, 4
concurrent provider calls, 200 000 tokens per tenant per day). `spendguard.explanation.fake.mode` (test-only defect modes) is refused by the `prod` profile.

Notes: forced `tool_choice` and `temperature` are rejected by `claude-sonnet-5-5`, so the adapter uses `tool_choice=auto` with a strict tool and the
system prompt rule "respond only by the tool" (`claude.force-tool-choice=true` restores forcing for models that accept it); no sampling parameter is sent.
Migration V050 widens `CK_explanation_output` so a WITHHELD row keeps the raw output for the AUDITOR.
`MlAssessmentQuery` is injected optionally: without an implementation the ML section reads as `UNAVAILABLE` (`NO_ML_ASSESSMENT`); the integration tests
bring a stand-in (`MlAssessmentTestConfig`) that yields to the real bean.

### LLM tests

| Command | What |
|---|---|
| `./gradlew test` | unit tests: snapshot/hash/escaping, fact rendering, gate G1-G9, Claude adapter retry/budget policy against a fake transport, request shape |
| `./gradlew llmEval` | deterministic contract suite E01-E32 (`@Tag("llm-eval")`); JUnit XML in `build/reports/llm-eval/junit`, `llm-eval-report.md` beside it. E15, E18, E30, E31 are integration-level and show as SKIPPED here (they run in `ExplanationEvalIT`) |
| `./gradlew integrationTest --tests 'ai.spendguard.explanation.*'` | access control, wire shape, cache, single-flight, currentness, final-transaction recheck, rate limits, provider guards |
| `./gradlew liveLlm` | `@Tag("live-llm")`: a real call; skipped (not passed) unless `ANTHROPIC_API_KEY` is set; non-deterministic, never a CI gate |
