# SpendGuard AI — Backend Component Design

**Status:** 1.0 (Design Baseline) · **Version:** 1.0 · **Date:** 2026-11-25
**Parent:** [01-Architecture-Overview.md](01-Architecture-Overview.md) (canonical) · ADRs: [02](02-Architecture-Decision-Records.md)
**Related:** [04 Data Model](04-Data-Model.md) · [05 Security](05-Security-and-Tenancy.md) · [06 Policy/Duplicate](06-Policy-Engine-and-Duplicate-Detection.md) · [07 Lifecycle](07-Expense-Lifecycle-and-Review-Workflow.md) · [08 ML](08-ML-Pipeline-and-Inference.md) · [09 LLM](09-LLM-Explanation-Design.md) · [10 API](10-API-Specification.md) · [12 Deployment](12-Deployment-DevOps-Observability.md) · [13 Testing](13-Testing-Strategy-and-Traceability.md)

All Java signatures below are **pseudo-code** that fixes responsibilities and contracts, not final source.

---

## 1. Principles

1. Modular monolith: one deployable, package-per-module, boundaries machine-verified (section 14).
2. Layering inside a module: `web` → `application` → `domain` → `persistence`. Dependencies point only downward; `domain` has no Spring or JPA annotations other than what persistence mapping requires (mapping entities live in `persistence`, mapped to domain objects where the domain is non-trivial).
3. Cross-module calls go only through a module's **public API** (the module root package: service interfaces and published DTOs). Everything else is in non-exported subpackages.
4. One command = one database transaction opened in the `application` layer. State change, audit, outbox and idempotency record commit together.
5. Every tenant-owned read/write takes a `TenantId` taken from `TenantContext`, never from a request body.
6. External IO (ML, LLM) never happens inside a database transaction and never while a lock is held (section 7.1, D1).
7. This document owns transaction boundaries, the revision-lock protocol, outbox/worker mechanics and timings. Wire codes are owned by [10](10-API-Specification.md), workflow semantics by [07](07-Expense-Lifecycle-and-Review-Workflow.md), permissions by [05](05-Security-and-Tenancy.md), ML codes and status mapping by [08](08-ML-Pipeline-and-Inference.md); they are linked here, not restated.

---

## 2. Package structure

Root: `com.spendguard`. Each module `X` follows:

```
com.spendguard.X                       <- PUBLIC API: facade interfaces, published records, events
com.spendguard.X.web                   <- controllers, request/response DTOs, mappers (internal)
com.spendguard.X.application           <- application services (transaction boundaries), command/query handlers
com.spendguard.X.domain                <- entities/value objects, domain services, state machines
com.spendguard.X.persistence           <- JPA entities, Spring Data repositories, native SQL repos
com.spendguard.X.infra                 <- (optional) adapters to external systems
```

### 2.1 Module inventory

| Module | Responsibility | Notable internal classes |
|---|---|---|
| `shared` | Kernel: `Money`, `Currency`, `TenantId`, `UserId`, `TenantContext`, `CurrentActor`, `Clock`/`TenantTime`, error types, `ProblemDetailsFactory`, `IdGenerator` (UUIDv7), `CorrelationId` | no business logic |
| `platform` | Tenant provisioning, suspension/reactivation, platform admin APIs | `Tenant`, `TenantLifecycleService`, `TenantRepository` |
| `identity` | Users, authentication, sessions, memberships, roles, org units, employee-role list | `UserAccount`, `Membership`, `OrgUnit`, `AuthService`, `MembershipAdminService`, `InvitationService`, `TenantAccessFilter`, `PasswordHasher` |
| `policy` | Policies, versions, rules, expense category catalogue, `PolicyEvaluator` | `Policy`, `PolicyVersion`, `PolicyRule`, `PolicyVersionSelector`, `RuleMatcher`, `PolicyPublishService` |
| `expense` | Expenses, revisions, state machine, submission, idempotency, history lookup | `Expense`, `ExpenseRevision`, `ExpenseStateMachine`, `SubmissionService`, `IdempotencyService`, `ExpenseHistoryAdapter` |
| `assessment` | Policy and duplicate assessments, ML orchestration, outbox worker, evidence bundle, ML client | `AssessmentOrchestrator`, `DuplicateDetector`, `OutboxWorker`, `EvidenceBundleBuilder`, `MlClient` |
| `review` | Review queue, decisions, acknowledgement rules, feedback | `ReviewDecisionService`, `AcknowledgementPolicy`, `FeedbackService`, `ReviewQueueQuery` |
| `explanation` | Deterministic evidence summary, LLM port and adapters, output validation | `EvidenceSnapshotBuilder`, `ExplanationService`, `ExplanationProvider`, `OutputValidator` |
| `modelregistry` | Model versions, activation | `ModelVersion`, `ModelRegistryService` |
| `monitoring` | Inference metrics, drift indicator, feedback statistics | `MonitoringQueryService`, `DriftCalculator` |
| `audit` | Append-only audit events, query API | `AuditRecorder`, `AuditQueryService`, `AuditEventEntity` |

### 2.2 Module dependency graph (binding, refines doc 01 section 5)

```mermaid
flowchart LR
    shared["shared"]
    platform["platform"]
    identity["identity"]
    policy["policy"]
    expense["expense"]
    assessment["assessment"]
    review["review"]
    explanation["explanation"]
    modelregistry["modelregistry"]
    monitoring["monitoring"]
    audit["audit"]

    identity --> platform
    expense --> policy
    expense --> assessment
    assessment --> policy
    assessment --> modelregistry
    review --> expense
    review --> assessment
    explanation --> assessment
    explanation --> expense
    monitoring --> assessment
    monitoring --> review
    monitoring --> modelregistry
    platform --> audit
    identity --> audit
    policy --> audit
    expense --> audit
    assessment --> audit
    review --> audit
    explanation --> audit
    modelregistry --> audit
```

Every module also depends on `shared` (omitted for readability). `audit` depends only on `shared`.

**Cycle avoidance.** `assessment` needs other expenses (duplicate detection, ML history) but `expense` already depends on `assessment`. Resolution: `assessment` publishes the SPI `ExpenseHistoryPort` and `expense` implements it (`ExpenseHistoryAdapter`), so the dependency arrow stays `expense → assessment`. Two small additions to doc 01 section 5 are listed in the open points: `explanation → expense` (read-only revision facts) and `monitoring → modelregistry`.

### 2.3 Spring Modulith descriptors

Each module root has `package-info.java` (pseudo-code):

```java
@ApplicationModule(displayName = "expense",
                   allowedDependencies = {"shared", "policy", "assessment", "audit"})
package com.spendguard.expense;
```

Public API types in the module root package are the only types other modules may reference; `@NamedInterface("spi")` marks SPI subpackages (e.g., `assessment.spi` containing `ExpenseHistoryPort`).

---

## 3. Layering and responsibilities

```mermaid
flowchart TB
    subgraph web["web layer"]
        C["Controllers: validation, DTO mapping, no business rules"]
    end
    subgraph app["application layer"]
        S["Application services: authorization checks, transaction boundary, orchestration, audit calls"]
    end
    subgraph dom["domain layer"]
        D["Entities, value objects, state machine, evaluators, pure logic"]
    end
    subgraph per["persistence layer"]
        R["Repositories: tenant-scoped, native SQL for concurrency-critical statements"]
    end
    C --> S
    S --> D
    S --> R
    R --> DB[("SQL Server")]
```

- **web**: `@RestController`, Bean Validation of shape (types, lengths, required). Produces DTOs; never exposes entities. Maps exceptions via a single `@RestControllerAdvice`.
- **application**: `@Service` with `@Transactional`; calls `@PreAuthorize`-guarded facade or checks `AccessPolicy` explicitly; this is the only layer that calls `AuditRecorder`.
- **domain**: framework-free logic: `ExpenseStateMachine.transition(state, event)`, `PolicyEvaluator.evaluate(facts, version)`, `DuplicateKey`, `AcknowledgementPolicy.required(assessments)`.
- **persistence**: Spring Data JPA repositories that **require** `TenantId` as first parameter (compile-time guard); JDBC for the outbox claim, rowversion-conditional update and report queries.

---

