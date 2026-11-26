# SpendGuard AI — Architecture Overview (Level 0–1)

**Status:** Candidate Design Baseline v1.0 · **Version:** 1.0-rc1 · **Date:** 2026-11-25
**Source of requirements:** [SpendGuard_AI_Requirements.md](SpendGuard_AI_Requirements.md)
**This document is canonical.** All other design documents (02–13) refine it and must not contradict it. Names of containers, modules, entities, states and endpoints defined here are binding.

---

## 1. Architectural drivers

| Driver | Source | Consequence for design |
|---|---|---|
| Strict tenant isolation, no existence inference | FR-01, AC-01.2/3, NFR-01 | Tenant in URL path + per-request membership check + tenant-scoped repositories + composite tenant FKs; cross-tenant IDs return 404. |
| Immediate effect of suspension / role removal | AC-01.4, AC-02.5 | Server-side sessions; authorization data read from DB on every protected request (no claims cached in tokens). |
| Immutable history, reproducible assessments | FR-03, FR-05, FR-08, FR-11 | Append-only revisions, assessments, explanations, audit events. Published policy versions immutable. Snapshots stored with every assessment. |
| Atomic state change + audit | AC-11.3 | Single relational DB, single local transaction for state + audit + outbox. No distributed transactions. |
| AI is advisory and may fail | §4, AC-06.6, AC-08.4, AC-09.6 | ML & LLM outside the submission transaction; explicit `PENDING/SUCCEEDED/FAILED/UNAVAILABLE` statuses; manual review always possible. |
| Training/serving consistency | AC-08.2 | One Python feature library used by both training and the inference service. |
| Reproducible local run without paid services | NFR-04 | Docker Compose; deterministic fake LLM provider by default; models trained locally. |
| "Smaller, reliable, explainable" | §9 | Modular monolith + one ML service. No message broker, no microservice sprawl, no vector DB. |

---

## 2. System context (C4 Level 1)

```mermaid
flowchart LR
    PA([Platform Administrator])
    TA([Tenant Administrator])
    EM([Employee])
    RV([Financial Reviewer])
    AU([Auditor])
    MLE([ML Engineer / Developer])

    SG[["SpendGuard AI<br/>(multi-tenant expense policy &amp; review platform)"]]
    LLM[(Anthropic Claude API<br/>external, optional)]
    GH[(GitHub Actions CI<br/>container registry)]

    PA -- tenant lifecycle, model activation --> SG
    TA -- org units, memberships, policies --> SG
    EM -- create / submit expenses --> SG
    RV -- review, decide, feedback, explanations --> SG
    AU -- read history & audit --> SG
    MLE -- generate data, train, evaluate, publish model artifact --> SG
    SG -- minimal synthetic evidence, HTTPS --> LLM
    GH -- build, test, images --> SG
```

Out of context (by requirement §8): payment systems, ERP, SSO/IdP, FX feeds, OCR, mobile.

---

## 3. Container view (C4 Level 2)

```mermaid
flowchart TB
    subgraph Browser
        SPA["Web SPA<br/>React + TypeScript + Redux Toolkit<br/>(RTK Query)"]
    end

    subgraph Compose["Docker Compose / Kubernetes namespace"]
        GW["Web Gateway<br/>Nginx: serves SPA, reverse-proxies /api<br/>TLS termination (deploy)"]
        API["Core API<br/>Java 21 · Spring Boot 3 modular monolith<br/>auth, tenancy, policy, expense, review,<br/>assessment orchestration, explanation, audit, monitoring"]
        ML["ML Inference Service<br/>Python 3.12 · FastAPI · scikit-learn<br/>stateless, no DB access"]
        DB[("SQL Server 2022<br/>business data, sessions, audit,<br/>outbox, model registry")]
        ART[("Model Artifact Store<br/>volume ./models (default)<br/>S3/MinIO optional")]
    end

    TRAIN["ML Training Pipeline (offline CLI)<br/>Python: dataset generator, trainer, evaluator"]
    LLM[(Claude API)]

    SPA -- HTTPS same-origin, session cookie + CSRF --> GW
    GW -- /api/* --> API
    API -- JDBC / Flyway --> DB
    API -- "HTTP/JSON POST /v1/score<br/>(timeout, correlation-id)" --> ML
    ML -- read-only load + SHA-256 verify --> ART
    API -- "HTTPS (Anthropic Java SDK)<br/>structured output, timeout" --> LLM
    TRAIN -- writes artifact + metadata --> ART
    TRAIN -. registers metadata via CLI/admin API .-> API
```

| Container | Responsibility | Owns data? | Scales |
|---|---|---|---|
| Web SPA | All user workflows (FR-12). No business rules beyond UX validation. | No | Static |
| Web Gateway (Nginx) | Static hosting, `/api` reverse proxy → same origin, security headers, TLS in deployment. | No | Stateless |
| Core API | All business logic, authorization, persistence, orchestration of ML & LLM, audit. | Yes (SQL Server) | Stateless (sessions in DB) — horizontally scalable |
| ML Inference Service | Load versioned models, compute features from supplied evidence, score. | No | Stateless |
| SQL Server | System of record. | — | Single instance (HA out of scope) |
| Model Artifact Store | Immutable versioned model artifacts. | Files | — |
| ML Training Pipeline | Offline: generate synthetic data, train, evaluate, export. Not a running service. | Files | — |

---

## 4. Key architectural decisions (summary — full ADRs in [02](02-Architecture-Decision-Records.md))

