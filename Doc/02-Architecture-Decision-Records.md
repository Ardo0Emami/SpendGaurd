# SpendGuard AI — Architecture Decision Records

**Status:** 1.0-rc1 (candidate baseline) · **Version:** 1.0-rc1 · **Date:** 2026-11-25
**Parent:** [01-Architecture-Overview.md](01-Architecture-Overview.md) (canonical summary table in section 4). This document expands each decision. All ADRs are **Accepted** as of this version unless stated otherwise. Where an ADR was amended by the design baseline decisions D1-D18 ([01 section 12](01-Architecture-Overview.md)), an **Amendment 1.0-rc1** paragraph states the change; section 12 wins on any difference.

Related detail: [03 Backend](03-Backend-Component-Design.md) · [04 Data Model](04-Data-Model.md) · [05 Security](05-Security-and-Tenancy.md) · [06 Policy/Duplicate](06-Policy-Engine-and-Duplicate-Detection.md) · [07 Lifecycle](07-Expense-Lifecycle-and-Review-Workflow.md) · [08 ML](08-ML-Pipeline-and-Inference.md) · [09 LLM](09-LLM-Explanation-Design.md) · [10 API](10-API-Specification.md) · [11 Frontend](11-Frontend-Design.md) · [12 Deployment](12-Deployment-DevOps-Observability.md) · [13 Testing](13-Testing-Strategy-and-Traceability.md)

## Index