## 4. Public module interfaces (pseudo-code)

### 4.1 shared

```java
record TenantId(UUID value) {}
record UserId(UUID value) {}
record Money(BigDecimal amount, CurrencyCode currency) {
    Money { Currencies.requireValidScale(amount, currency); }       // ADR-009
    int compareToSameCurrency(Money other);                         // throws CurrencyMismatch
}
interface TenantContext {                                           // request scoped, set by TenantAccessFilter
    TenantId tenantId(); ZoneId tenantZone(); CurrencyCode defaultCurrency();
    UserId userId(); UUID membershipId(); Set<AppRole> roles();
    UUID orgUnitId(); String employeeRole();                         // current membership snapshot source
}
interface TenantTime {
    LocalDate today(TenantContext ctx);
    Instant now();                                                   // from injected Clock (UTC)
}
```

### 4.2 platform

```java
interface TenantLifecycleService {                                  // platform admin only
    TenantView provision(ProvisionTenantCommand cmd);               // slug unique -> DUPLICATE_RESOURCE
    TenantView suspend(TenantId id, String reason);
    TenantView reactivate(TenantId id);
    Optional<TenantSummary> findSummary(TenantId id);               // used by TenantAccessFilter
}
record TenantSummary(TenantId id, String slug, TenantStatus status, CurrencyCode defaultCurrency, ZoneId zone) {}
```

### 4.3 identity

```java
interface AuthService { AuthenticatedUser login(String email, char[] password); void logout(); }
interface MembershipDirectory {                                      // used by TenantAccessFilter
    Optional<ActiveMembership> findActive(TenantId t, UserId u);     // status ACTIVE only, roles included
}
interface MembershipAdminService {                                   // TENANT_ADMIN
    InvitationView invite(InviteCommand c);                          // creates INVITED membership, never an account, always returns a one-time token (D5)
    InvitationView reissue(UUID membershipId);                       // invalidates the prior token
    MembershipView assignRole(UUID membershipId, AppRole role);      // cannot exceed actor scope -> PRIVILEGE_ESCALATION
    MembershipView revokeRole(UUID membershipId, AppRole role);
    MembershipView deactivate(UUID membershipId);
    OrgUnitView createOrgUnit(CreateOrgUnitCommand c);
}
interface InvitationService {                                        // redemption, modes NEW_ACCOUNT and EXISTING_ACCOUNT: rules in 05
    RedemptionResult redeem(RedeemCommand c);                        // conditional single-use consume, generic failure code
}
```

### 4.4 policy

```java
interface PolicyAdminService {                                       // TENANT_ADMIN
    PolicyView createPolicy(CreatePolicyCommand c);
    PolicyVersionView createDraftVersion(UUID policyId, LocalDate effectiveFrom);
    PolicyVersionView replaceDraftRules(UUID versionId, List<RuleDefinition> rules);
    PolicyVersionView publish(UUID versionId);                       // immutable afterwards, POLICY_VERSION_OVERLAP on clash
}
interface CategoryCatalog { boolean isActive(TenantId t, String code); List<CategoryView> list(TenantId t); }
interface PolicyEvaluator {                                          // pure with respect to supplied facts
    PolicyEvaluationResult evaluate(TenantId t, EvaluationFacts facts);   // loads applicable published version(s) read-only
}
record EvaluationFacts(LocalDate transactionDate, String category, String country,
                       String employeeRole, UUID orgUnitId, Money amount) {}
record PolicyEvaluationResult(PolicyOverall overall, boolean incomplete, List<Reason> reasons,
                              UUID policyVersionId, List<RuleResult> ruleResults, String ruleSnapshotJson) {}
```

Rule semantics and examples: [06](06-Policy-Engine-and-Duplicate-Detection.md).

### 4.5 expense

```java
interface ExpenseCommandService {                                    // EMPLOYEE (owner)
    ExpenseView createDraft(CreateExpenseCommand c);
    ExpenseView updateDraft(UUID expenseId, UpdateExpenseCommand c); // c.expectedVersion
    SubmissionResult submit(SubmitCommand c);                        // idempotency key, expectedVersion, optional clarificationResponse
}
interface ExpenseQueryService {                                      // visibility rules applied inside
    Page<ExpenseSummary> list(ExpenseFilter f, PageRequest p);
    ExpenseDetail get(UUID expenseId);
    RevisionView getRevision(UUID expenseId, int revisionNo);
    ExpenseFacts factsForAssessment(UUID expenseId, int revisionNo); // read-only, used by explanation/review
}
interface ExpenseStateTransitionPort {                               // called ONLY by review module, inside its transaction
    TransitionResult applyDecision(TransitionRequest r);             // conditional update by rowversion + status
}
```

`ExpenseStateTransitionPort` is the only way another module can change an expense's status; it requires an active transaction (`MANDATORY`).

### 4.6 assessment

```java
interface AssessmentService {
    DeterministicAssessmentResult assessOnSubmit(RevisionSnapshot rev);  // same tx as submit
    AssessmentBundle currentFor(UUID revisionId);                    // policy, duplicate, ml (+ attempts), read-only
    MlRetryResult retryMl(UUID revisionId);                          // REVIEWER only, never own expense (D11), state x action per section 8.6
    MlRetryResult reassess(UUID revisionId, UUID modelVersionId);    // REVIEWER only, ACTIVE or verified REGISTERED version, supersedes the active row (D14)
}
interface ExpenseHistoryPort {                                       // SPI implemented by expense module
    List<HistoricalExpense> findSubmittedMatches(TenantId t, DuplicateProbe probe);
    List<HistoricalExpense> findEmployeeHistory(TenantId t, UUID employeeMembershipId,
                                                Instant submittedBefore, int days, int maxRows);
    List<HistoricalExpense> findPeerHistory(TenantId t, String category, Instant submittedBefore, int days, int maxRows);
}
```

### 4.7 review

```java
interface ReviewDecisionService {                                    // REVIEWER
    DecisionResult decide(DecideCommand c);                          // decision, reason (non-blank), acknowledgedSignals (APPROVE only), evidenceToken, optional viewedExplanationId, expectedVersion, revisionNo; one decision per revision
    FeedbackView recordFeedback(RecordFeedbackCommand c);
}
interface ReviewQueueQuery { Page<QueueItem> pending(QueueFilter f, PageRequest p); }
```

### 4.8 explanation

```java
interface ExplanationService {                                       // generate: REVIEWER only (D18), reads per 05
    ExplanationView generate(UUID expenseId, int revisionNo);        // POST, REVIEWER only, no idempotency key (D6), never inside a DB tx for the provider call
    ExplanationView getCurrent(UUID expenseId, int revisionNo);      // derived currentness (D4), section 11
    List<ExplanationView> history(UUID expenseId, int revisionNo);
    EvidenceSummary deterministicSummary(UUID expenseId, int revisionNo);
}
interface ExplanationProvider {                                      // port, section 11
    ProviderResult generate(ExplanationRequest req);
    String providerId();
}
```

### 4.9 modelregistry, monitoring, audit

```java
interface ModelRegistryService {
    ModelVersionView register(RegisterModelCommand c);               // platform admin / CLI, verifies metadata
    ModelVersionView activate(String version);                       // platform admin, one ACTIVE
    Optional<ModelVersionView> active();
    Optional<ModelVersionView> byId(UUID id);
}
interface MonitoringQueryService {
    InferenceStats stats(TenantId t, Instant from, Instant to, Optional<String> modelVersion);
    DriftReport drift(TenantId t, String modelVersion, Window reference, Window current);
    FeedbackStats feedback(TenantId t, Instant from, Instant to, Optional<String> modelVersion);
}
interface AuditRecorder {                                            // Propagation.MANDATORY
    void record(AuditEntry e);
    void recordIndependent(AuditEntry e);                            // REQUIRES_NEW, for DENIED/FAILURE outcomes only
}
interface AuditQueryService {                                        // TENANT_ADMIN, AUDITOR
    Page<AuditEventView> search(AuditFilter f, PageRequest p);
    List<AuditEventView> forResource(String type, UUID id);
    ExpenseJourney journey(UUID expenseId);                          // see doc 07 section 11
}
```

---

## 5. Component diagrams per module