| ID | Decision | Main rationale | Rejected alternatives |
|---|---|---|---|
| ADR-001 | **Modular monolith** (Spring Boot, package-per-module, boundaries verified by Spring Modulith/ArchUnit) + **one Python ML service** | Atomic transactions for state+audit; low ops cost; Python needed for scikit-learn | Microservices per domain (distributed tx, overkill); ML in Java (ONNX) loses training/serving code identity |
| ADR-002 | **Java 21 + Spring Boot 3.x**, Gradle (Kotlin DSL) | Brief's candidate stack; mature security, transactions, JPA | Node/NestJS |
| ADR-003 | **SQL Server 2022** (Developer edition in Docker), **Flyway** migrations, **Spring Data JPA** + native SQL for reports | Brief's candidate; rowversion, filtered unique indexes, DENY permissions for audit | PostgreSQL (equally valid; chosen per brief) |
| ADR-004 | **Server-side sessions** (Spring Session JDBC), HttpOnly+Secure+SameSite=Strict cookie, CSRF token; local username/password (Argon2id) | Instant revocation on suspension/role removal (AC-01.4, AC-02.5); no token-revocation machinery; SSO out of scope | JWT (stale claims, revocation list needed), Keycloak (extra container, not required) |
| ADR-005 | **Tenant in URL path** `/api/v1/tenants/{tenantId}/…`; per-request `TenantAccessFilter` loads membership + tenant status from DB; tenant-scoped repositories; composite `(tenant_id, id)` keys | Explicit context, auditable, impossible to forget scope; caller-supplied tenant is never trusted alone (AC-01.3) | Header-based tenant, subdomain, row-level security only |
| ADR-006 | **Cross-tenant or unauthorized-scope resource → 404**, missing permission on a visible resource → 403 | No existence inference (AC-01.2) | Always 403 |
| ADR-007 | **Synchronous deterministic assessment** (policy + duplicate) inside the submit transaction; **asynchronous ML scoring** via **transactional outbox** polled by the Core API (claim hints and lease recovery per D2, ADR-025) | Submit never blocked by ML (AC-08.4); retry-safe; no broker | Kafka/RabbitMQ (extra infra), synchronous ML in request |
| ADR-008 | **Relational policy rules** (nullable dimension = wildcard), one limit per rule with explicit limit currency; version selection = greatest `effective_from ≤ transaction_date` per policy; `UNIQUE(policy_id, effective_from)` among published versions | Simple, queryable, deterministic; ambiguity impossible by constraint (AC-03.4) | JSON rule DSL, rule engine (Drools) |
| ADR-009 | **Money = `DECIMAL(19,4)` + ISO-4217 code**, `BigDecimal` in Java, scale validated against currency minor units; **no FX** | Precision (NFR-02), AC-03.7 | Floating point, minor-unit integers (awkward for JPY/BHD mixes) |
| ADR-010 | **Optimistic concurrency** (`rowversion`) on `expense`; decisions carry `expectedVersion` **and `evidenceToken`** under the revision lock (ADR-025); `UNIQUE` final decision per revision; **Idempotency-Key** on submit, ML retry, reassessment (not on explanations, D6) | AC-04.3, AC-06.3, AC-08.5 | Pessimistic locks |
| ADR-011 | **Append-only audit table** written in the same transaction; DB-level `DENY UPDATE, DELETE` + trigger guard for the app login | AC-11.2/11.3 without crypto claims | Separate audit DB / event store |
| ADR-012 | **ML service is stateless & tenant-blind**: Core API assembles a point-in-time, tenant-scoped *evidence bundle* (raw historical rows); Python computes features with the **same `spendguard_features` library** used in training | Training/serving parity (AC-08.2), isolation enforced in one place (AC-08.7) | ML service querying DB (second isolation boundary), Java feature computation (parity risk) |
| ADR-013 | Model candidates: **robust z-score statistical baseline**, **Isolation Forest** (unsupervised), **HistGradientBoosting classifier** (supervised on synthetic labels); selection by validation PR-AUC + FPR at chosen threshold; temporal split 70/15/15 | AC-07.4/5; compare simple vs. trained honestly | Deep learning (unjustified) |
| ADR-014 | **Model registry table** in DB (version, SHA-256, threshold, metadata, `ACTIVE` flag, platform-admin activation); artifact = `joblib` + `metadata.json`; ML service verifies hash on load | AC-07.7, AC-08.6 | MLflow (extra infra; can be added later) |
| ADR-015 | **LLM via Anthropic Java SDK** behind `ExplanationProvider` port; providers: `claude`, `fake` (deterministic, default locally), `disabled`; output forced to a **structured findings schema** (tool use); **semantic gate** (closed finding catalogue bound to evidence, mandatory findings, no digits in free text, lexicon; ADR-026) before showing | AC-09.x; no fabricated output reaches the normal view | Python LLM gateway (extra hop), free-text output |
| ADR-016 | **Deterministic evidence summary** built in Java for every revision, always shown; LLM explanation is an optional layer on top; fact sentences of explanation findings are server-rendered (ADR-026) | AC-09.4/9.6 fallback | — |
| ADR-017 | **React 18 + TypeScript + Vite + Redux Toolkit/RTK Query + MUI** (accessible components), React Router, React Hook Form + Zod | Brief stack; a11y (AC-12.5) | Next.js (SSR not needed) |
| ADR-018 | **Docker Compose** as the verified delivery path; GitHub Actions CI; Kubernetes manifests (kind) and S3 **only claimed if demonstrated** | NFR-04 | — |
| ADR-019 | **Monorepo**: `backend/`, `frontend/`, `ml/`, `deploy/`, `e2e/`, `doc/`, `scripts/` | One CI, one traceability matrix | Polyrepo |
| ADR-020 | Observability: JSON logs, `X-Correlation-Id` propagated SPA→API→ML, Micrometer/Actuator metrics; inference & LLM attempts persisted as rows (monitoring source of truth) | NFR-03, FR-10 reconciliation | Full Prometheus/Grafana stack (optional add-on) |
| ADR-025 | **Revision lock protocol + `evidenceToken`** (D1) | Total order of decision vs ML evidence changes without external IO under lock | Aggregate version counter; locking `ml_assessment` rows only |
| ADR-026 | **Structured, semantically constrained explanations** (D3) | Facts rendered by the server; LLM selects and organises | Numeric placeholders alone; free text + regex |
| ADR-027 | **Derived explanation currentness** (D4) | Insert-only rows, no race on a flag | Mutable `is_current` flag |
| ADR-028 | **Tenant-scoped invitations** (D5) | No cross-tenant account enumeration; no tenant credential reset | Admin creates/links accounts; tenant-admin reset |
| ADR-029 | **One active ML assessment per revision** (D14) | Unambiguous evidence and retry/reassess matrix | Per-model uniqueness (R4) |
| ADR-030 | **Single-owner documentation rule** (12.1) | One definition per contract, no drift | Restating contracts in each doc |

