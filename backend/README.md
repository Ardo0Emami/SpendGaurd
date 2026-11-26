# SpendGuard AI - Core API (backend)

Spring Boot 3.3 / Java 21 / Gradle (Kotlin DSL, wrapper, version catalog `gradle/libs.versions.toml`). Package root
`ai.spendguard` with one package per module: `platform`, `identity`, `policy`, `expense`, `assessment`, `review`,
`explanation`, `modelregistry`, `monitoring`, `audit`, `shared`. Boundaries (Spring Modulith `verify()` + ArchUnit) are tests,
see `ModularityTests` / `ArchitectureRulesTest`. Persistence is Spring `JdbcClient` (native SQL: lock hints and applocks are
part of the design); the schema is the Flyway migrations in `src/main/resources/db/migration` (V001-V012 Doc/04, V020 identity security tables, V030 revision workflow columns).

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
| `MigrationIT` | bootstrap script + 14 migrations apply on a clean database; table matrix is exact; reference data; append-only / immutability triggers; `DENY UPDATE/DELETE` for `spendguard_app`; composite tenant FKs; read-only login cannot read hashes |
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

## Deterministic workflow (P4)

Modules `policy`, `expense`, `assessment` (deterministic part) and `review`; migration `V030` adds the resubmission columns of `expense_revision`
(`clarification_response`, `material_change`, `changed_fields_json`).

| Area | Endpoints (under `/api/v1/tenants/{t}`) | Code |
|---|---|---|
| Categories | `GET/POST categories`, `PUT categories/{code}` (the code is the id; `version` is a derived opaque hash) | `policy.internal.Category*` |
| Policies | `policies`, `policies/{id}`, `versions`, full-replacement `PUT versions/{v}`, `rules` (POST/PUT/DELETE), `DELETE versions/{v}` (drafts), `POST .../publish` (applock `policy-publish:{id}`, D18 codes, unique-index/trigger race mapped to `POLICY_VERSION_OVERLAP`) | `policy.internal.Policy*` |
| Engine | `PolicyEvaluator` (pure, hashes), `PolicyVersionResolver` (version by transaction date, unit-tested `pick`) | `policy` |
| Expenses | `POST/GET expenses`, `GET/PUT expenses/{id}`, `POST .../submit` (IK required), `GET .../revisions[/{n}]` | `expense.internal.*` |
| Assessments | `GET .../revisions/{n}/assessments` (bundle + `evidenceToken`), `/policy`, `/duplicate`; ML part through `MlAssessmentQuery` | `assessment.*`, `review.internal.ReviewController` |
| Review | `GET review-queue`, `POST/GET expenses/{id}/decisions`, `POST/GET .../revisions/{n}/feedback`, `GET expenses/{id}/history` | `review.internal.*` |

* `DeterministicAssessmentService.assessOnSubmit` (MANDATORY tx) writes policy + duplicate assessments (duplicate match key applock) inside the submit
  transaction; `MlAssessmentScheduler.scheduleInitial` is called in the same transaction.
* `shared.idempotency.IdempotencyService` implements Doc/10 section 1.2 (scope, request hash, 24 h, replay header, row inserted first and completed last in
  the command transaction). `SUBMIT` and optional `CREATE_EXPENSE` use it; ML retry/reassess can reuse it.
* `DecisionService`: revision lock first, evidence token recheck, acknowledgements under the lock, conditional update through `ExpenseStateTransitions`,
  immutable `observed_evidence_json`; DENIED / CONFLICT / acknowledgement failures are audited independently after the rollback.
* `shared.fault.FaultInjector` (no-op in production, `NoFaults`) exposes the named points of Doc/07 section 9.3.

Test support added: `WorkflowFx` (policies, org units, expense/decision request builders), `MlSim` (completes the active ML row), `TestMlPorts`
(`@TestConfiguration`, `@ConditionalOnMissingBean` stand-ins for `MlAssessmentScheduler` / `MlAssessmentQuery`, imported by `ApiIntegrationTest`),
`TestFaults.Armed` (armed `FaultInjector`), `ApiClient.postWithHeaders`.
New suites: `PolicyAdminIT`, `PolicyAssessmentIT`, `ExpenseWorkflowIT`, `DuplicateIT`, `ReviewIT`, `AuditAtomicityIT`; unit: `PolicyEvaluatorTest`, `MerchantNormalizerTest`.