### 5.1 identity and platform

```mermaid
flowchart LR
    WEB["web: AuthController, MembershipController, OrgUnitController, PlatformTenantController"]
    APP["application: AuthService, MembershipAdminService, TenantLifecycleService"]
    DOM["domain: Membership, OrgUnit, RolePolicy, Tenant status rules"]
    PER["persistence: UserRepo, MembershipRepo, TenantRepo, SessionStore Spring Session JDBC"]
    FLT["TenantAccessFilter uses MembershipDirectory and TenantLifecycleService.findSummary"]
    AUD["audit.AuditRecorder"]
    WEB --> APP --> DOM
    APP --> PER
    APP --> AUD
    FLT --> APP
```

### 5.2 policy

```mermaid
flowchart LR
    WEB["web: PolicyController, CategoryController"]
    APP["application: PolicyAdminService, PolicyPublishService, PolicyEvaluatorImpl"]
    DOM["domain: PolicyVersionSelector, RuleMatcher, LimitComparator, RuleValidator"]
    PER["persistence: PolicyRepo, PolicyVersionRepo, PolicyRuleRepo, CategoryRepo"]
    AUD["audit.AuditRecorder"]
    WEB --> APP --> DOM
    APP --> PER
    APP --> AUD
```

### 5.3 expense

```mermaid
flowchart LR
    WEB["web: ExpenseController"]
    APP["application: ExpenseCommandServiceImpl, SubmissionService, IdempotencyService, ExpenseQueryServiceImpl"]
    DOM["domain: Expense, ExpenseRevision, ExpenseStateMachine, MaterialityDiff, ExpenseValidator"]
    PER["persistence: ExpenseRepo, RevisionRepo, IdempotencyRepo, ExpenseStateJdbc conditional update"]
    ADP["infra: ExpenseHistoryAdapter implements assessment.spi.ExpenseHistoryPort"]
    ASM["assessment.AssessmentService"]
    POL["policy.CategoryCatalog"]
    AUD["audit.AuditRecorder"]
    WEB --> APP --> DOM
    APP --> PER
    APP --> ASM
    APP --> POL
    APP --> AUD
    ADP --> PER
```

### 5.4 assessment

```mermaid
flowchart LR
    APP["application: AssessmentOrchestrator, MlRetryService"]
    DET["domain: DuplicateDetector, MerchantNormalizer"]
    WRK["worker: OutboxWorker, OutboxReaper, BackoffPolicy"]
    EVB["EvidenceBundleBuilder"]
    MLC["infra: MlClient RestClient"]
    PER["persistence: PolicyAssessmentRepo, DuplicateAssessmentRepo, MlAssessmentRepo, AttemptRepo, OutboxJdbc"]
    POL["policy.PolicyEvaluator"]
    MR["modelregistry.ModelRegistryService"]
    HP["spi: ExpenseHistoryPort"]
    AUD["audit.AuditRecorder"]
    APP --> DET
    APP --> POL
    APP --> MR
    APP --> PER
    APP --> AUD
    WRK --> PER
    WRK --> EVB --> HP
    WRK --> MLC
    WRK --> AUD
```

### 5.5 review

```mermaid
flowchart LR
    WEB["web: ReviewController, FeedbackController"]
    APP["application: ReviewDecisionServiceImpl, FeedbackService, ReviewQueueQueryImpl"]
    DOM["domain: AcknowledgementPolicy, DecisionRules"]
    PER["persistence: DecisionRepo, FeedbackRepo, QueueJdbc"]
    EXP["expense.ExpenseStateTransitionPort and ExpenseQueryService"]
    ASM["assessment.AssessmentService.currentFor"]
    AUD["audit.AuditRecorder"]
    WEB --> APP --> DOM
    APP --> PER
    APP --> EXP
    APP --> ASM
    APP --> AUD
```

### 5.6 explanation

```mermaid
flowchart LR
    WEB["web: ExplanationController"]
    APP["application: ExplanationServiceImpl"]
    EVS["EvidenceSnapshotBuilder and DeterministicSummaryBuilder"]
    OV["OutputValidator"]
    PRT["ExplanationProvider port"]
    CL["infra: ClaudeProvider"]
    FK["infra: FakeProvider"]
    DS["infra: DisabledProvider"]
    PER["persistence: ExplanationRepo"]
    ASM["assessment.AssessmentService"]
    EXP["expense.ExpenseQueryService"]
    AUD["audit.AuditRecorder"]
    WEB --> APP --> EVS
    EVS --> ASM
    EVS --> EXP
    APP --> PRT
    PRT --> CL
    PRT --> FK
    PRT --> DS
    APP --> OV
    APP --> PER
    APP --> AUD
```

### 5.7 modelregistry, monitoring, audit

```mermaid
flowchart LR
    MRW["modelregistry web+application: ModelRegistryService"] --> MRP["persistence: ModelVersionRepo"]
    MON["monitoring application: MonitoringQueryService, DriftCalculator"] --> MJ["JDBC aggregate queries over ml_inference_attempt, ml_assessment, review_feedback"]
    AUDW["audit: AuditRecorder, AuditQueryService"] --> AUDP["persistence: audit_event INSERT and SELECT only"]
```

---

## 6. Request pipeline

### 6.1 Filter chain order

| # | Component | Responsibility | Failure result |
|---|---|---|---|
| 1 | `CorrelationIdFilter` | Read `X-Correlation-Id` (validate UUID/ULID format, max 64 chars, else generate); put in MDC and response header | never fails |
| 2 | `SecurityHeadersFilter` | CSP, `X-Content-Type-Options`, `Referrer-Policy`, etc. | n/a |
| 3 | Spring Session filter (`SessionRepositoryFilter`) | Load session from JDBC; resolve `Authentication` | anonymous |
| 4 | `CsrfFilter` | Validate token on non-safe methods | 403 `CSRF_TOKEN_INVALID` |
| 5 | `AuthenticationEntryPoint` / authorization rules | `/api/v1/**` requires authentication except login/CSRF token | 401 `AUTHENTICATION_REQUIRED` |
| 6 | `TenantAccessFilter` (only `/api/v1/tenants/{tenantId}/**`) | Parse UUID; load tenant summary; load **active** membership (user, tenant); compose `TenantContext` | 404 `RESOURCE_NOT_FOUND` if no membership or tenant unknown (identical response); 403 `TENANT_SUSPENDED` if tenant suspended |
| 7 | `PlatformAdminFilter` (only `/api/v1/platform/**`) | Requires `user_account.is_platform_admin` read from DB | 404/403 per [05](05-Security-and-Tenancy.md) |
| 8 | Method security (`@PreAuthorize("@perm.has('EXPENSE_SUBMIT')")`) | Role-based permission via `PermissionEvaluator` reading `TenantContext.roles()` | 403 `ACCESS_DENIED` |
| 9 | Controller | Bean Validation of DTO | 400 `VALIDATION_FAILED` |
| 10 | Application service | Resource-level checks (ownership, visibility, self-review), business rules | 404 / 403 / 409 / 422 |
| 11 | `ProblemDetailsAdvice` | Maps exceptions to RFC 9457 body with `code`, `correlationId` | see section 10 |

Notes:
- Order of checks inside step 10 is a **tested invariant**: scope (404) before permission (403) before state (409) before business validation (422). This preserves ADR-006.
- A suspended tenant is checked at step 6 on every request, so existing sessions are blocked immediately (AC-01.4). Suspension blocks subsequent protected **user** operations only; accepted background ML work (outbox worker) completes regardless of tenant status and nothing is deleted (D15). Platform admin lifecycle endpoints do not pass through the tenant filter.
- The session stores only the user id and CSRF token; authorities are never cached (ADR-004).
- Membership in the context is a snapshot for the request; if the membership changes mid-request the next request sees it (AC-02.5).

### 6.2 Request sequence