---

## 5. Core API module map (C4 Level 3 summary — detail in [03](03-Backend-Component-Design.md))

```mermaid
flowchart LR
    subgraph shared["shared (kernel)"]
        K1[Money / Currency]
        K2[TenantContext / CurrentActor]
        K3[Errors / ProblemDetails]
        K4[Clock / IdGenerator]
    end
    platform["platform<br/>tenants, lifecycle"]
    identity["identity<br/>users, auth, sessions,<br/>memberships, org units, roles"]
    policy["policy<br/>policies, versions, rules,<br/>PolicyEvaluator"]
    expense["expense<br/>expenses, revisions,<br/>state machine, submission"]
    assessment["assessment<br/>policy & duplicate assessment,<br/>ML orchestration (outbox worker),<br/>evidence bundle"]
    review["review<br/>queue, decisions, feedback"]
    explanation["explanation<br/>evidence summary, LLM gateway,<br/>output validator"]
    mlreg["modelregistry<br/>model versions, activation"]
    monitoring["monitoring<br/>metrics, drift, feedback stats"]
    audit["audit<br/>append-only events, queries"]

    expense --> policy
    expense --> assessment
    assessment --> policy
    assessment --> mlreg
    review --> expense
    review --> assessment
    explanation --> assessment
    monitoring --> assessment
    monitoring --> review
    monitoring --> mlreg
    explanation --> expense
    platform & identity & policy & expense & assessment & review & explanation & mlreg --> audit
    identity --> platform
```

Rules: modules talk via public service interfaces only (no cross-module repository access); `audit` is called synchronously in the caller's transaction; every module depends on `shared`.

---

## 6. Canonical domain vocabulary (binding names)

| Concept | Entity / table | Key notes |
|---|---|---|
| Tenant | `tenant` | `id` UUID, `slug` unique stable human identifier, `display_name`, `status` ∈ {`ACTIVE`,`SUSPENDED`}, `default_currency`, `time_zone` (IANA) |
| User account | `user_account` | Global identity (email, password hash, `is_platform_admin`). No tenant data. |
| Membership | `membership` | (tenant, user), `status` ∈ {`INVITED`,`ACTIVE`,`DEACTIVATED`} (INVITED grants no access; D5), `org_unit_id`, `employee_role` (business grade used by policy rules, e.g. `STAFF`,`MANAGER`,`EXECUTIVE` — tenant-configurable list), `version` |
| App role | `membership_role` | ∈ {`TENANT_ADMIN`,`EMPLOYEE`,`REVIEWER`,`AUDITOR`}; platform admin is a user flag, not a tenant role |
| Org unit | `org_unit` | tenant-scoped tree (`parent_id`) |
| Policy | `policy` → `policy_version` → `policy_rule` | version `status` ∈ {`DRAFT`,`PUBLISHED`}; `effective_from` (date, tenant TZ); rule dims: `category`, `country`, `employee_role`, `org_unit_id` (nullable = any), `limit_amount`, `limit_currency` |
| Expense category | `expense_category` | tenant-configurable codes (seeded: `HOTEL`,`MEALS`,`AIRFARE`,`GROUND_TRANSPORT`,`OFFICE_SUPPLIES`,`OTHER`) |
| Expense | `expense` | header: tenant, employee membership, `status`, `current_revision_no`, `rowversion` |
| Expense revision | `expense_revision` | immutable once submitted: `transaction_date`, `category`, `merchant`, `merchant_normalized`, `amount`, `currency`, `country` (ISO-3166 α-2), `description`, `receipt_ref`, snapshot of employee org unit & employee_role, `submitted_at` |
| Expense states | — | `DRAFT`,`SUBMITTED`,`NEEDS_CLARIFICATION`,`APPROVED`,`REJECTED` |
| Policy assessment | `policy_assessment` + `policy_assessment_rule_result` | overall ∈ {`COMPLIANT`,`VIOLATION`,`NOT_EVALUATED`}, `incomplete` flag, reasons ∈ {`NO_APPLICABLE_POLICY`,`NO_MATCHING_RULE`,`CURRENCY_MISMATCH`}; per-rule outcome ∈ {`WITHIN_LIMIT`,`EXCEEDS_LIMIT`,`CURRENCY_MISMATCH`}; stores policy_version_id + rule snapshot JSON |
| Duplicate assessment | `duplicate_assessment` + `duplicate_match` | `status` ∈ {`NO_MATCH`,`POSSIBLE_DUPLICATE`}, `match_type` = `EXACT_BASELINE` (fuzzy optional) |
| ML assessment | `ml_assessment` (**one active per revision**, D14; superseded rows kept with `is_active=0`, `superseded_by`) + `ml_inference_attempt` (every try) | status ∈ {`PENDING`,`SUCCEEDED`,`FAILED`,`UNAVAILABLE`}; `score`, `risk_level` ∈ {`LOW`,`ELEVATED`}, `threshold`, `model_version`, `features_json`, `evidence_hash`, `latency_ms`, `error_code` |
| Model version | `model_version` | `version` (semver-like, e.g. `iforest-2026.11.1`), `sha256`, `threshold`, `metadata_json`, `status` ∈ {`REGISTERED`,`ACTIVE`,`RETIRED`} — exactly one ACTIVE |
| Decision | `review_decision` | `decision` ∈ {`APPROVE`,`REJECT`,`REQUEST_CLARIFICATION`}, `reason`, `acknowledged_signals` JSON, reviewer, revision, `observed_evidence_json` (immutable: observed assessment ids/statuses/risk levels, `evidenceToken`, optional `viewedExplanationId`; D1) |
| Feedback | `review_feedback` | immutable; per signal (`POLICY`,`DUPLICATE`,`ML`) usefulness ∈ {`USEFUL`,`NOT_USEFUL`,`INCONCLUSIVE`}; identity = (referenced assessment, reviewer) via filtered unique index per assessment FK column (D17); duplicate → 409 |
| Explanation | `explanation` | status ∈ {`GENERATED`,`WITHHELD`,`UNAVAILABLE`}, insert-only, **no `is_current`** (currentness derived, D4), `evidence_snapshot_hash`, `prompt_version`, `provider`, `model_id`, structured output JSON (`summary`, `findings[]`, `recommendedChecks[]`; D3), validation report |
| Audit event | `audit_event` | append-only; `actor_type` ∈ {`USER`,`SYSTEM`}, `actor_id`, `tenant_id` (nullable for platform events), `resource_type`, `resource_id`, `action`, `outcome`, `before_json`/`after_json` (redacted), `correlation_id`, `occurred_at` |
| Outbox | `outbox_task` | `type` (`ML_SCORE`), `payload_ref`, `status`, `attempts`, `next_attempt_at`, `idempotency_key` UNIQUE |