## ML orchestration, model registry and monitoring (P4)

Packages: `modelregistry` (registry + `ModelVerifier` port), `assessment.ml` (scheduler, evidence bundle builder, ML client, outbox worker, retry/reassess,
ML read model), `monitoring.internal` (summary / drift / attempts / ops overview). Everything below is covered by integration tests on the real
SQL Server with a JDK `HttpServer` stub of the ML service (`MlStub`), plus one tagged suite against the real Python service.

| Piece | Behaviour |
|---|---|
| `MlAssessmentScheduler` (`MlScheduler`) | in the caller's submit tx (`MANDATORY`): ACTIVE model pinned on a PENDING row + outbox task, or `UNAVAILABLE / NO_ACTIVE_MODEL` with a null model and no task |
| `EvidenceBundleBuilder` | `evidence-v1` per 08 3.4: tenant-scoped, latest submitted revision per other expense strictly before `asOf` (= `submitted_at` truncated to the second, the wire resolution), never drafts, never the scored expense; caps 300/500, canonical JSON + SHA-256 (byte-equal to the Python service's `evidenceHash`, asserted in `RealMlServiceIT`) |
| `MlClient` | bearer `spendguard.ml.service-token` (env `SPENDGUARD_ML_SERVICE_TOKEN`), connect 2 s / read 10 s, no client retries, error mapping exactly 08 5.3.1 (`MlClient.classify`), response re-validation (`MODEL_MISMATCH`, `ML_INVALID_RESPONSE`) |
| `OutboxWorker` | claim -> bundle (no tx) -> call (no tx) -> completion tx: revision lock, `ml_assessment` lock, fenced task update, attempt row, assessment update, terminal audit (`ML_ASSESSMENT_SUCCEEDED/FAILED/UNAVAILABLE`, system actor). Ignores tenant suspension (D15). Reaper: expired leases -> PENDING, at max attempts -> DEAD / `WORKER_ABANDONED` and the assessment -> `UNAVAILABLE` under the revision lock (driven by the DEAD tasks, so a crash in between self-heals). Timers in `OutboxScheduler`, off with `spendguard.outbox.enabled=false` (the `test` profile) |
| Retry / reassess | `POST .../assessments/ml/{id}/retry`, `POST .../assessments/ml/reassessments`, `GET .../assessments/ml?includeAttempts=`; REVIEWER only, `Authorizer.assertNotOwnExpense`; full D14 matrix in `MlAssessmentRepository` under the revision lock; `Idempotency-Key` (16-64 chars) through `IdempotencyStore` over `idempotency_record` (row inserted first inside the tx, so a concurrent duplicate replays) |
| Registry | `GET/POST /platform/models`, `GET /platform/models/{id}`, `POST .../activate`, `POST .../retire`, tenant read `GET {t}/models`. Activation verifies through the ML service `/verify` (no tx), then retires the previous ACTIVE and activates in one tx; `UX_model_version_one_active` guarantees one ACTIVE |
| Monitoring | `GET {t}/monitoring/summary|drift|inference-attempts`, `GET /platform/ops/overview` (aggregates only). Cohort = SUCCEEDED by `completed_at` in `[from,to)` per model incl. superseded rows (D16); nearest-rank percentiles; zero denominators are `null` + `UNAVAILABLE`; PSI (`monitoring.Psi`, unit-tested against `spendguard_features.reference.psi`) vs `metadata.referenceDistribution`, `INSUFFICIENT_DATA` below 200 current rows or 1000 reference rows |

Test suites (`integrationTest`): `MlOrchestrationIT`, `MlRetryReassessIT`, `EvidenceBundleIT`, `ModelRegistryIT`, `MonitoringIT` (reconciliation AC-10.4, zero
feedback AC-10.2, controlled `amount_scale` shift AC-10.3, failed inference not success AC-10.5) and `RealMlServiceIT` (`@Tag("real-ml")`: image
`spendguard/ml-service:dev` with the trained artifact bind-mounted; set `-Dspendguard.ml-artifacts=<dir containing hgb-2026.11.1/>` or env `ML_ARTIFACTS_DIR`; it is
skipped, not failed, when image or artifact are missing). Test helpers: `MlTestSupport` (models, expenses, idempotent POST), `MlStub`.
Known limit: `expectedVersion` on model activate/retire is accepted but ignored (`model_version` has no row version).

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