```mermaid
sequenceDiagram
    autonumber
    participant B as Browser SPA
    participant F as Filter chain
    participant DB as SQL Server
    participant C as Controller
    participant S as Application service
    B->>F: POST /api/v1/tenants/T/expenses/E/submit with cookie, CSRF header, Idempotency-Key
    F->>F: CorrelationIdFilter then session then CSRF
    F->>DB: load session, user
    F->>DB: tenant summary and active membership for T and user
    alt no membership
        F-->>B: 404 RESOURCE_NOT_FOUND
    else tenant suspended
        F-->>B: 403 TENANT_SUSPENDED
    else ok
        F->>C: TenantContext populated
        C->>C: method security and DTO validation
        C->>S: command with TenantContext
        S->>DB: transactional work
        S-->>C: result
        C-->>B: 200 JSON plus X-Correlation-Id
    end
```

---

## 7. Transaction boundaries

Default isolation `READ COMMITTED` with `READ_COMMITTED_SNAPSHOT` enabled on the database (readers do not block writers). Concurrency-critical statements use conditional updates, not isolation upgrades.

| Command (application service) | Transaction contains | Outside the transaction |
|---|---|---|
| `ExpenseCommandService.createDraft/updateDraft` | draft revision write, audit | none |
| `ExpenseCommandService.submit` | idempotency lookup/insert (24 h, section 16), revision freeze, policy + duplicate assessment, `ml_assessment` PENDING, `outbox_task`, expense status, audit rows | ML scoring (worker) |
| `ReviewDecisionService.decide` | **revision lock first**, evidence recheck, conditional expense update, `review_decision`, audit (section 7.1) | none |
| `ReviewDecisionService.recordFeedback` | feedback row (immutable, unique per assessment and reviewer, D17), audit | none |
| Outbox claim | single short statement (status, lease) | ML HTTP call |
| Outbox completion | **revision lock first**, `ml_assessment` update, attempt row, task status, audit (terminal states) — lock order per section 7.1 | none |
| `AssessmentService.retryMl/reassess` | **revision lock first**, `ml_assessment` change, new task, audit | none |
| `ExplanationService.generate` | **tx 1:** read assessments and build snapshot (read only); **provider call without tx**; **tx 2:** access recheck (D15), insert explanation row (insert-only), audit | provider call |
| `TenantLifecycleService.*`, `MembershipAdminService.*`, `PolicyAdminService.*` | state change + audit | none |
| `ModelRegistryService.activate` | old ACTIVE to RETIRED, new to ACTIVE, audit | none |

Rules:
- `@Transactional(rollbackFor = Exception.class)` on application-service methods; read queries `readOnly = true`.
- `AuditRecorder.record` is `Propagation.MANDATORY`; calling it without a transaction throws (catches mistakes at test time).
- `AuditRecorder.recordIndependent` (REQUIRES_NEW) is used for `DENIED`, `CONFLICT` and `FAILURE` outcomes after the main transaction rolled back. A failure to write it is logged and does not mask the original error.
- Retry on transient SQL errors (deadlock victim 1205): bounded retry (max 2) around idempotent commands only, via a `TransactionRetry` helper that re-executes the whole command.

### 7.1 Revision lock protocol (D1)