All tenant-owned tables carry `tenant_id` and use composite FKs `(tenant_id, x_id)` so no row can reference another tenant's row.

---

## 7. Key runtime flows (summary; sequences detailed in 03/07/08/09)

### 7.1 Submit expense
```mermaid
sequenceDiagram
    autonumber
    actor E as Employee
    participant API as Core API
    participant DB as SQL Server
    participant W as Outbox worker
    participant ML as ML Service
    E->>API: POST .../expenses/{id}/submit (Idempotency-Key, expectedVersion)
    API->>API: authN (session) → TenantAccessFilter (membership, tenant ACTIVE) → authZ (owner, EMPLOYEE)
    API->>API: validate (fields, amount>0, scale, currency, date ≤ tenant-local today)
    rect rgb(235,245,255)
    note over API,DB: ONE transaction
    API->>DB: freeze revision N (snapshot org unit / employee_role, merchant_normalized)
    API->>DB: PolicyEvaluator → policy_assessment + rule results
    API->>DB: DuplicateDetector → duplicate_assessment + matches
    API->>DB: ml_assessment(PENDING) + outbox_task(ML_SCORE)
    API->>DB: expense.status=SUBMITTED, audit_event(s)
    end
    API-->>E: 200 SUBMITTED (assessments: policy, duplicate, ml=PENDING)
    W->>DB: claim due PENDING outbox tasks (UPDLOCK, READPAST, READCOMMITTEDLOCK)
    W->>DB: build evidence bundle (tenant-scoped, point-in-time, no lock held)
    W->>ML: POST /v1/score {modelVersion, expense, history}
    alt success
        ML-->>W: score, features, signals
        W->>DB: completion tx under revision lock: attempt row + ml_assessment SUCCEEDED + audit
    else timeout / error / bad artifact
        W->>DB: attempt row + backoff, after max attempts ml_assessment FAILED/UNAVAILABLE + audit
    end
```

### 7.2 Review decision (concurrency-safe; D1)
```mermaid
sequenceDiagram
    autonumber
    actor R as Reviewer
    participant API as Core API
    participant DB as SQL Server
    participant W as Outbox worker
    R->>API: GET .../assessments
    API-->>R: assessments + evidenceToken
    R->>API: POST .../decisions (decision, reason, acknowledgedSignals, expectedVersion, revisionNo, evidenceToken)
    API->>API: authN, tenant filter, authZ (REVIEWER, not own expense)
    rect rgb(235,245,255)
    note over API,DB: ONE transaction
    API->>DB: lock expense_revision (UPDLOCK, READCOMMITTEDLOCK)
    API->>DB: read active assessments, recompute evidenceToken
    alt token differs
        API-->>R: 409 EVIDENCE_CHANGED (no decision, no state change)
    else token matches
        API->>DB: compute required acknowledgements from the same rows
        API->>DB: expense update with rowversion check, insert review_decision with observed_evidence_json, audit
    end
    end
    W->>DB: completion tx for the same revision waits for the revision lock
```
Lock order: revision, then `ml_assessment`, then `expense`, then inserts; no ML or LLM call while a lock is held. The decision commit is the linearization point for all ML evidence changes of that revision; ML completion after a decision is recorded and never changes the decision or expense state. Semantics and acknowledgement rules: [07](07-Expense-Lifecycle-and-Review-Workflow.md); wire codes: [10](10-API-Specification.md). Decision record: ADR-025.