| ADR | Title |
|---|---|
| [001](#adr-001) | Modular monolith plus one Python ML service |
| [002](#adr-002) | Java 21, Spring Boot 3, Gradle |
| [003](#adr-003) | SQL Server 2022, Flyway, Spring Data JPA plus native SQL |
| [004](#adr-004) | Server-side sessions, CSRF, Argon2id local credentials |
| [005](#adr-005) | Tenant in URL path, per-request membership check |
| [006](#adr-006) | 404 for out-of-scope resources, 403 for missing permission |
| [007](#adr-007) | Synchronous deterministic assessment, asynchronous ML via transactional outbox |
| [008](#adr-008) | Relational policy rules with wildcard dimensions |
| [009](#adr-009) | Money as DECIMAL(19,4) plus ISO-4217, no FX |
| [010](#adr-010) | Optimistic concurrency and idempotency keys |
| [011](#adr-011) | Append-only audit in the same transaction |
| [012](#adr-012) | Stateless tenant-blind ML service fed by evidence bundles |
| [013](#adr-013) | Three ML model candidates, temporal split, honest selection |
| [014](#adr-014) | Model registry in the database, hash-verified artifacts |
| [015](#adr-015) | LLM behind a port, structured output, validation gate |
| [016](#adr-016) | Deterministic evidence summary always available |
| [017](#adr-017) | React, TypeScript, Redux Toolkit, MUI |
| [018](#adr-018) | Docker Compose as verified delivery path |
| [019](#adr-019) | Monorepo |
| [020](#adr-020) | Observability: JSON logs, correlation id, persisted attempts |
| [021](#adr-021) | Opaque rowversion token as the concurrency version on the wire |
| [022](#adr-022) | Deterministic assessments inside the submit transaction |
| [023](#adr-023) | Duplicate detection serialized with `sp_getapplock` |
| [024](#adr-024) | LLM egress guard: synthetic-tenant allowlist |
| [025](#adr-025) | Revision lock protocol and evidenceToken (D1) |
| [026](#adr-026) | Structured, semantically constrained explanations (D3) |
| [027](#adr-027) | Derived explanation currentness (D4) |
| [028](#adr-028) | Tenant-scoped invitations (D5) |
| [029](#adr-029) | One active ML assessment per revision (D14) |
| [030](#adr-030) | Single-owner documentation rule (12.1) |

---

<a id="adr-001"></a>
## ADR-001 — Modular monolith plus one Python ML service

**Context.** A financial state change must be atomic with its audit record (AC-11.3) and with idempotency/outbox bookkeeping (AC-04.3, AC-08.5). The workflow couples tenancy, policy, expense, review and audit tightly. ML needs Python (scikit-learn) and the training/serving code must be identical (AC-08.2). The brief rewards a "smaller, reliable, explainable" system (requirements section 9).

**Decision.** One deployable Spring Boot application organised as a modular monolith (modules: platform, identity, policy, expense, assessment, review, explanation, modelregistry, monitoring, audit, shared). Module boundaries are package-based and verified by Spring Modulith plus ArchUnit in CI. One additional container: a stateless Python FastAPI inference service.

**Alternatives considered.**
- Microservices per domain: needs distributed transactions or sagas for state+audit; far higher ops cost; no benefit at MVP scale.
- Scoring in Java via ONNX: removes a container but breaks training/serving code identity and weakens AC-08.2.
- Single process including Python (e.g., Jython/GraalPy): immature for scikit-learn.

**Consequences.**
- (+) Single local DB transaction covers state + audit + outbox. Simple local run and CI.
- (+) Boundaries still enforced, so a module can be extracted later.
- (-) One deployable: a defect in one module can affect all; mitigated by tests and module verification.
- (-) Discipline needed to avoid cross-module repository access; enforced mechanically.

**Requirements addressed.** AC-11.3, AC-04.3, AC-08.2, AC-08.4, NFR-02, NFR-04, NFR-05.

---

<a id="adr-002"></a>
## ADR-002 — Java 21, Spring Boot 3.x, Gradle (Kotlin DSL)

**Context.** The brief names Java/Spring Boot as a candidate stack; the platform needs mature security, declarative transactions, validation, scheduling and test support.

**Decision.** Java 21 (LTS, records, sealed types, pattern matching) with Spring Boot 3.x, Spring Security, Spring Session JDBC, Spring Data JPA, Spring Modulith, Gradle Kotlin DSL, JUnit 5, Testcontainers.

**Alternatives considered.** Node/NestJS (weaker transaction and security conventions for this domain); Kotlin (adds a language with no requirement driving it); Maven (equivalent; Gradle chosen for build-time speed and version catalogs).

**Consequences.**
- (+) First-class method security, `@Transactional`, `ProblemDetail` (RFC 9457) support.
- (+) Sealed types model closed vocabularies (states, outcomes) with exhaustive `switch`.
- (-) Heavier runtime footprint than Node; acceptable.

**Requirements addressed.** NFR-01, NFR-02, NFR-05, AC-N05.

---

<a id="adr-003"></a>
## ADR-003 — SQL Server 2022, Flyway, Spring Data JPA plus native SQL

**Context.** Needed: `rowversion` for optimistic concurrency, filtered unique indexes (one ACTIVE model, unique published policy effective dates), composite tenant FKs, DENY permissions for audit immutability, `UPDLOCK/READPAST` hints for the outbox.

**Decision.** SQL Server 2022 (Developer edition in Docker). Schema owned by Flyway versioned migrations. JPA for aggregates; native SQL / `JdbcClient` for the outbox claim, conditional state updates, reports and monitoring aggregates.

**Alternatives considered.** PostgreSQL (equally capable, would use `xmin`/`FOR UPDATE SKIP LOCKED`; rejected only because the brief names SQL Server); an ORM-generated schema (rejected: no control over constraints).

**Consequences.**
- (+) Database enforces invariants (tenant FK, uniqueness, immutability grants), not only code.
- (+) Flyway migrations are reviewable and testable on a real engine via Testcontainers.
- (-) Developer edition licensing is dev/test only; documented in [12](12-Deployment-DevOps-Observability.md).
- (-) Hibernate has no natural `rowversion` mapping, so conditional native `UPDATE ... WHERE rowversion = ?` is used for the expense aggregate (see [03](03-Backend-Component-Design.md) and [07](07-Expense-Lifecycle-and-Review-Workflow.md)).

**Requirements addressed.** AC-01.2, AC-03.4, AC-06.3, AC-11.2, AC-11.3, NFR-02.

---

<a id="adr-004"></a>
## ADR-004 — Server-side sessions, CSRF token, Argon2id local credentials

**Context.** Suspension of a tenant and removal of a role must take effect on the next request, including for already-authenticated users (AC-01.4, AC-02.5). SSO is out of scope.

**Decision.** Spring Session JDBC; opaque session id in an `HttpOnly; Secure; SameSite=Strict` cookie. The session holds only the user identity; **tenant membership, roles and tenant status are loaded from the database on every protected request**. CSRF protection with a synchronizer token (cookie-to-header, SPA reads token endpoint). Local username/password with Argon2id hashing; login throttling.

**Alternatives considered.**
- JWT access tokens: claims go stale; requires revocation lists or very short TTL plus refresh machinery.
- Keycloak/OIDC: extra container and realm modelling without a requirement.

**Consequences.**
- (+) Revocation is a data change, no token machinery.
- (+) Sessions are in the DB, so the API scales horizontally while remaining stateless.
- (-) One extra indexed read per request for membership; negligible at MVP scale (measured in the benchmark).
- (-) Cookie auth requires CSRF handling; implemented and tested.

**Requirements addressed.** AC-01.3, AC-01.4, AC-02.2, AC-02.5, NFR-01, AC-N01.

---

<a id="adr-005"></a>
## ADR-005 — Tenant in URL path, per-request membership check

**Context.** Tenant isolation is the top architectural driver. The caller-supplied tenant must never be sufficient authorization (AC-01.3).

**Decision.** All tenant resources live under `/api/v1/tenants/{tenantId}/...`. A `TenantAccessFilter` resolves `{tenantId}`, loads the caller's active membership and the tenant's status from the DB, and publishes a request-scoped `TenantContext`. Repositories are tenant-scoped (every query takes `tenantId` from the context, never from a request body). Composite `(tenant_id, id)` FKs prevent cross-tenant references at the schema level. Platform administration lives under `/api/v1/platform/...`.

**Alternatives considered.** Tenant header (invisible in logs/URLs, easy to omit); subdomain-per-tenant (DNS/TLS overhead); row-level security only (useful as defence in depth but hides scope from application code; may be added later).

**Consequences.**
- (+) Scope is explicit, loggable, and testable with a systematic "every endpoint with foreign tenant id" suite.
- (+) Forgetting a tenant predicate is a compile-time problem (repositories require a `TenantId` argument).
- (-) Slightly longer URLs; fine.

**Requirements addressed.** FR-01, AC-01.2, AC-01.3, AC-10.4, AC-08.7, AC-N01.

---

<a id="adr-006"></a>
## ADR-006 — 404 for cross-tenant/out-of-scope resources, 403 for missing permission

**Context.** Responses must not allow inference of the existence of another tenant's records (AC-01.2).

**Decision.** If the caller has no active membership in `{tenantId}`, or the target resource does not belong to the caller's tenant, or is outside the caller's visibility (e.g., another employee's expense for an `EMPLOYEE`), return `404 RESOURCE_NOT_FOUND` with an identical body and timing-insensitive code path. If the resource is visible but the caller lacks the permission for the operation, return `403 ACCESS_DENIED`. A member of a suspended tenant receives `403 TENANT_SUSPENDED` (the member already knows the tenant exists).

**Alternatives considered.** Always 403 (leaks existence); always 404 (confusing for legitimate permission errors, hides actionable information from authorised users).

**Consequences.**
- (+) No existence oracle across tenants or across employees.
- (-) Slightly harder debugging; correlation id plus audit of denied attempts (`outcome = DENIED`) mitigate.
- (-) Every lookup must be scoped before being checked for permission (order of checks is a tested invariant).

**Requirements addressed.** AC-01.2, AC-02.3, AC-N01.

---

<a id="adr-007"></a>
## ADR-007 — Synchronous deterministic assessment, asynchronous ML via transactional outbox

**Context.** Policy and duplicate assessment are deterministic, cheap and must be part of a successful submit (AC-05.1). ML is an optional, slow, failure-prone dependency; submission and manual review must not depend on it (AC-08.4, AC-06.6). No message broker is justified.

**Decision.** In the submit transaction: freeze revision, run `PolicyEvaluator` and `DuplicateDetector`, persist assessments, create `ml_assessment(PENDING)` and an `outbox_task(ML_SCORE)`, update state, write audit. An internal error in policy or duplicate evaluation rolls the whole submit back (ADR-022). A scheduled outbox worker in the Core API claims tasks (`UPDLOCK, READPAST`; status `PENDING`/`IN_PROGRESS`/`DONE`/`DEAD`, lease via `locked_by` + `locked_until`, retry schedule via `next_attempt_at`; expired leases are reclaimable), builds the evidence bundle, calls the ML service with timeout, and records each attempt. Exponential backoff with a bounded number of attempts; ML assessment terminal status `FAILED` (service reached, error for this input) or `UNAVAILABLE` (infrastructure, unusable artifact, no active model); neither is ever shown or counted as a score. Manual authorized retry re-enqueues.

**Alternatives considered.** Kafka/RabbitMQ (extra infrastructure, dual-write problem remains without outbox anyway); synchronous ML in the request (couples latency and availability, violates AC-08.4); in-memory async executor (loses work on crash).

**Consequences.**
- (+) Exactly-once effect through idempotency keys and fenced completion; crash-safe.
- (+) Submit latency independent of ML.
- (-) ML result is eventually consistent; UI must show `PENDING` honestly; the SPA polls (RTK Query `pollingInterval`) while ML is `PENDING`, no SSE/WebSocket in MVP.
- (-) A reviewer may decide while ML is `PENDING`; this requires explicit acknowledgement (see [07](07-Expense-Lifecycle-and-Review-Workflow.md)).

**Amendment 1.0-rc1 (D2, D1, D15).** The claim statement is `WITH (UPDLOCK, READPAST, READCOMMITTEDLOCK)` without `ROWLOCK` and claims only due `PENDING` rows; lease recovery is solely the reaper owned by [03](03-Backend-Component-Design.md) (no reclaim-in-claim). Documented fallback: `UPDLOCK, READCOMMITTEDLOCK` without `READPAST`. **Implementation verification pending**: acceptance gate is a Testcontainers SQL Server 2022 test with RCSI asserted ON. Completion of an ML attempt runs under the revision lock (ADR-025) and the bundle/ML call happen before it. Accepted background ML work completes during tenant suspension (D15).

**Requirements addressed.** AC-05.1, AC-04.3, AC-06.6, AC-08.4, AC-08.5, NFR-02, AC-N02.

---

<a id="adr-008"></a>
## ADR-008 — Relational policy rules; nullable dimension = wildcard

**Context.** Rule semantics are fixed by FR-03: AND within a rule, unspecified dimension matches anything, all applicable rules evaluated, strict greater-than violates, no FX. Version selection by transaction date in tenant time zone; ambiguity forbidden (AC-03.4).

**Decision.** `policy` → `policy_version` → `policy_rule` tables; rule columns `category`, `country`, `employee_role`, `org_unit_id` (nullable = any), `limit_amount`, `limit_currency`. Version applicable to a transaction date = published version with the greatest `effective_from <= transaction_date` for that policy. Uniqueness of `(policy_id, effective_from)` among published versions makes the choice deterministic. Published versions are immutable. Each assessment stores the version id and a snapshot of evaluated rules.

**Alternatives considered.** JSON rule DSL (weak constraints, harder to query and validate); rule engines such as Drools (heavy, nondeterminism risk, unnecessary for AND-of-equalities).

**Consequences.**
- (+) Deterministic, queryable, validated by DB constraints and unit-testable.
- (-) Less expressive than a DSL (no OR, no ranges on non-amount dimensions); explicitly out of MVP scope.

**Requirements addressed.** FR-03, AC-03.1 to AC-03.8, AC-05.5.

---

<a id="adr-009"></a>
## ADR-009 — Money as DECIMAL(19,4) plus ISO-4217 code; no FX

**Context.** Exact boundary behaviour (350 vs 350.01) and currency precision are mandatory (AC-03.2, NFR-02). FX is out of scope.

**Decision.** Persist amounts as `DECIMAL(19,4)` with a 3-letter currency code. Java `BigDecimal` wrapped in a `Money` value object; scale validated against the currency's ISO-4217 minor units (CAD 2, JPY 0, BHD 3); comparison only between equal currencies, otherwise `CURRENCY_MISMATCH`. JSON transports amounts as decimal strings.

**Alternatives considered.** `double`/`float` (rounding errors); minor-unit integers (workable but error-prone with mixed 0/2/3-digit currencies and rule authoring); `DECIMAL(19,2)` (loses BHD/KWD precision).

**Consequences.**
- (+) Exactness; comparison by `compareTo`, never `equals`.
- (-) Strings in JSON require parsing on the SPA side; handled in a single helper.

**Requirements addressed.** AC-03.2, AC-03.6, AC-03.7, AC-04.2, AC-09.2, AC-N02.

---

<a id="adr-010"></a>
## ADR-010 — Optimistic concurrency (rowversion), expectedVersion, idempotency keys

**Context.** Concurrent conflicting reviewer decisions must yield exactly one winner (AC-06.3); retries of submission and ML must not duplicate (AC-04.3, AC-08.5).

**Decision.**
- `expense.rowversion` guards all state changes. Commands carry `expectedVersion` (an opaque string, see ADR-021); the state change is a conditional `UPDATE ... WHERE id = ? AND tenant_id = ? AND rowversion = ? AND status = ?`; zero rows affected means conflict.
- A filtered unique index ensures exactly one `review_decision` per revision, of any type (every decision ends that revision's `SUBMITTED` phase). The reviewer must not be the expense owner (by `user_id`), enforced in the application.
- `Idempotency-Key` header is mandatory on submit/resubmit, ML retry and reassessment (see amendment); `idempotency_record` replays the stored response; same key with a different request gives 422 `IDEMPOTENCY_KEY_REUSED`. ML tasks have a UNIQUE `idempotency_key`.

**Alternatives considered.** Pessimistic row locks (hold locks across user think time or reduce throughput); relying only on state check (race window under READ COMMITTED).

**Consequences.**
- (+) Deterministic loser handling (409), no deadlock-prone long locks.
- (+) Replays are safe and cheap.
- (-) Clients must handle 409 and refresh; documented in [10](10-API-Specification.md).

**Amendment 1.0-rc1 (D1, D6).** (1) Review decisions additionally carry `evidenceToken` and run under the revision lock protocol (ADR-025); `rowversion` remains the guard for expense state. (2) Idempotency contract is owned by [10](10-API-Specification.md) section 1.2: scope (tenant, user, operation, key), `request_hash` over canonical {operation, path params, body}, 24 h retention, `Idempotent-Replayed: true`, permissions re-checked before replay, errors not stored. Operations: `SUBMIT`, `ML_RETRY`, `ML_REASSESS`, optional `CREATE_EXPENSE`. **Explanation requests take no idempotency key**; duplicates are absorbed by the snapshot-hash cache and in-process single-flight. Duplicate provider calls (and billing) remain possible on client retries, multiple instances or crashes (documented, see [12](12-Deployment-DevOps-Observability.md)).

**Requirements addressed.** AC-04.3, AC-06.3, AC-08.5, AC-N02.

---

<a id="adr-011"></a>
## ADR-011 — Append-only audit table in the same transaction; DB-level deny

**Context.** AC-11.3 requires state change and audit to be inseparable; AC-11.2 forbids edits/deletes; the MVP must not claim cryptographic tamper-proofing.

**Decision.** `audit_event` is written by `AuditRecorder` with `Propagation.MANDATORY` inside the caller's transaction. The application DB login is granted `INSERT, SELECT` only on `audit_event` (`DENY UPDATE, DELETE`), with an `INSTEAD OF UPDATE, DELETE` trigger raising an error as defence in depth. Audit events carry `expense_id`, `revision_no` and `outcome` ∈ `SUCCESS`/`DENIED`/`CONFLICT`/`FAILURE`; denied/failed operations are written in an independent transaction after rollback, never as `SUCCESS` so a rollback does not erase the attempt.

**Alternatives considered.** Separate audit database/event store (dual write, no atomicity); hash chaining (explicitly out of claim scope; possible later); application-level only protection (bypassable by bugs).

**Consequences.**
- (+) Atomicity demonstrable by fault injection (see [07](07-Expense-Lifecycle-and-Review-Workflow.md)).
- (-) A privileged DBA can still alter data; documented as a limitation.
- (-) Audit growth is unbounded in MVP; archival out of scope.

**Requirements addressed.** FR-11, AC-11.1 to AC-11.5, AC-01.6, AC-02.6, AC-03.8.

---

<a id="adr-012"></a>
## ADR-012 — Stateless, tenant-blind ML service fed by evidence bundles

**Context.** Tenant isolation must be enforced in exactly one place (AC-08.7). Training and serving features must match (AC-08.2).

**Decision.** The ML service has no DB access and no notion of tenants. The Core API builds a point-in-time, tenant-scoped **evidence bundle** (the revision being scored plus bounded historical rows) and POSTs it. The ML service computes features with the shared `spendguard_features` library (also used by training), applies the named model version and returns score, features and signals. The evidence hash is stored with the result.

**Alternatives considered.** ML service querying SQL Server (second isolation boundary, credentials and schema coupling); feature computation in Java (parity risk); feature store (unjustified).

**Consequences.**
- (+) Cross-tenant leakage is only possible in the bundle builder, which is unit- and integration-tested.
- (+) ML service is trivially scalable and replaceable.
- (-) Payload size grows with history window; bounded by configuration (rows and days).
- (-) Bundle construction cost sits in the Core API worker.

**Requirements addressed.** AC-08.2, AC-08.3, AC-08.7, FR-08.

---

<a id="adr-013"></a>
## ADR-013 — Model candidates, temporal split, honest selection

**Context.** AC-07.4 to AC-07.6 demand a baseline plus a trained model, temporal validation, no leakage and honest reporting.

**Decision.** Candidates: (1) robust z-score statistical baseline (median/MAD per employee-category with fallbacks), (2) Isolation Forest (unsupervised), (3) HistGradientBoosting classifier (supervised on synthetic labels). Temporal split 70/15/15; threshold tuned on validation only; test reported once. Selection by validation PR-AUC and false-positive rate at the chosen threshold; reported per anomaly type with error analysis. Details in [08](08-ML-Pipeline-and-Inference.md).

**Alternatives considered.** Deep learning/autoencoders (unjustified complexity for tabular synthetic data); random split (violates temporal ordering).

**Consequences.**
- (+) Simple baseline keeps the comparison meaningful; supervised model reveals synthetic-label shortcuts risk, which the evaluation must probe.
- (-) A supervised model on synthetic labels may look better than real-world reality; reports label everything as synthetic.

**Requirements addressed.** AC-07.1 to AC-07.8, AC-08.1.

---

<a id="adr-014"></a>
## ADR-014 — Model registry in the DB; hash-verified artifacts

**Context.** Scores must be attributable to a known model version; incompatible or missing artifacts must not be usable (AC-07.7); activation must affect only new inference (AC-08.6).

**Decision.** `model_version` table (version, sha256, threshold, metadata, status `REGISTERED/ACTIVE/RETIRED`, exactly one `ACTIVE` via filtered unique index). Artifact is `joblib` + `metadata.json` in the artifact store. The ML service verifies the SHA-256 when loading and refuses on mismatch. Activation is a platform-admin action, audited, and applies only to scoring tasks created afterwards (task payload pins the model version at enqueue time).

**Alternatives considered.** MLflow registry (extra infrastructure; can be adopted later); file naming convention only (no integrity, no audit).

**Consequences.**
- (+) Reproducible attribution and explicit rollback.
- (-) `joblib` deserialization is unsafe for untrusted files; mitigated by hash pinning and read-only artifact mount, documented in [05](05-Security-and-Tenancy.md).

**Requirements addressed.** AC-07.7, AC-08.1, AC-08.3, AC-08.4, AC-08.6, AC-11.1.

---

<a id="adr-015"></a>
## ADR-015 — LLM via Anthropic Java SDK behind a port; structured output; validation gate

**Context.** The LLM must never invent facts, approve, or be steered by untrusted text; it may be absent, slow or wrong (FR-09).

**Decision.** `ExplanationProvider` port with adapters `claude` (Anthropic Java SDK, forced tool-use JSON schema, timeout, no retry storms), `fake` (deterministic, default locally and in CI) and `disabled`. Inputs are an evidence snapshot of authoritative facts only; user-supplied text is passed as quoted data, never as instructions. Output is parsed against a schema and passed through `OutputValidator` (schema, evidence-reference existence, numeric agreement with authoritative values, forbidden claims such as fraud assertions or approve/reject directives). Failures yield `WITHHELD` or `UNAVAILABLE`. External egress is guarded by ADR-024. Only REVIEWERs (never on their own expense) may request explanations; employees cannot see them.

**Alternatives considered.** A Python LLM gateway (extra hop and container); free-text generation with regex post-hoc checks (unreliable).

**Consequences.**
- (+) Deterministic CI via the fake provider; live integration demonstrated separately.
- (+) No path from model output to a state change.
- (-) Validation may withhold acceptable explanations (false rejects); tracked in the evaluation suite.

**Amendment 1.0-rc1 (D3, D15).** Output is no longer free-form text validated by numeric agreement but structured findings from a closed catalogue bound to evidence, with a semantic gate and server-rendered fact sentences (ADR-026). Explanation requests are not idempotency-keyed (D6). The final persistence transaction re-checks tenant ACTIVE, membership ACTIVE and permission; on failure the output is discarded and the row stored `UNAVAILABLE` (`ACCESS_REVOKED_DURING_GENERATION`). Currentness is derived (ADR-027).

**Requirements addressed.** AC-09.1 to AC-09.9, AC-06.6, NFR-01.

---

<a id="adr-016"></a>
## ADR-016 — Deterministic evidence summary always shown

**Context.** When the LLM is unavailable or withheld, reviewers still need a readable summary (AC-09.4, AC-09.6).

**Decision.** For every submitted revision, Java builds a deterministic evidence summary (policy outcome per rule with limit, amount and excess; duplicate matches; ML status/score/threshold/model; missing evidence statements) from stored assessments. It is always rendered; the LLM explanation is an optional labelled layer.

**Alternatives considered.** Showing nothing when the LLM fails (poor UX, violates fallback); templated LLM prompt output cached as the fallback (still non-authoritative).

**Consequences.**
- (+) The authoritative facts and the evidence snapshot used for the LLM are the same data structure, so numeric validation is exact.
- (-) Additional code path to maintain and localise.

**Amendment 1.0-rc1 (D3, D10).** The authoritative fact sentence of every explanation finding is rendered by the same server code from the snapshot, so the deterministic summary and the explanation facts cannot diverge. The summary (which includes duplicate and ML status) is not readable by EMPLOYEE: `EVIDENCE_READ` is not granted to that role (D10).

**Requirements addressed.** AC-09.4, AC-09.6, AC-06.6, AC-12.3.

---

<a id="adr-017"></a>
## ADR-017 — React 18, TypeScript, Vite, Redux Toolkit/RTK Query, MUI

**Context.** Brief stack; accessibility (AC-12.5) and clear distinct visual treatment of signals (AC-12.3).

**Decision.** React 18 + TypeScript + Vite; Redux Toolkit with RTK Query for server state; MUI components; React Router; React Hook Form + Zod for forms. Status communicated by icon + text, not color only. Details in [11](11-Frontend-Design.md).

**Alternatives considered.** Next.js (SSR not needed behind a session-cookie API), headless components built in-house (accessibility cost).

**Consequences.**
- (+) Generated-from-schema typing is possible; RTK Query handles cache invalidation after commands.
- (-) Bundle size larger than minimalist options; acceptable.

**Requirements addressed.** FR-12, AC-12.1 to AC-12.5.

---

<a id="adr-018"></a>
## ADR-018 — Docker Compose as verified delivery path

**Context.** NFR-04 requires a reproducible local run and forbids claiming unverified Kubernetes/cloud capability.

**Decision.** Docker Compose (gateway, API, ML, SQL Server, artifact volume) is the primary, CI-verified path. GitHub Actions builds, tests and builds images. Kubernetes (kind) manifests and S3/MinIO artifact storage are claimed only if exercised in CI or a documented demo run; otherwise labelled "configuration only".

**Alternatives considered.** Kubernetes as the primary path (heavier local setup); bare-metal scripts (non-reproducible).

**Consequences.**
- (+) New developer runs `docker compose up` plus seed script.
- (-) Production-grade HA is out of scope.

**Requirements addressed.** NFR-04, AC-N04, deliverable 6.

---

<a id="adr-019"></a>
## ADR-019 — Monorepo

**Context.** One traceability matrix, one CI, shared contracts (ML request/response, API schemas) across Java, Python and TypeScript.

**Decision.** Single repository with `backend/`, `frontend/`, `ml/`, `deploy/`, `e2e/`, `doc/`, `scripts/`. Contract fixtures for the ML API live in a shared folder used by Java and Python tests.

**Alternatives considered.** Polyrepo (cross-repo versioning of contracts and CI orchestration overhead).

**Consequences.**
- (+) Atomic cross-stack changes; single clean-checkout verification (AC-N04).
- (-) CI must path-filter to stay fast.

**Requirements addressed.** NFR-04, NFR-05, AC-N05.

---

<a id="adr-020"></a>
## ADR-020 — Observability: JSON logs, correlation id, persisted attempts

**Context.** Failures must be traceable to the affected expense assessment (AC-N03); monitoring must reconcile to stored events (AC-10.4); logs must not expose secrets or payloads (AC-11.5, AC-09.9).

**Decision.** Structured JSON logs with `correlationId`, `tenantId`, `actorId`, `module`; no PII or payload bodies. `X-Correlation-Id` is generated at the edge if absent and propagated SPA to API to ML (and recorded on audit events and attempts). Micrometer/Actuator metrics. Every ML inference attempt (`ml_inference_attempt`) and LLM attempt is persisted as a row; the monitoring module aggregates from rows, not from in-memory counters. A Prometheus/Grafana stack is an optional add-on.

**Alternatives considered.** Metrics-only monitoring (not reconcilable, lost on restart); full tracing stack (unjustified for MVP).

**Consequences.**
- (+) Monitoring numbers are reproducible from fixtures.
- (-) Additional write per attempt; negligible.

**Requirements addressed.** NFR-03, AC-N03, AC-10.1, AC-10.4, AC-10.5, AC-11.5, AC-09.9.

---

<a id="adr-021"></a>
## ADR-021 — Opaque rowversion token as the concurrency version on the wire

**Context.** Clients need a concurrency token for commands; JPA `@Version` does not map SQL Server `rowversion`, and ETag/If-Match would split the token from the command body.

**Decision.** `version` is an opaque string (base64 of the `rowversion`), returned in expense DTOs and sent back as `expectedVersion` in command bodies. No ETag/If-Match. Updates use native `UPDATE ... WHERE rowversion = @expected`; mismatch yields 409 `STALE_VERSION`.

**Alternatives considered.** ETag/If-Match headers (more plumbing, inconsistent with body-based commands); integer counter column (extra column, redundant with `rowversion`).

**Consequences.**
- (+) One mechanism, DB-generated, cannot be forgotten by code.
- (-) Clients must treat the value as opaque; no ordering semantics.

**Requirements addressed.** AC-06.3, AC-N02.

---

<a id="adr-022"></a>
## ADR-022 — Deterministic assessments inside the submit transaction

**Context.** AC-05.1 requires every submitted revision to have policy and duplicate assessments.

**Decision.** Policy and duplicate evaluation run inside the submit transaction. An internal error rolls the submit back (expense stays `DRAFT`/`NEEDS_CLARIFICATION`, error returned). Hence only ML has persisted failure statuses.

**Alternatives considered.** Persisting deterministic failure statuses and allowing submit without assessment (violates AC-05.1, complicates review).

**Consequences.**
- (+) No "unassessed" submitted revision can exist.
- (-) A deterministic-engine bug blocks submission instead of degrading.

**Requirements addressed.** AC-05.1, AC-06.6.

---

<a id="adr-023"></a>
## ADR-023 — Duplicate detection serialized with `sp_getapplock`

**Context.** Two concurrent identical submissions of the same employee could both miss each other under READ COMMITTED.

**Decision.** Compare against the latest frozen revision of every other expense of the same employee in any non-DRAFT status; only the later submission is flagged. Concurrent identical submissions are serialized with `sp_getapplock` on the match key, held for the submit transaction.

**Alternatives considered.** SERIALIZABLE isolation (range locks, deadlocks); unique index on match key (cannot express "flag, not reject").

**Consequences.**
- (+) Deterministic "later submission is flagged" outcome.
- (-) Short per-key serialization; lock timeout must map to a retryable error.

**Requirements addressed.** FR-05, AC-05.2.

---

<a id="adr-024"></a>
## ADR-024 — LLM egress guard: synthetic-tenant allowlist

**Context.** Only synthetic demo data may reach the external provider (AC-09.9).

**Decision.** The `claude` provider receives evidence only for tenants on a configured synthetic-tenant allowlist; for any other tenant the provider resolves to `disabled` and no outbound call is made.

**Alternatives considered.** Documentation-only rule (not enforceable); global provider switch (blocks synthetic demos).

**Consequences.**
- (+) Mechanical enforcement, testable.
- (-) Allowlist must be maintained when demo tenants change.

**Requirements addressed.** AC-09.9, NFR-01.

---

<a id="adr-025"></a>
## ADR-025 — Revision lock protocol and evidenceToken (D1)

**Context.** A reviewer's acknowledgements are computed from the ML evidence displayed; the worker may complete ML between display and commit, or between acknowledgement computation and commit, so a decision could be recorded against evidence the reviewer never saw (SG-001).

**Decision.** The frozen `expense_revision` row is the concurrency boundary for decision-relevant evidence. Every transaction that records a review decision, completes an ML attempt (success or terminal failure), retries or reassesses ML for a revision first executes `SELECT ... FROM expense_revision WITH (UPDLOCK, READCOMMITTEDLOCK) WHERE tenant_id = ? AND id = ?` (a lock only; the immutable row is never updated). Lock order: revision, `ml_assessment`, `expense`, then inserts. No external IO while a lock is held: bundle building and the ML HTTP call precede the completion transaction. The decision commit under the lock is the linearization point. `GET .../assessments` returns `evidenceToken` = SHA-256 over the canonical list of (assessment id, status, risk level) of the active assessments; the decision carries it; a mismatch under the lock yields `409 EVIDENCE_CHANGED` with no state change. Required acknowledgements are computed under the lock from the same rows. `review_decision.observed_evidence_json` (immutable) stores observed ids, statuses, risk levels, the token and optional `viewedExplanationId`; the audit event carries the same.

**Alternatives considered.**
- *Aggregate version counter* on the expense or revision: an extra mutable column that every assessment writer must bump, easy to forget, contends with unrelated updates; rejected.
- *Locking `ml_assessment` rows only* (SG-001 option B): does not cover insertion of a new active row by reassessment; the immutable revision row gives one stable lock target.
- *Evidence manifest* stored and compared as a separate artifact: duplicates what the token over active assessments already proves; rejected as unneeded complexity.

**Consequences.**
- (+) Totally ordered decision versus ML evidence changes; observed state is auditable; the worker waits milliseconds instead of racing.
- (-) The lock behaviour under RCSI is standard SQL Server behaviour but **implementation verification is pending** (concurrency tests in [13](13-Testing-Strategy-and-Traceability.md)).
- (-) Clients must handle `409 EVIDENCE_CHANGED` by refreshing.

**Requirements addressed.** AC-06.3, AC-06.4, AC-06.6, AC-11.1, AC-N02.

---

<a id="adr-026"></a>
## ADR-026 — Structured, semantically constrained explanations (D3)

**Context.** A gate that only checks numbers and references cannot establish that the narrative is correct (for example "within limit" next to an `EXCEEDS_LIMIT` rule) (SG-003).

**Decision.** The LLM selects, prioritises, organises and recommends; it never states facts. Output is `summary` (narrative, no digits, currency or dates) plus `findings[]` from a closed finding-type catalogue bound to evidence (each with `evidenceRefs`, `priority`, optional `note` without digits) and `recommendedChecks[]` from a closed catalogue of authorized manual checks (no approve, reject or pay value exists). The authoritative fact sentence of each finding is rendered deterministically by the server from the snapshot. The gate rejects type/evidence outcome mismatches (with or without numbers), unknown refs, omitted mandatory findings (every violation, every possible duplicate, ML status, every missing evidence domain), `CONFLICTING_SIGNALS` without real divergence, digits/currency/dates in free text, and lexicon hits (fraud or intent conclusions, approval or payment advice). Residual limit: free text (`summary`, `note`) is bounded and heuristically screened, not semantically proven; it is displayed after the deterministic facts and labelled AI-generated. Catalogue and gate rules are owned by [09](09-LLM-Explanation-Design.md).

**Alternatives considered.**
- *Numeric placeholders alone* (the model writes prose with `{POL-1.limit}` tokens): fixes numbers but not polarity or relationship errors; rejected as insufficient.
- *Free text plus regex checks*: unreliable.
- *Fallback to a second model or to unvalidated text on gate failure*: no; failure yields `WITHHELD` and the deterministic summary.

**Consequences.**
- (+) Facts cannot be hallucinated; contradictions are detectable mechanically.
- (-) Less fluent output; false rejects possible, tracked by the evaluation suite.

**Requirements addressed.** AC-09.1 to AC-09.4, AC-09.7, AC-06.6.

---

<a id="adr-027"></a>
## ADR-027 — Derived explanation currentness (D4)

**Context.** A mutable `is_current` flag races with in-flight provider calls: a late response could overwrite or flip currentness (SG-004).

**Decision.** `explanation.is_current` is removed; rows are insert-only. The current explanation is the latest `GENERATED` row whose `revision_no` equals the expense's latest submitted revision and whose `evidence_snapshot_hash` equals the hash recomputed from the current persisted assessments.

**Alternatives considered.** Compare-and-set flag with row locking (still needs a lock around the provider call or a retry loop); per-revision lock held across the LLM call (violates no-IO-under-lock); durable LLM reservation/lease for explanation requests (rejected, SG-006: no business state changes, so cache + single-flight + derived currentness make duplicates harmless; cost is bounded by the rate limit; the billing caveat for duplicate provider calls is documented).

**Consequences.**
- (+) Late responses are harmless and history is retained; no race remains except the derivation itself.
- (+) Allows explanation requests without idempotency keys (D6).
- (-) Currentness costs a hash computation per read (already needed for the cache).

**Requirements addressed.** AC-09.5, AC-09.6.

---

<a id="adr-028"></a>
## ADR-028 — Tenant-scoped invitations (D5)

**Context.** Inviting by email that created or linked a global account let a tenant admin learn whether an email exists in another tenant (SG-005).

**Decision.** `membership.status` is `INVITED`, `ACTIVE` or `DEACTIVATED`; inviting never creates or links an account, and the response always contains a one-time token in an identical shape. Redemption modes: `NEW_ACCOUNT` (unauthenticated, sets a password, only if no account holds the invited email) and `EXISTING_ACCOUNT` (authenticated session of the account with the invited email, explicit consent, password untouched, session id rotated). Token: 256-bit, SHA-256 at rest, bound to membership and normalized email, single use (conditional consume), 72 h, reissue invalidates the prior token, revoked on deactivation, carried in POST bodies or URL fragment only, never logged. All failures use one generic code. Tenant-admin credential reset is **removed**; platform-admin reset invalidates all sessions and outstanding tokens of the user. An `INVITED` membership grants no access. Limitation: tokens are handed over by the inviting admin (trusted delivery, synthetic local demo); an admin redeeming their own invitation can still infer whether the email has an account, mitigated by auditing every attempt and locking an invitation after 5 failed redemptions; production delivery to the email owner removes the admin from the token path.

**Alternatives considered.** Admin creates or links the account (enumeration and takeover risk); tenant-admin credential reset (account takeover across tenants); email delivery only (needs mail infrastructure outside MVP).

**Consequences.**
- (+) No cross-tenant account existence signal on invite.
- (-) Residual self-redemption inference and trusted-delivery assumption (documented in [05](05-Security-and-Tenancy.md) and [12](12-Deployment-DevOps-Observability.md)).

**Requirements addressed.** AC-01.2, AC-02.1, AC-02.5, AC-02.6, AC-N01.

---

<a id="adr-029"></a>
## ADR-029 — One active ML assessment per revision (D14)

**Context.** Per-(revision, model) uniqueness allowed several active rows for one revision and left retry and reassessment edge cases undefined (SG-014).

**Decision.** A filtered unique index on `(revision_id) WHERE is_active = 1` allows exactly one active `ml_assessment` per revision (supersedes R4). State by action matrix: `PENDING` rejects retry and reassess (`409 ML_ASSESSMENT_IN_PROGRESS`); `SUCCEEDED` rejects retry (`409 ML_ASSESSMENT_NOT_RETRYABLE`), allows reassess; `FAILED` or retryable `UNAVAILABLE` retries the same row (pinned model, `generation + 1`) or reassesses; `UNAVAILABLE INSUFFICIENT_HISTORY` rejects retry, allows reassess; `UNAVAILABLE NO_ACTIVE_MODEL` retry pins the current ACTIVE model, else `409 NO_ACTIVE_MODEL`. Reassessment targets ACTIVE (default) or an explicitly selected verified `REGISTERED` version, supersedes the active row (`is_active = 0`, `superseded_by`) and inserts the new row in one transaction, on any frozen revision, never changing a decision. All under the revision lock (ADR-025). Semantics: [07](07-Expense-Lifecycle-and-Review-Workflow.md); codes: [08](08-ML-Pipeline-and-Inference.md).

**Alternatives considered.** Keep per-model uniqueness (ambiguous "the" assessment for acknowledgements and token); a fallback model on failure (hides unavailability; rejected, D7).

**Consequences.**
- (+) Unambiguous evidence for acknowledgements and `evidenceToken`; the cohort for monitoring includes superseded rows (D16).
- (-) Reassessment must be a single supersede-and-insert transaction.

**Requirements addressed.** AC-08.5, AC-08.6, AC-10.5.

---

<a id="adr-030"></a>
## ADR-030 — Single-owner documentation rule (12.1)

**Context.** Parallel drafting produced drifting copies of the same contract (ack codes, role matrices, ML codes) (SG-007, SG-009, SG-011, SG-018).

**Decision.** Every contract has exactly one owning document ([01 section 12.1](01-Architecture-Overview.md)): wire contract (10), workflow semantics (07), permissions (05), tables and locking hints (04), transactions and outbox mechanics (03), policy and duplicate semantics (06), ML semantics and codes (08), LLM snapshot and gate (09), tests and traceability (13). Others link and do not restate. Semantic owners use wire code names owned by 10, and 10 links back to the semantic owner.

**Alternatives considered.** Restating contracts per document for readability (caused the drift); a generated glossary (extra tooling).

**Consequences.**
- (+) One place to change; reviewable by ownership.
- (-) Readers follow links; documents are less self-contained.

**Requirements addressed.** NFR-05, AC-N05.

---

## Open points

1. SG-002 (outbox claim under RCSI) and the lock behaviour of ADR-025 are design-resolved but **implementation verification is pending**.
2. If the READPAST claim fails its test, the documented fallback (UPDLOCK without READPAST) replaces it and ADR-007 is updated.

---

## Change log 1.0-rc1

| Id | Change |
|---|---|
| D1 / SG-001 | New ADR-025; amendment to ADR-010 |
| D2 / SG-002 | Amendment to ADR-007 |
| D3 / SG-003 | New ADR-026; amendments to ADR-015, ADR-016 |
| D4 / SG-004 | New ADR-027 |
| D5 / SG-005 | New ADR-028 |
| D6 / SG-006 | Amendment to ADR-010 (idempotency, explanations unkeyed) |
| D10 / SG-010 | Amendment to ADR-016 |
| D14 / SG-014 | New ADR-029 |
| D15 / SG-015 | Amendments to ADR-007, ADR-015 |
| 12.1 | New ADR-030 |
| Header | Status and version set to 1.0-rc1 (candidate baseline); index extended |
| Consistency pass (stage 2A) | Names aligned to 10/05 registry; single-owner links checked |