**Rule.** The frozen `expense_revision` row is the concurrency boundary for decision-relevant evidence. Every transaction that (a) records a review decision, (b) completes an ML attempt (success or terminal failure, including the reaper's terminal transition), (c) retries or (d) reassesses ML for a revision **first** executes the lock-only statement `SELECT ... FROM expense_revision WITH (UPDLOCK, READCOMMITTEDLOCK) WHERE tenant_id=? AND id=?` (the immutable row is never updated; hint conventions in [04 §1](04-Data-Model.md)).

**Lock order (fixed):** revision, then `ml_assessment`, then `expense`, then inserts (decision, attempt, outbox, audit). A deviation is a code defect (deadlock risk), covered by the concurrency tests in [13](13-Testing-Strategy-and-Traceability.md).

**No IO under locks.** Bundle building and the ML HTTP call happen **before** the completion transaction. No ML or LLM call, and no other external call, runs while any lock is held.

**Linearization point.** A decision linearizes at its commit while holding the revision lock. All ML evidence changes for that revision are totally ordered with it. There is no aggregate version counter.

**Stale evidence.** `GET .../assessments` returns `evidenceToken` = SHA-256 over the canonical list of (assessment id, status, risk level) of the revision's active assessments. Every decision carries the token. Under the lock the server recomputes it from the same rows it uses to compute required acknowledgements. A mismatch yields `409 EVIDENCE_CHANGED`: no decision, no state change. Token and wire shape: [10](10-API-Specification.md). Meaning for the reviewer and acknowledgement rules: [07](07-Expense-Lifecycle-and-Review-Workflow.md). The observed ids, statuses, risk levels, token and optional `viewedExplanationId` are persisted in `review_decision.observed_evidence_json` ([04 §3.4](04-Data-Model.md)) and carried by the decision audit event.

```mermaid
sequenceDiagram
    autonumber
    participant C as ReviewController
    participant S as ReviewDecisionService
    participant DB as SQL Server
    C->>S: decide with evidenceToken and expectedVersion
    S->>DB: BEGIN
    S->>DB: lock revision UPDLOCK READCOMMITTEDLOCK
    S->>DB: read active assessments and expense
    S->>S: scope, permission, self-review, state, current revision checks
    alt token differs from recomputed token
        S->>DB: ROLLBACK
        S-->>C: 409 EVIDENCE_CHANGED
    else token matches
        S->>S: compute required acknowledgements from the same rows
        S->>DB: conditional UPDATE expense by rowversion and status
        S->>DB: INSERT review_decision with observed_evidence_json
        S->>DB: audit record and COMMIT
        S-->>C: DecisionResult
    end
```

```mermaid
sequenceDiagram
    autonumber
    participant W as OutboxWorker
    participant B as EvidenceBundleBuilder
    participant ML as ML Service
    participant DB as SQL Server
    W->>B: build bundle and evidence hash without locks
    W->>ML: score with no lock and no transaction open
    ML-->>W: result or error
    W->>DB: BEGIN
    W->>DB: lock revision UPDLOCK READCOMMITTEDLOCK
    W->>DB: lock ml_assessment then fenced task update
    alt fence fails because lease was taken over
        W->>DB: ROLLBACK and discard result
    else fence holds
        W->>DB: INSERT ml_inference_attempt then UPDATE ml_assessment
        W->>DB: audit for terminal outcome and COMMIT
    end
```

```mermaid
sequenceDiagram
    autonumber
    participant C as MlController
    participant A as AssessmentService
    participant DB as SQL Server
    C->>A: retry or reassess with Idempotency-Key
    A->>DB: BEGIN and idempotency insert
    A->>DB: lock revision UPDLOCK READCOMMITTEDLOCK
    A->>DB: lock active ml_assessment row
    A->>A: apply state x action matrix of section 8.6
    alt not allowed
        A->>DB: ROLLBACK
        A-->>C: 409 with code owned by 10
    else retry
        A->>DB: set PENDING and generation plus 1 then insert outbox_task
    else reassess
        A->>DB: set old row is_active 0 and superseded_by then insert new PENDING row and outbox_task
    end
    A->>DB: audit, complete idempotency and COMMIT
    A-->>C: result
```

Reassess and retry never change a review decision and are allowed on any frozen revision regardless of expense status (reassess) per section 8.6.

---

## 8. Transactional outbox worker

### 8.1 Table (logical; DDL in [04](04-Data-Model.md))

`outbox_task(id, tenant_id, type, payload_ref, status, attempts, max_attempts, next_attempt_at, locked_by, locked_until, last_error_code, idempotency_key UNIQUE, created_at, completed_at)`

- `type`: `ML_SCORE` (extensible).
- `payload_ref`: pointer to the `ml_assessment` id (no payload body duplicated).
- `status` ∈ {`PENDING`, `IN_PROGRESS`, `DONE`, `DEAD`} (01 §11 R2); lease via `locked_by` + `locked_until`; an expired lease is recovered **solely by the reaper** (section 8.4), never by the claim.
- `idempotency_key`: `ML_SCORE:{mlAssessmentId}:{generation}`; `generation` (on `ml_assessment`) is 0 at submit and +1 per explicit retry; a reassessment creates a new `ml_assessment` row and hence a new key.

### 8.2 Claim (single statement, safe under many workers)

```sql
WITH due AS (
  SELECT TOP (:batch) *
  FROM outbox_task WITH (UPDLOCK, READPAST, READCOMMITTEDLOCK)
  WHERE status = 'PENDING' AND next_attempt_at <= SYSUTCDATETIME()
  ORDER BY next_attempt_at, id
)
UPDATE due
SET status = 'IN_PROGRESS',
    attempts = attempts + 1,
    locked_by = :workerId,
    locked_until = DATEADD(SECOND, :leaseSeconds, SYSUTCDATETIME())
OUTPUT inserted.id, inserted.tenant_id, inserted.payload_ref, inserted.attempts;
```

No `ROWLOCK` hint. Only due `PENDING` rows are claimed. `READPAST` lets concurrent workers skip rows locked by others, `UPDLOCK` prevents double claim, `READCOMMITTEDLOCK` forces real locking under RCSI. The claim transaction commits immediately; the lease is the ownership proof afterwards. The reaper (section 8.4) is the only recovery path for expired leases.

**Status (D2): implementation verification pending.** Acceptance gate: a Testcontainers SQL Server 2022 test with RCSI asserted ON (concurrent workers never double-claim, no lost rows, no blocking on skipped rows). Documented fallback if the gate fails: the same statement with `UPDLOCK, READCOMMITTEDLOCK` and without `READPAST`.

### 8.3 Processing algorithm per task

1. Load `ml_assessment` by `payload_ref`. If status is already `SUCCEEDED` (late duplicate delivery), mark task `DONE` and stop (idempotency).
2. Build the evidence bundle in a short read-only transaction (section 9) that is closed before the ML call. Compute `evidence_hash`. The worker does **not** check tenant status: accepted work completes even if the tenant was suspended meanwhile (D15).
3. Call ML (`MlClient.score`, no transaction open). Measure latency.
4. In one transaction: take the revision lock and then the `ml_assessment` row (section 7.1, lock order), insert `ml_inference_attempt` (attempt no., outcome, latency, http status, error code, correlation id); then fenced completion:
   - success: `UPDATE ml_assessment SET status='SUCCEEDED', score, risk_level, threshold, qualifiers_json, features_json, feature_schema_version, evidence_hash, latency_ms, completed_at WHERE id=? AND status='PENDING'` (the authoritative record of the inference is `features_json`, `feature_schema_version`, `model_version_id`, `evidence_hash`, score, threshold, risk level and the attempt rows, D8); task `DONE` via `UPDATE outbox_task SET status='DONE' WHERE id=? AND status='IN_PROGRESS' AND attempts=:claimedAttempts AND locked_by=:workerId`.
   - retryable failure and attempts < max: task back to `PENDING` with `next_attempt_at = now + backoff`.
   - terminal failure: `ml_assessment` to `FAILED` or `UNAVAILABLE` per the mapping owned by [08](08-ML-Pipeline-and-Inference.md) (section 8.5), task `DONE` (processed) or `DEAD`, audit event.
   Zero rows updated on the fenced task update means a stale worker (lease expired and another worker took over): the transaction rolls back its writes except nothing is applied; the stale worker discards its result.
5. Audit rows are written only for terminal outcomes (`ML_ASSESSMENT_SUCCEEDED/FAILED/UNAVAILABLE`), not every attempt (attempts are already persisted and monitored).

### 8.4 Backoff, attempts, concurrency, reaper (timings owned by this document, D18)

| Setting | Default | Notes |
|---|---|---|
| Poll interval | 2 s fixed delay | `spendguard.outbox.poll-interval` |
| Batch size | 10 | per poll per instance |
| Worker threads | 4 | bounded executor, backpressure by skipping poll if saturated |
| Max attempts | 5 | `ML_SCORE` |
| Backoff | `min(cap, base * 3^(attempt-1))`, base 5 s, cap 5 min, plus jitter of ±20% | 5 s, 15 s, 45 s, 135 s |
| Lease | 60 s (16.1; greater than 2 x ML read timeout plus processing) | renewed not needed because processing is short |
| Reaper | every 30 s | **Sole lease recovery.** `UPDATE outbox_task SET status='PENDING', next_attempt_at=now WHERE status='IN_PROGRESS' AND locked_until < now` (attempt count preserved). If attempts are at max, the reaper moves the task to `DEAD` and the `ml_assessment` to its terminal `UNAVAILABLE` state; that terminal transition runs under the revision lock like any other completion (section 7.1) |

### 8.5 Failure handling

The mapping from ML-service responses and error conditions to `ml_assessment.status` and `error_code` is owned by [08](08-ML-Pipeline-and-Inference.md) (single owner of ML-service codes and the status mapping, D7). There is **no fallback model**. This document keeps only the worker handling:

- Retryable outcome (as classified by 08) and `attempts < max_attempts`: task back to `PENDING` with backoff (section 8.4); the `ml_assessment` stays `PENDING`.
- Retryable outcome at `max_attempts`, or any non-retryable outcome: terminal `ml_assessment` status and `error_code` exactly as 08 maps them, task `DONE` (processed) or `DEAD`, audit event.
- No active model at enqueue time: no task is created; the row is stored terminal as 08 maps it (null model).
- Reaper exhaustion (crash loop): terminal state with the code 08 defines for abandoned work.
- A response that the Java side re-validates as unusable (section 10) is treated as the 08 invalid-response outcome.
- Neither a failed nor an unavailable assessment is ever shown as a score or as low risk. Missing history is not a failure (08).

### 8.6 Crash recovery and idempotency

| Crash point | Outcome |
|---|---|
| Before claim commits | Task remains `PENDING`; picked up later. |
| After claim, before ML call | Lease expires; reaper returns it to `PENDING`. |
| After ML responded, before completion tx | Lease expires; task re-run; ML scoring is deterministic and side-effect free, so repeating is safe; attempt row for the lost attempt is absent (acceptable; counted by task `attempts`). |
| Completion tx interrupted | Rolls back as a whole; same as previous row. |
| Late stale worker finishing after takeover | Fenced update affects 0 rows; its result is discarded. |
| Duplicate enqueue (double submit) | `idempotency_key` UNIQUE blocks; submit idempotency prevents this earlier. |
| Authorized retry while a task is already active | Rejected with `409 ML_ASSESSMENT_IN_PROGRESS` (state x action matrix below). |

**State x action matrix (D14, D11).** Exactly one active `ml_assessment` per revision (filtered unique `(revision_id) WHERE is_active=1`, [04 §3.4](04-Data-Model.md)). Retry and reassess are REVIEWER only and never on the reviewer's own expense; both require `Idempotency-Key` (operations `ML_RETRY`, `ML_REASSESS`, D6) and run under the revision lock (section 7.1). Codes are owned by [10](10-API-Specification.md), ML meaning by [08](08-ML-Pipeline-and-Inference.md).

| Active row state | Retry | Reassess |
|---|---|---|
| `PENDING` | `409 ML_ASSESSMENT_IN_PROGRESS` | `409 ML_ASSESSMENT_IN_PROGRESS` |
| `SUCCEEDED` | `409 ML_ASSESSMENT_NOT_RETRYABLE` | allowed |
| `FAILED` or retryable `UNAVAILABLE` | same row: pinned model, `generation + 1`, back to `PENDING`, new task key `ML_SCORE:{id}:{generation}` | allowed |
| `UNAVAILABLE` `INSUFFICIENT_HISTORY` | `409` | allowed |
| `UNAVAILABLE` `NO_ACTIVE_MODEL` (null model) | pins the current ACTIVE model, else `409 NO_ACTIVE_MODEL` | allowed |

Reassess target = ACTIVE model (default) or an explicitly selected verified `REGISTERED` version. It sets the active row `is_active=0` with `superseded_by` and inserts the new `PENDING` row plus its task in one transaction (rows are never deleted). Allowed on any frozen revision regardless of expense status, and it never changes a decision. Both retry and reassess rebuild the bundle with the same `as_of = revision.submitted_at` and may include late-committed history, so raw historical evidence is not guaranteed to be exactly reconstructible (D8). Previous `ml_inference_attempt` rows remain. Audit: `ML_RETRY_REQUESTED` and the reassess equivalent (catalogue in 07).

```mermaid
sequenceDiagram
    autonumber
    participant W as OutboxWorker
    participant DB as SQL Server
    participant B as EvidenceBundleBuilder
    participant M as MlClient
    participant ML as ML Service
    loop every poll interval
        W->>DB: claim due PENDING tasks UPDLOCK READPAST READCOMMITTEDLOCK set IN_PROGRESS
        DB-->>W: tasks
        W->>DB: load ml_assessment, skip if already SUCCEEDED
        W->>B: build bundle for revision
        B->>DB: tenant scoped point in time reads
        B-->>W: bundle and evidence hash
        W->>M: score with model version, correlation id
        M->>ML: POST /v1/score
        alt success
            ML-->>M: 200 score features signals
            W->>DB: tx lock revision then attempt, ml_assessment SUCCEEDED, task DONE, audit
        else retryable error
            ML--xM: timeout or 5xx
            W->>DB: tx attempt row, task PENDING with backoff
        else attempts exhausted or non retryable
            W->>DB: tx lock revision then attempt, ml_assessment FAILED or UNAVAILABLE per 08, task DONE or DEAD, audit
        end
    end
```

---

## 9. Evidence bundle builder

Purpose: produce the **only** data sent to the ML service (ADR-012). Lives in `assessment`, obtains history through `ExpenseHistoryPort`.

**Scoping rules (enforced in code and tested):**
1. Tenant: every query takes the task's `tenant_id`; the bundle has no tenant identifier in the payload.
2. Point in time: rows with `submitted_at` strictly before the scored revision's `submitted_at`; for every other expense only the **latest submitted revision at that time**; drafts excluded; the current expense (all revisions) excluded.
3. Employee history: same `employee_membership_id`, lookback `spendguard.ml.history-days` (default 180) and cap `history-max-rows` (default 500), newest first.
4. Peer history (for category/peer statistics): same tenant and same category, other employees, lookback and cap (default 1000), without employee identity (pseudonymised index per bundle).
5. Minimal fields only: `transactionDate`, `submittedAt`, `category`, `merchantNormalized`, `amount`, `currency`, `country`. No free-text description, no names, no receipt reference.
6. Canonical JSON (sorted keys, fixed decimal formatting) hashed with SHA-256 → `evidence_hash`, stored in `ml_assessment` and each attempt for traceability. No evidence manifest is stored (D8): retries and reassessments use the same `as_of` but may see late-committed history, so the hash identifies what was sent, and raw history is not guaranteed exactly reconstructible.

```java
record EvidenceBundle(String schemaVersion, RevisionFacts expense,
                      List<HistoryRow> employeeHistory, List<HistoryRow> peerHistory,
                      BundleStats stats /* counts, window, truncation flags */) {}
```

`stats.truncated` flags are passed to the ML service so it can qualify the assessment. Feature definitions and cold-start behaviour: [08](08-ML-Pipeline-and-Inference.md).

---

## 10. ML client

`MlClient` uses Spring `RestClient` over a JDK `HttpClient` with HTTP/1.1 keep-alive.

| Setting | Default | Property |
|---|---|---|
| Connect timeout | 2 s | `spendguard.ml.connect-timeout` (16.1) |
| Read (response) timeout | 10 s | `spendguard.ml.read-timeout` (16.1) |
| Max request body | 2 MB | `spendguard.ml.max-payload-bytes` |
| Base URL | `http://ml:8000` | `spendguard.ml.base-url` |
| Headers | `X-Correlation-Id`, `Content-Type: application/json` | |
| Retries inside the client | none (retry is the outbox's job) | |

Request: `POST /v1/score` with `{modelVersion, bundle}`. Response: `{score, riskLevel, threshold, modelVersion, features, signals[], qualification[], latencyMs}`.

The Java side **re-validates** the response: model version equals the one requested, score finite and within the documented range, `riskLevel` consistent with `score >= threshold`, features map non-empty. Any violation is `ML_INVALID_RESPONSE`.

Error classification and the status mapping are owned by [08](08-ML-Pipeline-and-Inference.md) (section 8.5 here keeps only the worker handling). The client returns a sealed result so no exception escapes into the worker loop:

```java
sealed interface MlResult permits MlSuccess, MlRetryable, MlTerminal {}
```

---

## 11. LLM provider port

```java
interface ExplanationProvider {
    ProviderResult generate(ExplanationRequest req);   // req: evidenceSnapshotJson, promptVersion, timeout, correlationId
    String providerId();                               // "claude" | "fake" | "disabled"
}
sealed interface ProviderResult permits ProviderOk, ProviderUnavailable {}
record ProviderOk(String outputJson, String modelId, long latencyMs, Usage usage) {}
record ProviderUnavailable(String reasonCode /* 09 §6.2 UNAVAILABLE reason code, e.g. PROVIDER_TIMEOUT, PROVIDER_RATE_LIMITED, PROVIDER_ERROR, PROVIDER_DISABLED, MISSING_CREDENTIALS, PROVIDER_INVALID_RESPONSE */, long latencyMs) {}
```

| Provider | Behaviour | Selection |
|---|---|---|
| `fake` | Deterministic templated JSON from the snapshot, incl. configurable fault modes (timeout, malformed, wrong number, injection-echo) for contract tests | default locally and in CI |
| `claude` | Anthropic Java SDK; forced tool-use with JSON schema; timeouts and retries per 16.1 (attempt 12 s, max 2 attempts, backoff 1 s, provider budget 28 s; `retry-after` honoured only within the remaining budget); API key from env only | `spendguard.llm.provider=claude` and key present |
| `disabled` | always `ProviderUnavailable(PROVIDER_DISABLED)` | explicit |

Flow in `ExplanationServiceImpl.generate` (snapshot, output contract and validation gate are owned by [09](09-LLM-Explanation-Design.md); permissions by [05](05-Security-and-Tenancy.md)):

```mermaid
sequenceDiagram
    autonumber
    actor R as Reviewer
    participant API as ExplanationController
    participant S as ExplanationService
    participant DB as SQL Server
    participant P as ExplanationProvider
    participant V as OutputValidator
    R->>API: POST /revisions/N/explanations without idempotency key
    API->>S: generate
    S->>DB: tx1 read assessments and revision, build snapshot, hash
    S->>S: cache lookup by snapshot hash and in-process single-flight
    S->>P: generate snapshot, prompt version with timeout, no tx and no lock open
    alt provider ok
        P-->>S: structured output
        S->>V: validate findings against evidence, render facts deterministically
        V-->>S: report
    else unavailable
        P-->>S: ProviderUnavailable
    end
    S->>DB: tx2 recheck tenant ACTIVE, membership ACTIVE, permission
    alt access revoked during generation
        S->>DB: insert row UNAVAILABLE ACCESS_REVOKED_DURING_GENERATION, discard output, audit
        S-->>API: normal 403 or 404
    else access ok
        S->>DB: insert explanation GENERATED or WITHHELD or UNAVAILABLE, audit
        S-->>API: view with deterministic facts
    end
    API-->>R: response
```

**Structured findings (D3).** The provider returns `summary` (narrative, no digits, currency or dates) plus `findings[]` drawn from the closed finding-type catalogue defined in 09, each bound to evidence by `evidenceRefs`, with `priority`, an optional digit-free `note` and `recommendedChecks[]` from the closed catalogue of authorized manual checks. The module never accepts a fact from the model: the authoritative fact sentence of each finding is **rendered deterministically** by the server from the snapshot (`DeterministicSummaryBuilder`), and displayed before any AI text, which is labelled AI-generated. `OutputValidator` rejects type-versus-evidence mismatches, unknown refs, omission of mandatory findings, `CONFLICTING_SIGNALS` without real divergence, digits or currency or dates in free text, and lexicon hits; the exact rules live in 09. Residual limit (documented): free text is bounded and heuristically screened, not semantically proven.

**Derived currentness (D4).** There is no `is_current` column and rows are insert-only. The current explanation of a revision is the latest `GENERATED` row whose `revision_no` equals the expense's latest submitted revision **and** whose `evidence_snapshot_hash` equals the hash recomputed from the currently persisted assessments. Resubmission or any assessment change therefore makes older rows non-current without writing to them (AC-09.5). `getCurrent` and the explanation list compute this on read.

**No idempotency on explanations (D6).** Explanation requests take no `Idempotency-Key`. Duplicates are absorbed by the snapshot-hash cache and the in-process single-flight. Documented limit: client retries, multiple instances or crashes can still cause duplicate provider calls and therefore duplicate provider billing; per-user rate limiting (section 16) bounds the exposure.

**Access recheck in the final transaction (D15).** Suspension blocks later user operations only, but an in-flight LLM request must not persist for a caller who lost access: tx2 re-checks tenant ACTIVE, membership ACTIVE and the permission. On failure the output is discarded, an `UNAVAILABLE` row with reason `ACCESS_REVOKED_DURING_GENERATION` is stored, and the caller receives the normal 403 or 404. This is the only background-style work in this design that is subject to suspension; accepted ML work is not (section 8.3).

---

## 12. Submission flow (internal)

```mermaid
sequenceDiagram
    autonumber
    participant C as ExpenseController
    participant S as SubmissionService
    participant I as IdempotencyService
    participant X as ExpenseStateMachine
    participant A as AssessmentService
    participant P as PolicyEvaluator
    participant D as DuplicateDetector
    participant AU as AuditRecorder
    participant DB as SQL Server
    C->>S: submit(cmd, ctx)
    S->>DB: BEGIN
    S->>I: begin(tenant, user, key, requestHash)
    alt key already completed with same hash
        I-->>S: replay stored response
        S->>DB: COMMIT readonly
        S-->>C: stored response, replay flag
    else key reused with different hash
        I-->>S: conflict
        S-->>C: rejected, code owned by 10
    else new key
        S->>DB: load expense scoped by tenant, owner check
        S->>S: validate version, state, fields
        S->>X: DRAFT or NEEDS_CLARIFICATION to SUBMITTED
        S->>DB: freeze revision with snapshots
        S->>A: assessOnSubmit(revision snapshot)
        A->>P: evaluate
        A->>D: detect
        A->>DB: persist policy and duplicate assessments, ml_assessment PENDING, outbox_task
        S->>DB: conditional UPDATE expense status SUBMITTED by rowversion
        S->>AU: record EXPENSE_SUBMITTED, POLICY_ASSESSED, DUPLICATE_ASSESSED
        S->>I: complete(key, response)
        S->>DB: COMMIT
        S-->>C: 200 SubmissionResult
    end
```

Failure at any step before COMMIT rolls back everything, including the idempotency row, so a validation failure leaves no partial submission (AC-04.2). Per R6, policy and duplicate evaluation run inside this transaction: an internal evaluation error rolls the submit back (expense stays DRAFT/NEEDS_CLARIFICATION, error returned), so every successfully submitted revision has both assessments (AC-05.1); only ML has persisted failure statuses. The `DENIED`/`CONFLICT`/`FAILURE` audit event is written afterwards in a separate transaction. Full lifecycle rules: [07](07-Expense-Lifecycle-and-Review-Workflow.md). Idempotency contract (scope, `request_hash`, replay re-checks, retention 24 h): [10 §1.2](10-API-Specification.md), storage in [04](04-Data-Model.md).

## 13. Review decision flow (internal)

The authoritative protocol, lock order and sequence diagram are in section 7.1. Step order inside the transaction (the order is a tested invariant, ADR-025):

1. `BEGIN`, then the revision lock (first statement touching decision-relevant data).
2. Load expense and assessments scoped by tenant (404 when out of scope), then permission and not-owner by `user_id` (403, independent `DENIED` audit afterwards).
3. State, then revision currency: the targeted revision must be the current one, else `REVISION_NOT_CURRENT` (D18); `expectedVersion` mismatch is a stale-version conflict.
4. Evidence token comparison, `EVIDENCE_CHANGED` on mismatch; then required acknowledgements from the same rows (rules and codes: [07](07-Expense-Lifecycle-and-Review-Workflow.md)); blank reason is `422 VALIDATION_FAILED` (D18).
5. Conditional expense update by rowversion and status, `INSERT review_decision` (unique per revision, with `observed_evidence_json`), audit, `COMMIT`.

Wire status codes for each failure: [10](10-API-Specification.md).

---

## 14. Error handling and problem codes (RFC 9457)

All errors are `application/problem+json`:

```json
{ "type": "https://spendguard.example/problems/stale-version",
  "title": "Stale version", "status": 409,
  "code": "STALE_VERSION", "detail": "...", "instance": "/api/v1/tenants/.../decisions",
  "correlationId": "...", "errors": [ { "field": "amount", "code": "INVALID_AMOUNT_SCALE", "message": "..." } ] }
```

Rules: `code` is stable and machine-readable; `detail` is safe to show (no SQL, stack traces, other-tenant identifiers); unknown exceptions yield `500 INTERNAL_ERROR` with only the correlation id; the full cause is logged; ML and LLM failures are modelled as statuses, not errors. The **catalogue of codes, HTTP statuses and field-level sub-codes is owned by [10](10-API-Specification.md)**; the backend uses those names verbatim and maps exceptions in the single `ProblemDetailsAdvice`.

---

## 15. Clock and time-zone handling

- One injectable `java.time.Clock` bean (UTC system clock in production; `Clock.fixed`/mutable test clock in tests). **No** `Instant.now()`, `LocalDate.now()` or `new Date()` in application code; ArchUnit forbids them outside the clock configuration.
- Instants are persisted as `datetime2(3)` UTC. Business dates (`transaction_date`, `effective_from`) are `date` with no zone.
- `TenantTime.today(ctx)` = `LocalDate.now(clock.withZone(ctx.tenantZone()))`; future-date validation: `transactionDate.isAfter(today)` is rejected (AC-04.2).
- Policy version selection compares `effective_from` (tenant-local date) with `transaction_date` (tenant-local business date): no zone conversion is involved, so boundary dates are exact (AC-03.4).
- `submitted_at` and all audit `occurred_at` are UTC instants; UI renders in tenant zone.
- The tenant time zone is **immutable** after provisioning (D18); stored dates therefore never depend on a zone change.
- ML evidence cut-off uses `submitted_at` instants, not local dates.

---

## 16. Configuration properties

Namespace `spendguard.*`, bound by `@ConfigurationProperties` with validation (fail fast on invalid). Secrets come only from environment/secret files.

| Property | Default | Meaning |
|---|---|---|
| `spendguard.session.idle-timeout` | `PT30M` | Session idle timeout |
| `spendguard.session.absolute-timeout` | `PT8H` | Max session age |
| `spendguard.security.login-max-failures` | `5` / `15m` | Login throttling |
| `spendguard.idempotency.retention` | `PT24H` | Retention of idempotency rows (D6, purged by scheduled job) |
| `spendguard.outbox.poll-interval` | `PT2S` | |
| `spendguard.outbox.batch-size` | `10` | |
| `spendguard.outbox.threads` | `4` | |
| `spendguard.outbox.max-attempts` | `5` | |
| `spendguard.outbox.backoff-base` / `backoff-cap` | `PT5S` / `PT5M` | |
| `spendguard.outbox.lease` | `PT60S` | |
| `spendguard.outbox.reaper-interval` | `PT30S` | Sole lease recovery (section 8.4) |
| `spendguard.ml.base-url` | `http://ml:8000` | |
| `spendguard.ml.connect-timeout` / `read-timeout` | `PT2S` / `PT10S` | See 16.1 |
| `spendguard.ml.history-days` / `history-max-rows` / `peer-max-rows` | `180` / `500` / `1000` | Evidence bundle bounds |
| `spendguard.llm.provider` | `fake` | `claude`, `fake`, `disabled` |
| `spendguard.llm.attempt-timeout` / `provider-budget` / `max-attempts` / `backoff` | `PT12S` / `PT28S` / `2` / `PT1S` | See 16.1 |
| `spendguard.explanation.deadline` | `PT35S` | See 16.1 |
| `spendguard.db.query-timeout` | `PT10S` | See 16.1 |
| `spendguard.llm.api-key` | none | From env `ANTHROPIC_API_KEY`; never logged |
| `spendguard.llm.model` | configured id | Provider model identifier |
| `spendguard.llm.prompt-version` | `v1` | Recorded on every explanation |
| `spendguard.llm.requests-per-minute` | `10` per user | Rate limit; bounds duplicate provider calls since explanations have no idempotency key |
| `spendguard.review.duplicate-lookback-days` | unbounded (baseline requires exact match only) | Optional cap |
| `spendguard.monitoring.min-reference-rows` | `200` | Below this drift reports `INSUFFICIENT_DATA` (08 §7.3) |
| `spendguard.audit.redaction-enabled` | `true` (not switchable off in prod profile) | |
| `spendguard.clock.zone` | `UTC` | |

### 16.1 Deadlines and timeouts (single owner, C2)

This is the **only** place where timings are defined; [09](09-LLM-Explanation-Design.md), [10](10-API-Specification.md), [11](11-Frontend-Design.md) and [12](12-Deployment-DevOps-Observability.md) reference it.

| Layer | Setting | Config key | Default | Rationale |
|---|---|---|---|---|
| LLM provider | Per-attempt timeout | `spendguard.llm.attempt-timeout` | `PT12S` | One provider call |
| LLM provider | Max attempts / backoff | `spendguard.llm.max-attempts` / `spendguard.llm.backoff` | `2` / `PT1S` | 429, 5xx, 529, IO errors only |
| LLM provider | Hard provider budget (all attempts and backoff) | `spendguard.llm.provider-budget` | `PT28S` | 12 + 1 + 12 = 25 s plus margin |
| Explanation | Application deadline (whole request) | `spendguard.explanation.deadline` | `PT35S` | Provider budget plus snapshot, gate and persist headroom |
| Gateway (Nginx) | `/api/` `proxy_read_timeout` / `proxy_send_timeout` / `proxy_connect_timeout` | nginx.conf | `75s` / `75s` / `5s` | At least 2x headroom over the 35 s deadline |
| SPA client | Explanation request timeout | `VITE_EXPLANATION_TIMEOUT_MS` | `90000` | Greater than the gateway, so the client receives the gateway 504 instead of aborting first |
| SPA client | Default request timeout (all other endpoints) | `VITE_REQUEST_TIMEOUT_MS` | `30000` | No other endpoint has a server deadline above 10 s |
| ML client (worker, nobody waiting) | Connect / read timeout | `spendguard.ml.connect-timeout` / `read-timeout` | `PT2S` / `PT10S` | Background work |
| Outbox | Lease | `spendguard.outbox.lease` | `PT60S` | Greater than 2 x ML read timeout plus processing |
| Database | Query timeout for user requests | `spendguard.db.query-timeout` | `PT10S` | Bounds request latency |
| Database | Applock timeouts | per use | duplicate check, policy publish: as in 06 and section 7.1 (unchanged); platform bootstrap: `10000` ms (05 section 3.8) | Documented at each use |

The provider call runs with no transaction and no lock open (section 11). Ordering rule: SPA explanation timeout (90 s) > gateway (75 s) > explanation deadline (35 s) > provider budget (28 s) > 2 x attempt timeout is validated at startup (fail fast).

Profiles: `local` (fake LLM, seed enabled), `test` (fault injection beans, fixed clock), `prod` (no seed, no fault injection, strict config validation).

---

## 17. Spring Modulith and architecture verification

CI test class `ModularityTests`:

```java
@Test void verifiesModules() { ApplicationModules.of(SpendGuardApplication.class).verify(); }
@Test void writesDocumentation() { new Documenter(modules).writeModulesAsPlantUml(); }  // optional artifact
```

`verify()` fails the build on: cyclic module dependencies, access to non-exported (internal) types, dependencies not listed in `allowedDependencies`.

Additional ArchUnit rules (in `ArchitectureRulesTest`):
1. Layering inside modules: `web` may not be accessed by `application`/`domain`/`persistence`; `domain` may not depend on `web`, `application`, `persistence`, `org.springframework.web`.
2. No class outside `persistence` may use a Spring Data repository or `EntityManager`/`JdbcClient`.
3. No module may reference another module's `persistence` package (also enforced by Modulith).
4. Every public method of `*Service` classes in `application` that mutates state is `@Transactional`; every call of `AuditRecorder.record` occurs in a `@Transactional` context.
5. Repositories under `persistence` expose methods whose first parameter is `TenantId` unless annotated `@TenantAgnostic` (only `identity` user lookup, `platform` tenant lookup, `modelregistry`).
6. Forbidden: `Instant.now()`, `LocalDate.now()`, `System.currentTimeMillis()` outside the clock configuration; `printStackTrace`; logging of classes annotated `@Sensitive`.
7. Controllers never return JPA entities.

---

## 18. Open points / assumptions

1. **Module graph additions**: `explanation → expense` (read-only revision facts), `monitoring → modelregistry`, and the SPI inversion `expense implements assessment.spi.ExpenseHistoryPort` to avoid a cycle with `expense → assessment`. Doc 01 section 5 should be updated.
2. **Outbox claim verification (D2)** is pending: Testcontainers SQL Server 2022 with RCSI asserted ON is the acceptance gate; fallback without `READPAST` is documented in section 8.2.
3. **Category catalogue** (`expense_category`) is owned by the `policy` module (`CategoryCatalog`).
4. **`recordIndependent` audit** (REQUIRES_NEW) for DENIED/CONFLICT/FAILURE outcomes satisfies AC-11.4 without violating AC-11.3 (R8).
5. Retry of deadlock victims (max 2) applies only to idempotent commands; the lock order of section 7.1 is the primary deadlock defence.
6. Rate limiting is per-instance in MVP (in-memory); acceptable because instances are few and limits are advisory protection.
7. Reviewer visibility is **tenant-wide** across all non-draft expenses (R10); employees see only their own expense status, policy result and decisions/clarification requests (read models in 07 and 10, D12); `ExpenseQueryService` shapes the DTO accordingly.
8. UUIDv7 ordering variant for SQL Server (see [04 §11](04-Data-Model.md)) is still to be decided by `IdGenerator` design.

---

## Change log 1.0-rc1

| Decision | Sections changed |
|---|---|
| D1 (SG-001) | Principle 6; §4.7 `decide` signature; §7 table; new §7.1 (lock protocol, lock order, no IO under locks, EVIDENCE_CHANGED, diagrams for decision, ML completion, retry and reassess); §8.3 step 4; §8.4 reaper; §13 rewritten |
| D2 (SG-002) | §8.1; §8.2 claim SQL per D2 and verification gate; §8.4 reaper sole recovery; §18 item 2 |
| D3 (SG-003) | §11 structured findings paragraph and flow diagram; §2.1 unchanged module names |
| D4 (SG-004) | §4.8; §7 explanation row; §11 derived currentness (is_current flip removed) |
| D5 (SG-005) | §2.1 `InvitationService`; §4.3 invite, reissue, redeem (tenant-admin creation and credential reset removed) |
| D6 (SG-006) | §7 submit row; §11 no idempotency on explanations and documented billing limit; §12; §16 retention 24 h; §14 idempotency codes removed (owned by 10) |
| D7 (SG-007) | §8.5 own mapping table replaced by link to 08, retry and terminal handling kept; §10 |
| D8 (SG-008) | §8.3 step 4; §8.6; §9 item 6 |
| D11 (SG-011) | §4.6; §8.6 matrix |
| D14 (SG-014) | §8.6 state x action matrix, reassess semantics; §7.1 retry/reassess diagram |
| D15 (SG-015) | §6.1 notes; §8.3 step 2; §11 final-transaction recheck |
| D18 (SG-018) | §4.8 REVIEWER only; §8.4 title (timings owned here); §13 `REVISION_NOT_CURRENT`, blank reason `VALIDATION_FAILED`; §14 codes link; §15 tenant time zone immutable (contrary sentence deleted) |
| Ownership cleanup (12.1) | §14 code catalogue, §8.5 mapping table and §3 idempotency codes replaced by links to 10 and 08 |
| Consistency pass (stage 2A) | Names aligned to 10/05 registry; single-owner links checked |

**1.0:** C1/C2/C3 baseline corrections. Added 16.1 "Deadlines and timeouts" (single timing owner): LLM attempt 12 s, 2 attempts, budget 28 s, explanation deadline 35 s, ML connect 2 s / read 10 s, SPA and gateway values; 10 (ML client), 11 (LLM port), 16 keys.