### 7.3 Explanation (D3, D4, D6)
Reviewer `POST .../revisions/{n}/explanations` (no idempotency key) → build **evidence snapshot** (authoritative facts only, this tenant, this revision) → hash → snapshot-hash cache + in-process single-flight → provider (`fake`/`claude`/`disabled`) with timeout → structured findings → **semantic gate** → server renders fact sentences → persist `GENERATED` or `WITHHELD`/`UNAVAILABLE` (insert-only). The final persistence transaction re-checks tenant ACTIVE, membership ACTIVE and permission (D15). **Currentness is derived on read**: latest `GENERATED` row of the latest submitted revision whose `evidence_snapshot_hash` equals the hash recomputed from current assessments. UI always shows the deterministic evidence summary; LLM text only if `GENERATED`, after the deterministic facts, labelled "AI-generated, advisory". Details: [09](09-LLM-Explanation-Design.md).

---

## 8. Cross-cutting concerns (owners)

| Concern | Decision | Detailed in |
|---|---|---|
| Authentication & sessions | ADR-004 | 05 |
| Authorization & tenant isolation | Permission matrix, `TenantAccessFilter`, method security, scoped repositories, 404 policy | 05 |
| Validation & error format | Bean Validation + domain validation; RFC 9457 `application/problem+json` with stable `code` | 03, 10 |
| Transactions | One DB tx per command; state + audit + outbox together | 03, 07 |
| Time | Server UTC `datetime2`; tenant-local dates computed with tenant IANA zone; injectable `Clock` | 03 |
| IDs | UUIDv7 (time-ordered) generated in app | 04 |
| Secrets | Env vars / Docker secrets / K8s secrets; never in repo, logs or SPA | 05, 12 |
| Logging & tracing | JSON logs, correlation ID, no PII/payloads, latency metrics | 12 |
| Accessibility | MUI + WCAG 2.1 AA practices, icon+text for status | 11 |

---

## 9. Repository layout

```
spendguard/
├─ backend/            Spring Boot modular monolith (Gradle)
├─ frontend/           React SPA (Vite)
├─ ml/
│  ├─ spendguard_features/   shared feature library (training + serving)
│  ├─ datagen/               synthetic dataset generator (CLI)
│  ├─ training/              train / evaluate / export CLI + reports
│  └─ service/               FastAPI inference service
├─ e2e/                Playwright end-to-end tests
├─ deploy/             docker-compose, nginx, k8s (kind) manifests
├─ scripts/            seed, reset-demo, benchmark
└─ doc/                design docs, ADRs, traceability, reports
```

---

## 10. Document map

| # | Document | Content |
|---|---|---|
| 00 | [README](00-README.md) | Index & reading order |
| 01 | Architecture Overview (this) | Drivers, context, containers, decisions, vocabulary |
| 02 | [Architecture Decision Records](02-Architecture-Decision-Records.md) | Full ADRs |
| 03 | [Backend Component Design](03-Backend-Component-Design.md) | Modules, layers, interfaces, transactions, outbox |
| 04 | [Data Model](04-Data-Model.md) | ERD, tables, constraints, indexes |
| 05 | [Security & Tenancy](05-Security-and-Tenancy.md) | AuthN/Z, isolation, permission matrix, threats |
| 06 | [Policy Engine & Duplicate Detection](06-Policy-Engine-and-Duplicate-Detection.md) | Rule semantics, algorithms, examples |
| 07 | [Expense Lifecycle & Review Workflow](07-Expense-Lifecycle-and-Review-Workflow.md) | State machine, concurrency, idempotency, audit |
| 08 | [ML Pipeline & Inference](08-ML-Pipeline-and-Inference.md) | Data generator, features, training, evaluation, serving, monitoring |
| 09 | [LLM Explanation Design](09-LLM-Explanation-Design.md) | Evidence snapshot, prompt/output contract, validation, eval suite |
| 10 | [API Specification](10-API-Specification.md) | REST resources, contracts, errors |
| 11 | [Frontend Design](11-Frontend-Design.md) | SPA structure, state, screens, a11y |
| 12 | [Deployment, DevOps & Observability](12-Deployment-DevOps-Observability.md) | Compose, K8s, CI/CD, config, logging, benchmark |
| 13 | [Testing Strategy & Traceability](13-Testing-Strategy-and-Traceability.md) | Test pyramid, AC → test matrix |

---

## 11. Cross-document resolutions (v0.2; rows marked "superseded by D#" are overridden by section 12)

Decided after the detailed docs were drafted in parallel. Where section 12 differs, section 12 wins; superseded rows are kept for history.

| # | Topic | Resolution |
|---|---|---|
| R1 | Expense concurrency token on the wire | `version` is an **opaque string** (base64 of SQL Server `rowversion`), sent back as `expectedVersion` in command bodies. No ETag/If-Match. Updates use native `UPDATE … WHERE rowversion = @expected` (not JPA `@Version`). Mismatch → 409 `STALE_VERSION`. |
| R2 (partly superseded by D2: lease recovery solely by the 03 reaper; claim hints per D2) | Outbox task lifecycle | `outbox_task.status` ∈ {`PENDING`,`IN_PROGRESS`,`DONE`,`DEAD`}; lease via `locked_by` + `locked_until`; retry schedule via `next_attempt_at`; `attempts`, `max_attempts`, `last_error_code`. Expired leases are reclaimable (crash recovery). |
| R3 | ML assessment status semantics | `PENDING` = queued/in flight. `SUCCEEDED` = valid score (may carry qualifiers, e.g. limited history). `FAILED` = ML service reached but returned an error/invalid result for this input. `UNAVAILABLE` = infrastructure (timeout, unreachable), unusable/corrupt/missing artifact, no active model, or `INSUFFICIENT_HISTORY` (fewer than MIN_PEER peer rows — non-retryable; AC-08.3 "marks it unavailable"). Limited-but-sufficient history yields `SUCCEEDED` with a qualifier. Neither FAILED nor UNAVAILABLE is ever displayed or counted as a score. `ml_assessment.model_version_id` nullable only for no-active-model. |
| R4 (superseded by D14: one active row per revision, not per revision+model; D8 for as_of semantics of retries) | ML assessment history | Columns `is_active`, `superseded_by`, `generation`, `qualifiers_json`; filtered UNIQUE (revision, model_version) WHERE `is_active=1`. Scoring time `as_of = revision.submitted_at` for initial and re-assessment (history seen is identical). |
| R5 | Policy assessment linkage | A tenant may have several policies; `policy_assessment_policy_version` links one assessment to each policy version used. |
| R6 | Deterministic assessment failure | Policy and duplicate evaluation run inside the submit transaction; an internal error rolls the submit back (expense stays DRAFT/NEEDS_CLARIFICATION, error returned). Hence every successfully submitted revision always has both assessments (satisfies AC-05.1). Only ML has persisted failure statuses. |
| R7 (extended by D1: decision under revision lock with evidenceToken) | Decisions | Exactly **one `review_decision` per revision** (any type), filtered unique index. Reviewer ≠ expense owner (by `user_id`) is enforced in the application (cross-table) and covers decisions, clarification, feedback, explanation requests and ML retries. Acknowledgements are required only for `APPROVE`; a non-empty reason is required for every decision. |
| R8 | Audit event shape | Adds `expense_id`, `revision_no` (nullable) and `outcome` ∈ {`SUCCESS`,`DENIED`,`CONFLICT`,`FAILURE`}. Denied/failed attempts are written in a separate transaction after rollback, never as SUCCESS. |
| R9 (superseded by D6 for explanation requests (no idempotency key); contract owned by 10 section 1.2) | Idempotency | `idempotency_record(tenant_id, user_id, key, request_hash, response_status, response_body, created_at, expires_at)`; `Idempotency-Key` required on submit, ML retry, reassessment, explanation request. Same key + different body → 422 `IDEMPOTENCY_KEY_REUSED`. |
| R10 (extended by D10 and D12: EVIDENCE_READ not for EMPLOYEE; employee workflow history) | Visibility | Employees see their own expense status, policy result and decisions/clarification requests; **not** duplicate matches, ML scores or explanations. Reviewers see all non-draft expenses of the tenant (no org-unit scoping in MVP). TENANT_ADMIN reads administrative audit events only; AUDITOR reads all tenant audit + financial history read-only. |
| R11 | Policy versions | First version of a policy may be backdated; subsequent versions must have `effective_from` > latest published and ≥ tenant-local today. One open DRAFT per policy. Org-unit rules match the unit and its descendants. |
| R12 | Duplicates | Compare against the latest frozen (submitted) revision of every *other* expense of the **same employee**, any non-DRAFT status; only the later submission is flagged. Concurrent identical submissions are serialized with `sp_getapplock` on the match key. |
| R13 | Demo reset | `reset-demo` drops and recreates the database (append-only audit is never mutated in place); available only in `local`/`demo` profiles. |
| R14 | Ports | gateway 8080 (host), core-api 8081, management/actuator 8082 (internal), ml-service 8000 (internal, bearer token). |
| R15 | LLM egress guard | External provider only receives evidence for tenants on a configured synthetic-tenant allowlist; otherwise provider resolves to `disabled`. |
| R16 (superseded by D3 and D4: structured findings; no is_current) | Explanation persistence | `explanation` adds `evidence_snapshot_json`, `prompt_sha256`, `input_tokens`, `output_tokens`, `latency_ms`, `reasons_json`. |
| R17 | Frontend status updates | Polling (RTK Query `pollingInterval`) while ML is `PENDING`; no SSE/WebSocket in MVP. |
| R18 | API contract ownership | [10 API Specification](10-API-Specification.md) owns endpoint paths, DTO names, error codes and acknowledgement codes; docs 11 and 13 must use them verbatim. |

---

## 12. Design Baseline v1.0 decisions (binding; supersede §11 where they differ)

Source: architecture review SG-001…SG-018 (`../SpendGuard_AI_Architecture_Review_Findings.md`, `../SpendGuard_AI_Architecture_Review_Response.md`, owner approval). Requirements remain authoritative over everything here.

### 12.1 Contract ownership (single-owner rule)

| Contract | Owner | Others must |
|---|---|---|
| Wire contract: paths, DTO fields, HTTP status, error codes, ack codes, headers | 10 | use names verbatim, link to 10 |
| Workflow semantics: state machine, acknowledgement rules, decision protocol, workflow history, audit catalogue | 07 | link, not restate |
| Permissions (role × action) | 05 | link |
| Tables, columns, constraints, isolation, locking hints | 04 | link |
| Transaction boundaries, outbox/worker mechanics, timings | 03 | link |
| Policy & duplicate semantics, publish validation rules | 06 | link |
| ML semantics: features, ML-service codes, status mapping, monitoring metric definitions | 08 | link |
| LLM snapshot, output contract, validation gate | 09 | link |
| Tests & traceability | 13 | link |

Semantic owners define meaning using the wire code names owned by 10; 10 defines each code and links to its semantic owner.

### 12.2 Decisions

| ID | Finding | Decision |
|---|---|---|
| D1 | SG-001 | **Revision lock protocol.** The frozen `expense_revision` row is the concurrency boundary for decision-relevant evidence. Every transaction that (a) records a review decision, (b) completes an ML attempt (success or terminal failure), (c) retries or (d) reassesses ML for a revision **first** executes `SELECT … FROM expense_revision WITH (UPDLOCK, READCOMMITTEDLOCK) WHERE tenant_id=? AND id=?` (a lock only; the immutable row is never updated). Lock order: revision → `ml_assessment` → `expense` → inserts (decision, attempt, outbox, audit). No external IO (ML or LLM call) while any lock is held: bundle building and the ML HTTP call happen before the completion transaction. **Linearization point** of a decision = its commit while holding the revision lock; all ML evidence changes for that revision are totally ordered with it. **Stale evidence detection:** `GET …/assessments` returns `evidenceToken` = SHA-256 over the canonical list of (assessment id, status, risk level) of the revision's active assessments; every decision carries `evidenceToken`; mismatch under the lock → `409 EVIDENCE_CHANGED` (no decision, no state change). Required acknowledgements are computed under the lock from the same rows. `review_decision.observed_evidence_json` (immutable) stores the observed ids/statuses/risk levels, the token, and `viewedExplanationId` if supplied (validated to belong to the revision); the decision audit event carries the same. No aggregate version counter. |
| D2 | SG-002 | Claim: `WITH (UPDLOCK, READPAST, READCOMMITTEDLOCK)`, no `ROWLOCK`; only due `PENDING` rows are claimed; lease recovery solely by the 03 reaper. Fallback: `UPDLOCK, READCOMMITTEDLOCK` without READPAST. Status: **implementation verification pending** — acceptance gate is the Testcontainers SQL Server 2022 test with RCSI asserted ON. |
| D3 | SG-003 | **Semantically constrained structured explanations.** The LLM selects, prioritises, organises and recommends; it never states facts. Output = `summary` (narrative, no digits/currency/dates) + `findings[]` of a **closed finding-type catalogue** bound to evidence (`POLICY_LIMIT_EXCEEDED`→`POL-n` with outcome `EXCEEDS_LIMIT`; `POLICY_WITHIN_LIMIT`; `POLICY_NOT_EVALUATED`; `POLICY_CURRENCY_MISMATCH`; `POSSIBLE_DUPLICATE`; `NO_DUPLICATE_FOUND`; `ML_RISK_ELEVATED`; `ML_RISK_LOW`; `ML_NOT_AVAILABLE`; `ML_SIGNAL`; `CONFLICTING_SIGNALS`; `MISSING_EVIDENCE`), each with `evidenceRefs`, `priority`, optional `note` (no digits) + `recommendedChecks[]` from a **closed catalogue of authorized manual checks** (no approve/reject/pay value exists). The authoritative fact sentence of each finding is **rendered deterministically** by the server from the snapshot. The gate rejects: type↔evidence outcome mismatch (contradictory relationships and incorrect policy outcomes, with or without numbers), unknown refs, omission of mandatory findings (every violation, every possible duplicate, ML status, every missing evidence domain), `CONFLICTING_SIGNALS` without real divergence, digits/currency/dates in free text, lexicon hits (fraud/intent conclusions, approval/payment advice). Documented residual limit: free text (`summary`, `note`) is bounded and heuristically screened, not semantically proven; it is displayed after the deterministic facts and labelled AI-generated. |
| D4 | SG-004 | `explanation.is_current` removed. Current explanation = latest `GENERATED` row whose `revision_no` = the expense's latest submitted revision **and** whose `evidence_snapshot_hash` = hash recomputed from current persisted assessments. Rows are insert-only. |
| D5 | SG-005 | **Tenant-scoped invitations.** `membership.status` ∈ {`INVITED`,`ACTIVE`,`DEACTIVATED`}; inviting never creates or links an account; the response always contains a one-time token (identical shape). Redemption: `NEW_ACCOUNT` mode (unauthenticated, sets password; only if no account has the invited email) or `EXISTING_ACCOUNT` mode (authenticated session of the account with the invited email + explicit consent; password never touched; session id rotated). Token: 256-bit, SHA-256 at rest, bound to membership + normalized email, single use (conditional consume), 72 h, reissue invalidates the prior token, revoked on membership deactivation, carried in POST bodies / URL fragment only, never logged. Failure responses use one generic code. Tenant-admin credential reset **removed**; platform-admin reset invalidates all sessions and outstanding tokens of the user. Documented limitation: tokens are handed over by the inviting admin (trusted delivery; synthetic local demo); an admin redeeming their own invitation can still infer whether the email has an account — mitigated by auditing every redemption attempt and locking an invitation after 5 failed redemptions; production delivery to the email owner removes the admin from the token path. |
| D6 | SG-006 | Idempotency contract owned by 10 §1.2: scope (tenant, user, operation, key); `request_hash` = SHA-256(canonical {operation, path params, body}); retention 24 h; `Idempotent-Replayed: true`; authN, tenant filter and permission re-checked before replay; in-flight → block then replay, or `409 IDEMPOTENCY_IN_PROGRESS`; errors not stored; a different key on an already-applied business command → normal guards (`409`). Operations: `SUBMIT`, `ML_RETRY`, `ML_REASSESS`, optional `CREATE_EXPENSE`. **Explanation requests take no idempotency key** (supersedes R9 for explanations); duplicates absorbed by the snapshot-hash cache + in-process single-flight; duplicate provider calls (and billing) remain possible on client retries, multiple instances or crashes — documented. |
| D7 | SG-007 | 08 is the single owner of ML-service codes and the status mapping; 03 links to it. No fallback model. |
| D8 | SG-008 | Option D. Authoritative record of a successful inference = `features_json`, `feature_schema_version`, `model_version_id`, `evidence_hash`, score/threshold/risk level, and the `ml_inference_attempt` rows. Retries of unsuccessful attempts and reassessments rebuild the bundle with the same `as_of` and may include late-committed history; raw historical evidence is not guaranteed to be exactly reconstructible. |
| D9 | SG-009 | Ack codes are 10's: `POLICY_VIOLATION`, `ASSESSMENT_INCOMPLETE`, `POSSIBLE_DUPLICATE`, `ELEVATED_ML_RISK`, `ASSESSMENT_UNAVAILABLE`. |
| D10 | SG-010 | `EVIDENCE_READ` is not granted to EMPLOYEE. |
| D11 | SG-011 | ML retry/reassess: REVIEWER only, never on own expense. |
| D12 | SG-012 | Three read models: (1) **workflow history** `GET …/expenses/{id}/history` (revisions, status transitions, decisions with reasons, clarification messages) for the owner EMPLOYEE (no duplicate/ML/explanation content) and REVIEWER (plus assessment summaries); (2) **expense journey** (full audit) AUDITOR only; (3) **administrative audit events** TENANT_ADMIN. |
| D13 | SG-013 | Draft deletion removed from the MVP. |
| D14 | SG-014 | Exactly **one active `ml_assessment` per revision** (filtered unique `(revision_id) WHERE is_active=1`; supersedes R4's per-model uniqueness). State × action matrix (semantics in 07, ML codes in 08): `PENDING` → retry and reassess `409 ML_ASSESSMENT_IN_PROGRESS`; `SUCCEEDED` → retry `409 ML_ASSESSMENT_NOT_RETRYABLE`, reassess allowed; `FAILED` or retryable `UNAVAILABLE` → retry the same row (pinned model, `generation+1`) or reassess; `UNAVAILABLE INSUFFICIENT_HISTORY` → retry `409`, reassess allowed; `UNAVAILABLE NO_ACTIVE_MODEL` (null model) → retry pins the current ACTIVE model, else `409 NO_ACTIVE_MODEL`. Reassess target = ACTIVE (default) or an explicitly selected verified `REGISTERED` version; it supersedes the active row (`is_active=0`, `superseded_by`) and inserts the new row in one transaction. Allowed on any frozen revision regardless of expense status; never changes a decision. All under the D1 lock. |
| D15 | SG-015 | Suspension blocks subsequent protected user operations only. Accepted background ML work completes; nothing is deleted. In-flight LLM request: the final persistence transaction re-checks tenant ACTIVE, membership ACTIVE and permission; on failure the output is discarded, the row is stored `UNAVAILABLE` (`ACCESS_REVOKED_DURING_GENERATION`) and the caller receives the normal 403/404. |
| D16 | SG-016 | Monitoring cohort = `ml_assessment` rows `SUCCEEDED` with `completed_at` in `[from,to)`, per model version, **including superseded rows** (real inferences of that version). Feedback cutoff = `feedbackAsOf` (default request time, echoed). Coverage = distinct cohort assessments with ≥1 ML feedback ÷ cohort size. Usefulness rate per risk level = USEFUL feedback records ÷ (USEFUL + NOT_USEFUL) feedback records on cohort assessments of that level; INCONCLUSIVE reported separately. Zero denominator → `null` with `status: UNAVAILABLE`. Disclaimer: not fraud ground truth, not model accuracy. Definitions owned by 08. |
| D17 | SG-017 | Feedback is immutable; identity = (referenced assessment, reviewer): filtered unique index per assessment FK column (`policy_assessment_id`, `duplicate_assessment_id`, `ml_assessment_id`) with `reviewer_membership_id`; duplicate → `409`. |
| D18 | SG-018 | `REVISION_NOT_CURRENT`; blank reason → `422 VALIDATION_FAILED`; policy publish codes defined in 10; tenant time zone immutable; explanation request REVIEWER only; ML worker timings owned by 03. |

---

## Change log 1.0-rc1

| Id | Sections changed |
|---|---|
| SG-001 / D1 | 4 (ADR-010, ADR-025), 6 (decision `observed_evidence_json`), 7.1, 7.2 (new sequence), 11 R7 note |
| SG-002 / D2 | 4 (ADR-007), 7.1 claim hints, 11 R2 note |
| SG-003 / D3 | 4 (ADR-015, 016, 026), 6 (explanation), 7.3 |
| SG-004 / D4 | 4 (ADR-027), 6, 7.3, 11 R16 |
| SG-005 / D5 | 4 (ADR-028), 6 (membership INVITED) |
| SG-006 / D6 | 4 (ADR-010), 7.3, 11 R9 |
| SG-010, SG-012 / D10, D12 | 11 R10 note |
| SG-014 / D14 | 4 (ADR-029), 6 (ml_assessment), 11 R4 |
| SG-017 / D17 | 6 (feedback) |
| 12.1 | 4 (ADR-030) |
| D7, D8, D9, D11, D13, D15, D16, D18 | no text in sections 1-11 beyond cross-references; owned by 03-11 |
| Consistency pass (stage 2A) | Names aligned to 10/05 registry; single-owner links checked |
