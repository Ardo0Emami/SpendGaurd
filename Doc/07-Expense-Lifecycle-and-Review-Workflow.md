# SpendGuard AI — Expense Lifecycle and Review Workflow

**Status:** 1.0-rc1 (candidate baseline) · **Version:** 1.0-rc1 · **Date:** 2026-11-25
**Binding decisions:** [01 §12](01-Architecture-Overview.md) (D1-D18). This document owns workflow semantics (state machine, acknowledgement rules, decision protocol, workflow history, audit catalogue). Wire names/codes: [10](10-API-Specification.md). Tables and locking hints: [04](04-Data-Model.md). Worker mechanics and timings: [03](03-Backend-Component-Design.md). Permissions: [05](05-Security-and-Tenancy.md).
**Parent:** [01-Architecture-Overview.md](01-Architecture-Overview.md) (canonical) · ADR-007, ADR-010, ADR-011 in [02](02-Architecture-Decision-Records.md)
**Related:** [03 Backend](03-Backend-Component-Design.md) · [04 Data Model](04-Data-Model.md) · [05 Security](05-Security-and-Tenancy.md) · [06 Policy/Duplicate](06-Policy-Engine-and-Duplicate-Detection.md) · [08 ML](08-ML-Pipeline-and-Inference.md) · [09 LLM](09-LLM-Explanation-Design.md) · [10 API](10-API-Specification.md) · [13 Testing](13-Testing-Strategy-and-Traceability.md)

---

## 1. State machine

States (binding, doc 01): `DRAFT`, `SUBMITTED`, `NEEDS_CLARIFICATION`, `APPROVED`, `REJECTED`. `APPROVED` and `REJECTED` are terminal.

```mermaid
stateDiagram-v2
    [*] --> DRAFT : T1 createDraft
    DRAFT --> DRAFT : T2 editDraft
    DRAFT --> SUBMITTED : T3 submit
    SUBMITTED --> APPROVED : T4 approve
    SUBMITTED --> REJECTED : T5 reject
    SUBMITTED --> NEEDS_CLARIFICATION : T6 requestClarification
    NEEDS_CLARIFICATION --> NEEDS_CLARIFICATION : T7 reviseDraftRevision
    NEEDS_CLARIFICATION --> SUBMITTED : T8 resubmit
    APPROVED --> [*]
    REJECTED --> [*]
```

### 1.1 Transition table

All transitions require: authenticated user, active membership in an ACTIVE tenant (else 404/403 per ADR-006), and the checks below. Every successful transition writes its audit event in the same transaction (section 9).

| # | From → To | Actor and permission | Guards (checked in this order) | Side effects (same transaction) |
|---|---|---|---|---|
| T1 | none → DRAFT | `EMPLOYEE` for own membership | Field shape valid; category known; currency supported; scale valid for currency (drafts may be incomplete: only type/format rules apply, required-field rules apply at submit) | Insert `expense` (owner = actor membership), insert draft `expense_revision` no. 1 (`submitted_at` NULL), audit `EXPENSE_CREATED` |
| T2 | DRAFT → DRAFT | Owner `EMPLOYEE` | Expense is visible to actor; `expectedVersion` matches; status DRAFT; the editable revision is the unfrozen one | Update draft revision fields, rowversion changes, audit `EXPENSE_DRAFT_UPDATED` (changed field names only) |
| T3 | DRAFT → SUBMITTED | Owner `EMPLOYEE` | Valid `Idempotency-Key`; `expectedVersion`; status DRAFT; full validation (mandatory fields, `amount > 0`, scale, supported currency, known active category, country ISO 3166-1 alpha-2, `transaction_date <=` tenant-local today); tenant ACTIVE | Freeze revision (set `submitted_at`, snapshot `org_unit_id`, `employee_role`, `merchant_normalized`); policy assessment; duplicate assessment; `ml_assessment` PENDING (or UNAVAILABLE `NO_ACTIVE_MODEL`) and `outbox_task`; set `SUBMITTED`; idempotency record; audit `EXPENSE_SUBMITTED`, `POLICY_ASSESSED`, `DUPLICATE_ASSESSED` |
| T4 | SUBMITTED → APPROVED | `REVIEWER` | Not own expense (by user id); `expectedVersion`; status SUBMITTED; `revisionNo` is current (else `REVISION_NOT_CURRENT`); non-blank reason (else 422 `VALIDATION_FAILED`); revision lock taken, `evidenceToken` matches (else 409 `EVIDENCE_CHANGED`); required acknowledgements computed under the lock and complete (section 6) | Conditional update; insert `review_decision(APPROVE)` with `acknowledged_signals`, `required_signals` and immutable `observed_evidence_json` (section 4.2); audit `EXPENSE_APPROVED` |
| T5 | SUBMITTED → REJECTED | `REVIEWER` | As T4 except no acknowledgement requirement (the `evidenceToken` check still applies) | Insert `review_decision(REJECT)` (`acknowledged_signals` `[]`, `observed_evidence_json`); audit `EXPENSE_REJECTED` |
| T6 | SUBMITTED → NEEDS_CLARIFICATION | `REVIEWER` | As T5; reason is the clarification question and is mandatory | Insert `review_decision(REQUEST_CLARIFICATION)`; audit `CLARIFICATION_REQUESTED`; the employee sees the clarification request and the decision reason through the workflow history (D12, section 10), without duplicate, ML or explanation content (R10) |
| T7 | NEEDS_CLARIFICATION → NEEDS_CLARIFICATION | Owner `EMPLOYEE` | `expectedVersion`; status NEEDS_CLARIFICATION. The first edit creates draft revision N+1 as a copy of revision N; later edits modify that draft | New draft revision (`submitted_at` NULL); audit `EXPENSE_DRAFT_UPDATED` (revision N+1) |
| T8 | NEEDS_CLARIFICATION → SUBMITTED | Owner `EMPLOYEE` | As T3 plus: a draft revision N+1 exists **or** a non-empty `clarificationResponse` is supplied; at least one field differs from revision N or a response is supplied, else 422 `NO_CHANGES_ON_RESUBMIT` | As T3 for the new revision (new assessments), previous revision stays immutable; `materialChange` computed and stored; older revisions' explanations are no longer current (D4: current = latest `GENERATED` row of the latest submitted revision with a matching snapshot hash); audit `EXPENSE_RESUBMITTED` plus assessment events |

### 1.2 Invalid transitions (all rejected without side effects)

| Attempt | Result |
|---|---|
| Edit or submit in SUBMITTED, APPROVED, REJECTED | 409 `INVALID_STATE_TRANSITION` (AC-04.4, AC-04.5) |
| Approve/reject/clarify in DRAFT, NEEDS_CLARIFICATION, APPROVED, REJECTED | 409 `INVALID_STATE_TRANSITION` (AC-06.2) |
| Decision for a non-current revision | 409 `REVISION_NOT_CURRENT` (D18, replaces `STALE_REVISION`) |
| Decision whose `evidenceToken` no longer matches the revision's active assessments | 409 `EVIDENCE_CHANGED`: no decision, no state change (section 4.2) |
| Blank decision reason | 422 `VALIDATION_FAILED` (D18) |
| Any decision by the expense owner | 403 `SELF_REVIEW_FORBIDDEN` |
| Employee decides, auditor edits, etc. | 403 `ACCESS_DENIED` |
| Withdraw, reopen terminal expenses, or **delete a draft** (D13) | not supported in MVP: no such transition or endpoint exists |

A rejected attempt changes no expense row, creates no successful decision, and (for denials and conflicts, including `EVIDENCE_CHANGED`) produces an independent `DENIED`/`CONFLICT` audit event so a failed operation is never displayed as a success (AC-11.4).

### 1.3 Who may see what

| Actor | Expense visibility |
|---|---|
| `EMPLOYEE` | Own expenses only (all statuses); others return 404. Sees workflow history (section 10.1): status transitions, decisions with reasons, clarification messages; **not** duplicate matches, ML scores or explanations (R10, D10) |
| `REVIEWER` | All non-draft expenses of the tenant (a draft has no submitted revision); no org-unit scoping in MVP (R10) |
| `AUDITOR` | Read-only: all expenses in the tenant except unsubmitted draft revisions' content (history shows that a draft existed) |
| `TENANT_ADMIN` | No implicit financial access unless also holding a role above (the requirements grant administrators policy, membership and audit access) |
| Platform admin | None |

A user holding several roles gets the union of permissions, but the self-review guard applies regardless (AC-02.4): reviewer user_id = expense owner user_id is rejected for decisions, clarification, feedback, explanation requests and ML retry/reassess (R7, D11).

---

## 2. Revision model

An expense is a stable header (`expense`) with an ordered list of `expense_revision` rows (revision numbers 1..n).

| Revision phase | Description | Editable | `submitted_at` |
|---|---|---|---|
| Draft revision | The newest revision before submission | Yes, by owner only while expense status is DRAFT (rev 1) or NEEDS_CLARIFICATION (rev N+1) | NULL |
| Frozen revision | Submitted; carries snapshots of employee org unit and `employee_role` and `merchant_normalized` | Never | set (UTC instant) |

Rules:
1. **Immutability** is enforced three ways: application (no update path for frozen revisions), database trigger/constraint preventing UPDATE of a revision whose `submitted_at` is not NULL (except none), and tests.
2. Only one draft revision may exist per expense, and only when the latest frozen revision is absent (status DRAFT) or the status is NEEDS_CLARIFICATION. A filtered unique index on `(expense_id)` where `submitted_at IS NULL` enforces it.
3. `expense.current_revision_no` equals the highest revision number (draft or frozen). A decision must reference the current **frozen** revision, i.e. status SUBMITTED implies the current revision is frozen.
4. Every submission produces a full, new set of assessments bound to the revision: `policy_assessment`, `duplicate_assessment`, `ml_assessment`. Assessments of earlier revisions are never modified.
5. Explanations are bound to a revision and are insert-only. There is no `is_current` flag (D4): the current explanation is the latest `GENERATED` row of the latest submitted revision whose snapshot hash equals the hash recomputed from the current persisted assessments (owner: [09](09-LLM-Explanation-Design.md)). A resubmission therefore makes older revisions' explanations non-current without any update.
6. Employee-facing views show the revision history and each revision's decision (including the clarification question); duplicate, ML and explanation content is reviewer/auditor only.

### 2.1 Definition of "material" resubmission

Every resubmission creates a new revision and new assessments (AC-06.5 is satisfied for all resubmissions). **Materiality** is a stored classification used for display and audit:

`materialChange = true` if any field that feeds an assessment differs between revision N and N+1: `transaction_date`, `category`, `merchant_normalized`, `amount`, `currency`, `country`.

Non-material changes: `description`, `receipt_ref`, `clarificationResponse` only. The diff (`changedFields[]`, `materialChange`) is stored on the new revision and in the audit event (field names, not values for description).

Consequences: explanation currency is lost on any resubmission because the revision is new; the UI highlights material changes to the reviewer; the monitoring module is unaffected (each revision is scored independently).

---

## 3. Idempotent submit

The idempotency contract (scope tenant+user+operation+key, `request_hash`, retention, replay header, in-progress handling, error non-storage, key header rules and error codes) is owned by **[10 §1.2](10-API-Specification.md)**; table in [04](04-Data-Model.md). This section keeps only the workflow meaning (D6).

Idempotent operations: `SUBMIT` (T3 and T8), `ML_RETRY`, `ML_REASSESS` and optional `CREATE_EXPENSE`. Explanation requests are not in this list: they take no idempotency key (D6; duplicates are absorbed by the snapshot-hash cache, see [09](09-LLM-Explanation-Design.md)).

### 3.1 Workflow meaning

| Situation | Workflow behaviour |
|---|---|
| First use of key | The idempotency row commits in the **same transaction** as the state change (and audit, outbox): there is no window with state changed and key unknown, or key recorded and nothing done |
| Replay after commit | No state change, no new revision, no new assessments or outbox tasks (AC-04.3). The replayed `SubmissionResult` is the one stored at commit time: ML shows `PENDING` even if it has completed since, the client refreshes via the detail endpoint |
| Command failed (validation, conflict, error) | Rolls back including the idempotency row. An internal policy or duplicate evaluation error rolls the whole submit back, leaving DRAFT/NEEDS_CLARIFICATION (R6). A retry re-evaluates |
| **Different key on an already-applied command** | Not a replay: the normal guards reject it, 409 `STALE_VERSION` (version moved) or `INVALID_STATE_TRANSITION`. For ML retry/reassess the state x action matrix (section 12) and D1 locking apply |

### 3.2 Retry of ML scoring

Worker de-duplication uses `outbox_task.idempotency_key` ([03](03-Backend-Component-Design.md), [04](04-Data-Model.md)); there is exactly one active `ml_assessment` per revision (D14).

---

## 4. Optimistic concurrency

- `expense.rowversion` (SQL Server `rowversion`, 8 bytes) changes automatically on every update of the expense row.
- Reads return the version as an opaque string (base64 of the rowversion) as `version`; commands carry it back as `expectedVersion`. No ETag/If-Match (R1). Updates are native conditional SQL, not JPA `@Version`.
- Mutating statements are conditional:

```sql
UPDATE expense
SET status = :newStatus, current_revision_no = :rev
WHERE tenant_id = :tenantId AND id = :expenseId
  AND rowversion = :expectedVersion AND status = :expectedStatus;
-- rowsAffected = 0  => STALE_VERSION (version moved) after re-reading to classify
```

- Order of checks in services: scope (404) → permission (403) → self-review (403) → `expectedVersion` vs loaded version (409 `STALE_VERSION`) → state (409 `INVALID_STATE_TRANSITION`) → revision (409 `REVISION_NOT_CURRENT`) → blank reason (422 `VALIDATION_FAILED`) → revision lock and `evidenceToken` (409 `EVIDENCE_CHANGED`) → acknowledgement (422 `ACKNOWLEDGEMENT_REQUIRED`). The conditional UPDATE is the final guard that resolves true races where two transactions pass the pre-checks simultaneously.
- Non-state mutations on the header (draft edits) also check `expectedVersion`, preventing lost updates from two browser tabs.
- ML completion does **not** touch the `expense` row (and there is no aggregate version counter), so a late ML result does not invalidate `expectedVersion`. Instead the frozen revision is the concurrency boundary for decision-relevant evidence (section 4.2): a result that changes the active assessments between page load and decision is detected through `evidenceToken` and surfaces as `EVIDENCE_CHANGED`.

### 4.1 Competing decisions

Two reviewers A and B both open version `v7` of a SUBMITTED expense and decide concurrently.

```mermaid
sequenceDiagram
    autonumber
    actor A as Reviewer A
    actor B as Reviewer B
    participant API as Review API
    participant DB as SQL Server
    A->>API: POST decisions APPROVE expectedVersion v7
    B->>API: POST decisions REJECT expectedVersion v7
    API->>DB: tx A begin, load expense v7 SUBMITTED, checks pass
    API->>DB: tx B begin, load expense v7 SUBMITTED, checks pass
    API->>DB: tx A UPDATE expense WHERE rowversion v7 AND status SUBMITTED
    DB-->>API: A rows affected 1, row lock held
    API->>DB: tx B UPDATE same row
    Note over API,DB: B blocks on row lock until A commits
    API->>DB: tx A INSERT review_decision, INSERT audit EXPENSE_APPROVED, COMMIT
    DB-->>API: B resumes, rowversion changed, rows affected 0
    API->>DB: tx B ROLLBACK, then independent audit CONFLICT
    API-->>A: 200 APPROVED version v8
    API-->>B: 409 STALE_VERSION with currentStatus APPROVED
```

Result: exactly one `review_decision` row for that revision (also guaranteed by `UNIQUE (tenant_id, expense_revision_id)` on `review_decision`; every decision, including clarification, ends the revision's SUBMITTED phase), one state change, one audit success event, one `CONFLICT` event. If B's request arrives after A committed, the early version check returns the same `STALE_VERSION` without touching the row. The same mechanism handles an employee resubmit racing a reviewer decision (only one can match status and version).

### 4.2 Decision protocol and evidence concurrency (D1)

The frozen `expense_revision` row is the concurrency boundary for decision-relevant evidence. Lock mechanics, order and hints (revision, then `ml_assessment`, then `expense`, then inserts) are owned by [04](04-Data-Model.md) and [03](03-Backend-Component-Design.md); semantics are:

1. Every transaction that records a decision, completes an ML attempt (success or terminal failure), retries or reassesses ML for a revision first takes the revision lock (a lock only: the immutable row is never updated). No external IO (ML or LLM call) happens while a lock is held: bundle building and the ML HTTP call precede the completion transaction.
2. **Linearization point.** A decision's linearization point is its commit while holding the revision lock. All ML evidence changes for that revision are totally ordered with it: each is wholly before (the decision observed it) or wholly after (recorded but never changes the decision).
3. **Stale evidence detection.** `GET .../assessments` returns `evidenceToken` = SHA-256 over the canonical list of (assessment id, status, risk level) of the revision's active assessments (wire definition: [10](10-API-Specification.md)). Every decision request carries the `evidenceToken` the reviewer saw. Under the lock the server recomputes it from the same rows. A mismatch gives `409 EVIDENCE_CHANGED` with no decision and no state change, an independent `CONFLICT` audit event is written, and the client reloads and re-decides.
4. **Required acknowledgements are computed under the lock** from the same rows that produced the token, so the requirement and the evidence the decision observed cannot diverge.
5. **Immutable observed evidence.** `review_decision.observed_evidence_json` stores the observed assessment ids, statuses and risk levels, the token, and `viewedExplanationId` if supplied (validated to belong to the revision). The decision audit event carries the same content.
6. **ML completion after a final decision** is recorded on its assessment row and audited, but never changes, reopens or invalidates the decision; the decision keeps its references to the observed assessment ids.

```mermaid
sequenceDiagram
    autonumber
    actor R as Reviewer
    participant API as Review API
    participant W as ML worker
    participant DB as SQL Server
    R->>API: GET assessments
    API-->>R: assessments and evidenceToken T1
    W->>DB: tx lock revision, complete ML row, token becomes T2, COMMIT
    R->>API: POST decision with evidenceToken T1
    API->>DB: tx lock revision, recompute token T2, compare
    DB-->>API: mismatch
    API->>DB: ROLLBACK, then independent audit CONFLICT
    API-->>R: 409 EVIDENCE_CHANGED
    R->>API: GET assessments
    API-->>R: assessments and evidenceToken T2
    R->>API: POST decision with evidenceToken T2 and acknowledgements
    API->>DB: tx lock revision, token matches, compute required signals, insert decision with observed evidence, COMMIT
    API-->>R: 201 decision recorded
    W->>DB: tx lock revision, record later ML result, COMMIT
    Note over W,DB: Decision is unchanged by the later result
```

---

## 5. Self-approval prevention

Defence in depth, all server side:

1. **Queue filtering**: the review queue excludes expenses whose owner user id equals the caller's user id.
2. **Service guard (authoritative)**: in `ReviewDecisionService.decide`, load the owner membership's `user_id`; if equal to the caller's user id, reject with 403 `SELF_REVIEW_FORBIDDEN`. The comparison is by **user id**, not membership id or role, so holding `EMPLOYEE` + `REVIEWER` (or two memberships in different tenants) cannot bypass it (AC-02.4, AC-06.x). The guard applies to all three decisions, including clarification (conservative interpretation).
3. **Audit**: the denied attempt is recorded as `DECISION_DENIED` (outcome `DENIED`, reason `SELF_REVIEW`) via `recordIndependent`.
4. **Database**: `review_decision` stores `reviewer_user_id` and `expense_owner_user_id`; a CHECK constraint `reviewer_user_id <> expense_owner_user_id` is the last line of defence.
5. Feedback (not a decision) on own expense is also refused for consistency.

A tenant administrator who is also an employee can submit but cannot review their own expense. Another reviewer must act. If a tenant has only one reviewer who is also the submitter, the expense waits (documented limitation, no override in MVP).

---

## 6. Acknowledgement rules

Acknowledgements are **required only for APPROVE** (AC-06.4: approving despite known concerns). Reject and clarification need only a non-empty reason. A non-empty `reason` is required for every decision.

### 6.1 Signals

Ack codes are owned by [10](10-API-Specification.md) (D9). Exactly these five exist; the former `POLICY_INCOMPLETE`, `ML_ELEVATED` and `ML_NOT_SUCCEEDED` are retired.

| Signal code | Required when (evaluated under the revision lock on the revision's active assessments) |
|---|---|
| `POLICY_VIOLATION` | `policy_assessment.overall = VIOLATION` |
| `ASSESSMENT_INCOMPLETE` | `policy_assessment.overall = NOT_EVALUATED` **or** `incomplete = true` (no applicable policy, no matching rule, currency mismatch), including a violation that carries incomplete evaluation |
| `POSSIBLE_DUPLICATE` | `duplicate_assessment.status = POSSIBLE_DUPLICATE` |
| `ELEVATED_ML_RISK` | the active `ml_assessment` is `SUCCEEDED` with `risk_level = ELEVATED` |
| `ASSESSMENT_UNAVAILABLE` | no ML assessment, or its status is `PENDING`, `FAILED` or `UNAVAILABLE` (never treated as low risk) |

Compliant + no duplicate + ML `SUCCEEDED` with `LOW` risk requires no acknowledgement.

Note: deterministic assessments always exist for a SUBMITTED revision because they are part of the submit transaction. If they cannot be computed, the submission itself fails and nothing is persisted (AC-04.2). The `incomplete` flag covers evaluation gaps.

### 6.2 Algorithm

```text
begin tx, take revision lock (section 4.2)
if blank(reason): 422 VALIDATION_FAILED
if request.evidenceToken != token(active assessments): 409 EVIDENCE_CHANGED
required = AcknowledgementPolicy.required(active assessments)   // computed under the lock
if decision == APPROVE and required not subset of request.acknowledgedSignals:
      422 ACKNOWLEDGEMENT_REQUIRED { requiredAcknowledgements: required, missingAcknowledgements: required - acknowledged }
persist review_decision: required_signals_json, acknowledged_signals_json ([] for REJECT/REQUEST_CLARIFICATION),
      observed_evidence_json (ids, statuses, risk levels, token, viewedExplanationId?)
```

- Acknowledgements are **required only for APPROVE** (AC-06.4). The client may over-acknowledge; the stored record contains the server-computed `required` set and the acknowledged set. One `review_decision` per revision (any type) is enforced by a unique constraint ([04](04-Data-Model.md)); the losing concurrent decision gets 409.
- Because required signals are computed under the lock after the token check, an ML result that completed after the reviewer opened the page surfaces as `EVIDENCE_CHANGED` (the UI reloads and shows the new `evidenceToken` and signals), not as a silently different requirement. If ML flips from `PENDING` to `SUCCEEDED LOW` between load and decision the reviewer must reload, and `ASSESSMENT_UNAVAILABLE` is then no longer required.
- The system never auto-approves or auto-rejects from ML scores or explanations (AC-06.6): the only code path to `APPROVED/REJECTED` is `ReviewDecisionService.decide` with a human actor (verified by an ArchUnit test that no other class calls `ExpenseStateTransitionPort`).

---

## 7. Clarification flow

```mermaid
sequenceDiagram
    autonumber
    actor R as Reviewer
    actor E as Employee
    participant API as Core API
    participant DB as SQL Server
    R->>API: POST decisions REQUEST_CLARIFICATION reason as question
    API->>DB: tx expense NEEDS_CLARIFICATION, review_decision, audit CLARIFICATION_REQUESTED
    API-->>R: 200
    E->>API: GET history, sees question and decision reason
    E->>API: PUT draft changes expectedVersion
    API->>DB: tx create draft revision 2 as copy of rev 1, apply edits, audit EXPENSE_DRAFT_UPDATED
    E->>API: POST submit with new Idempotency-Key, expectedVersion, clarificationResponse
    API->>DB: tx freeze rev 2, diff vs rev 1, new assessments, outbox, SUBMITTED, audit EXPENSE_RESUBMITTED
    API-->>E: 200 SUBMITTED rev 2
    Note over R,DB: Reviewer sees rev 2 with diff, rev 1 decision and evidence remain accessible
```

Details:
- The clarification question is the `reason` of the `REQUEST_CLARIFICATION` decision; it is displayed to the employee (it is business communication, not an audit-only field).
- The employee may revise any field of the draft revision; category/currency/amount validations are identical to first submission.
- The employee's `clarificationResponse` (max 2000 chars) is stored on the new revision and shown to the reviewer.
- A reviewer deciding on revision 1 after revision 2 was submitted fails with `REVISION_NOT_CURRENT`.
- No timeout/expiry of NEEDS_CLARIFICATION in MVP.
- Duplicate detection for revision N+1 excludes the expense's own earlier revisions (AC-05.2).

## 8. Reviewer feedback

Separate from decisions (AC-06.7). Endpoint resource `review_feedback`:

| Field | Rule |
|---|---|
| `signal` | `POLICY`, `DUPLICATE` or `ML` |
| `usefulness` | `USEFUL`, `NOT_USEFUL`, `INCONCLUSIVE` |
| `revisionNo` | any revision of the expense visible to the reviewer (not necessarily current) |
| `assessmentRef` | policy/duplicate assessment id or `ml_assessment` id with `model_version` (recorded to attribute feedback to the correct model, AC-06.7) |
| Actor | `REVIEWER`, not the expense owner; tenant ACTIVE |
| Cardinality | feedback is **immutable** (D17). Identity = (referenced assessment, reviewer): a second feedback by the same reviewer on the same assessment is `409` (unique index per assessment FK column, [04](04-Data-Model.md)) |
| Allowed when | expense is SUBMITTED or after the decision (APPROVED/REJECTED/NEEDS_CLARIFICATION), never DRAFT |

Feedback does not change expense state and is never an automatic fraud label; monitoring uses it with explicit denominators ([08](08-ML-Pipeline-and-Inference.md)). Audit action `REVIEW_FEEDBACK_RECORDED` in the same transaction.

---

## 9. Audit events catalogue

Common fields on every event (doc 01 `audit_event`): `id`, `occurred_at` (UTC), `tenant_id` (NULL for platform events), `actor_type` (`USER`/`SYSTEM`), `actor_id` (user id; system actors use a fixed id such as `system:outbox-worker`), `resource_type`, `resource_id`, `action`, `outcome` (`SUCCESS`, `DENIED`, `CONFLICT`, `FAILURE`), `before_json`, `after_json`, `correlation_id`, plus `expense_id` and `revision_no` columns where applicable to support journey queries ([04](04-Data-Model.md) to include them).

### 9.1 Redaction rules

| Never stored in audit | Rationale |
|---|---|
| Password hashes, session ids, CSRF tokens, API keys, tokens | AC-11.5 |
| Full expense `description` and `clarificationResponse` text | Unnecessary sensitive free text: store `descriptionSha256` and `descriptionLength` (`changedFields` lists "description") |
| ML `features_json`, evidence bundle, LLM prompt/output | Referenced by id and hash only |
| Email addresses of users in `before/after` | Reference `user_id`; email appears only in `USER_CREATED` as masked (`a***@example.com`) |

Stored: business values needed to understand the change (status, amount, currency, category, merchant, date, decision, reason, acknowledged signals, policy version id, model version, hashes). A `Redactor` component applies an allow-list per `resource_type`; unknown properties are dropped by default.

### 9.2 Events

| Action | Actor | Resource | before → after content | Notes |
|---|---|---|---|---|
| `TENANT_CREATED` | platform admin | tenant | none → slug, name, status, currency, zone | AC-01.6 |
| `TENANT_SUSPENDED`, `TENANT_REACTIVATED` | platform admin | tenant | status before/after, reason | AC-01.6 |
| `TENANT_UPDATED` | platform admin | tenant | changed metadata | |
| `MEMBERSHIP_CREATED` | tenant admin | membership | none → user id (or invited email hash), org unit, employee role, roles | AC-02.6 |
| `INVITATION_ISSUED`, `INVITATION_REISSUED` | tenant admin | membership invitation | membership id, expiry, prior token invalidated (reissue), never the token | D5 |
| `INVITATION_REDEEMED` | invitee | membership invitation | mode `NEW_ACCOUNT` or `EXISTING_ACCOUNT`, membership INVITED → ACTIVE | D5, session id rotated |
| `INVITATION_REDEMPTION_FAILED` | anonymous or user | membership invitation | failure count only | D5, outcome FAILURE, every attempt audited, invitation locked after 5 failures |
| `INVITATION_REVOKED` | tenant admin / system | membership invitation | reason (admin revoke or membership deactivation) | D5 |
| `ROLE_GRANTED`, `ROLE_REVOKED` | tenant admin | membership | roles before/after | privilege escalation denied emits `DENIED` |
| `MEMBERSHIP_DEACTIVATED`, `MEMBERSHIP_REACTIVATED` | tenant admin | membership | status before/after | |
| `ORG_UNIT_CREATED`, `ORG_UNIT_UPDATED` | tenant admin | org_unit | name, parent before/after | |
| `POLICY_DRAFT_CREATED`, `POLICY_DRAFT_UPDATED` | tenant admin | policy_version | rule count and rule diff | AC-03.8 |
| `POLICY_VERSION_PUBLISHED` | tenant admin | policy_version | status DRAFT → PUBLISHED, effective_from, rules hash | rejected publishes (codes in [06 §8](06-Policy-Engine-and-Duplicate-Detection.md)) write no success event |
| `EXPENSE_CREATED` | employee | expense | none → draft summary | |
| `EXPENSE_DRAFT_UPDATED` | employee | expense revision | changed field names, redacted values | |
| `EXPENSE_SUBMITTED` | employee | expense | DRAFT → SUBMITTED, revision no, values summary, idempotency key hash | |
| `EXPENSE_RESUBMITTED` | employee | expense | NEEDS_CLARIFICATION → SUBMITTED, revision no, `materialChange`, `changedFields` | AC-04.4, AC-11.4 |
| `POLICY_ASSESSED` | system | policy_assessment | overall, incomplete, reasons, policy version ids, violated rule ids | same tx as submit |
| `DUPLICATE_ASSESSED` | system | duplicate_assessment | status, matched expense ids (same tenant) | |
| `ML_ASSESSMENT_REQUESTED` | system | ml_assessment | PENDING, model version | same tx as submit |
| `ML_ASSESSMENT_SUCCEEDED` | system (worker) | ml_assessment | PENDING → SUCCEEDED, score, risk level, threshold, model version, evidence hash | |
| `ML_ASSESSMENT_FAILED`, `ML_ASSESSMENT_UNAVAILABLE` | system (worker) | ml_assessment | PENDING → status, error code (08), attempts | completion after tenant suspension is still recorded (section 13) |
| `ML_RETRY_REQUESTED` | reviewer | ml_assessment | status → PENDING, generation | AC-08.5, D11 |
| `ML_REASSESS_REQUESTED` | reviewer | ml_assessment | superseded id, new id, target model version | D11, D14 |
| `EXPENSE_APPROVED` | reviewer | expense | SUBMITTED → APPROVED, reason, required and acknowledged signals, **observed evidence** (assessment ids, statuses, risk levels, `evidenceToken`, `viewedExplanationId`) | AC-11.1, D1 |
| `EXPENSE_REJECTED` | reviewer | expense | SUBMITTED → REJECTED, reason, observed evidence | D1 |
| `CLARIFICATION_REQUESTED` | reviewer | expense | SUBMITTED → NEEDS_CLARIFICATION, question, observed evidence | D1 |
| `DECISION_DENIED` | reviewer (attempt) | expense | attempted decision, denial reason (`SELF_REVIEW`, `MISSING_ROLE`) | independent tx, outcome DENIED |
| `DECISION_CONFLICT` | reviewer (attempt) | expense | attempted decision, expected vs current version, or for `EVIDENCE_CHANGED` the submitted vs current `evidenceToken` | independent tx, outcome CONFLICT (`EVIDENCE_CHANGED` attempts are CONFLICT outcomes) |
| `ACKNOWLEDGEMENT_MISSING` | reviewer (attempt) | expense | missing acknowledgements (10 ack codes) | independent tx, outcome FAILURE, optional |
| `EXPLANATION_REQUESTED` | reviewer (requester) | explanation | expense, revision, requester | written before the provider call (09) |
| `PLATFORM_BOOTSTRAPPED` | system | user_account | bootstrap admin id | first platform admin (05) |
| `LOGIN_THROTTLED` | system | user_account | normalized identity hash, source | independent tx, outcome DENIED (05) |
| `EXPLANATION_GENERATED`, `EXPLANATION_WITHHELD`, `EXPLANATION_UNAVAILABLE` | reviewer (requester) | explanation | status, provider, model id, prompt version, snapshot hash, validation failure codes | |
| `REVIEW_FEEDBACK_RECORDED` | reviewer | review_feedback | signal, usefulness, model version | |
| `MODEL_REGISTERED`, `MODEL_ACTIVATED` | platform admin / system | model_version | version, sha256, previous ACTIVE | AC-08.6 |
| `LOGIN_SUCCEEDED`, `LOGIN_FAILED`, `LOGOUT` | user/anonymous | user_account | no credentials; IP truncated | security events, tenant NULL |

Individual ML inference attempts are stored in `ml_inference_attempt` (not audit) to avoid noise; terminal outcomes are audited.

### 9.3 Atomicity guarantee (AC-11.3)

**Guarantee.** For every financial state change (T3, T4, T5, T6, T8, plus assessment results) the state change, its assessment/decision rows, idempotency record, outbox task and audit event(s) commit in **one database transaction**. There is no state without audit and no audit of a success without state.

**How it is built.**
1. `AuditRecorder.record` is `Propagation.MANDATORY`: it cannot run outside the command's transaction and cannot commit on its own.
2. Audit rows are inserted **before commit and after** the state statement in the same unit of work; any failure rolls back both.
3. `DENIED`, `CONFLICT`, `FAILURE` events are written by `recordIndependent` (REQUIRES_NEW) only **after** the main transaction rolled back; they describe attempts, carry a non-success outcome, and no state changed. They can never describe a state change that did not occur.
4. No external IO and no asynchronous event publishing occurs between the state change and commit.
5. The DB login has no UPDATE/DELETE on `audit_event` (ADR-011).

**How a test proves it (13 Testing).** Test class `AuditAtomicityIT` (Testcontainers SQL Server, profile `test` with `FaultInjector`):

1. *Fault-point sweep*: a test-only `FaultInjector` bean exposes named points inside each command: `AFTER_STATE_UPDATE`, `AFTER_ASSESSMENT_INSERT`, `AFTER_DECISION_INSERT`, `AFTER_AUDIT_INSERT`, `BEFORE_COMMIT` (implemented via a `TransactionSynchronization.beforeCommit` hook). For each command (submit, resubmit, approve, reject, clarify) and each point, run the command with a fault armed. Assert: the HTTP result is 500; `expense.status` and `rowversion` equal the pre-state; no new `expense_revision` frozen/`review_decision`/`outbox_task`/`idempotency_record`/`audit_event` success rows exist; and a retry of the same command (same idempotency key) succeeds with exactly one state change and one audit event.
2. *Audit-insert failure*: arm a fault (or a test-schema trigger that RAISERRORs on `audit_event` insert) and assert the state change did not persist (state cannot be left changed without audit).
3. *Reverse direction*: force failure at `AFTER_STATE_UPDATE` (before audit insert) and assert no audit success event for that expense (audit cannot claim a change that was rolled back).
4. *Connection loss*: abort the connection mid-transaction (Testcontainers pause or `KILL <spid>` from a second connection) between statements and assert the same post-conditions.
5. *Invariant reconciliation query* executed after the full integration suite and in the e2e run: for every `expense` row, the number of success audit events whose `after_json.status` transitions equals the number of status changes derivable from `review_decision` + frozen revisions; no `EXPENSE_APPROVED/REJECTED` audit event lacks a `review_decision` and vice versa.
6. *Privilege test*: connect as the application login and assert `UPDATE audit_event` / `DELETE audit_event` raise permission errors (AC-11.2).
7. *Static check (ArchUnit)*: `AuditRecorder.record` callers are `@Transactional` and no application service catches exceptions from `record` without rethrow.

---

## 10. Read models (D12)

Three distinct read models replace the former single audit-read table. Wire paths and DTOs: [10](10-API-Specification.md). Permissions: [05](05-Security-and-Tenancy.md).

| # | Read model | Audience | Content |
|---|---|---|---|
| 1 | **Workflow history** (`GET .../expenses/{id}/history`) | Owner `EMPLOYEE` and `REVIEWER` | Revisions, status transitions, decisions with reasons, clarification messages. For the owner EMPLOYEE: **no** duplicate, ML or explanation content. REVIEWER additionally sees assessment summaries. Never actor emails of other users |
| 2 | **Expense journey** (section 11, full audit) | `AUDITOR` only | Full per-revision evidence plus merged audit timeline |
| 3 | **Administrative audit events** | `TENANT_ADMIN` only | Policy, membership, invitation, org-unit and tenant-level changes, not financial journeys (R10) |

Platform admin sees only platform/tenant-lifecycle events (tenant_id NULL or tenant lifecycle), not financial events. No audit search exists for EMPLOYEE or REVIEWER, and no modification path exists for anyone. Superseded revisions' events remain readable (AC-11.4).

### 10.1 Workflow history content

Each entry: revision no and frozen time, transition (from, to, time), decision (type, reason, decided time, reviewer display name), clarification question and the employee's `clarificationResponse`. Assessment summaries (REVIEWER only): policy overall, duplicate status, ML status and risk level per revision.

## 11. Reconstructing an expense journey (auditor)

Goal (AC-11.1, read model 2 of section 10): from submission to final decision, show policy version, ML model version, explanation version, actor and reason, for every revision.

**Query model.** `AuditQueryService.journey(expenseId)` returns an `ExpenseJourney`:

```text
ExpenseJourney {
  expense { id, employee, currentStatus, currentRevisionNo }
  revisions[] ordered by revisionNo, each {
      revisionNo, frozenAt, materialChange, changedFields[], values (as frozen),
      policy   { assessmentId, policyVersionId, versionEffectiveFrom, overall, incomplete, reasons, ruleResults[] (snapshot) },
      duplicate{ assessmentId, status, matches[] },
      ml       { assessmentId, status, modelVersion, score, riskLevel, threshold, attempts[] },
      explanations[] { id, status, current (derived, D4), provider, modelId, promptVersion, snapshotHash, createdAt },
      decision { id, decision, reviewer, reason, requiredSignals, acknowledgedSignals, observedEvidence, decidedAt } | null,
      feedback[]
  }
  timeline[]   // merged audit events ordered by occurred_at, id
}
```

**Algorithm.**
1. Authorize (AUDITOR only, section 10); load expense scoped by tenant, else 404.
2. Load revisions, assessments, decisions, explanations, feedback by `expense_id` (tenant-scoped, composite keys).
3. Load audit events where `tenant_id = :t AND (expense_id = :e OR (resource_type, resource_id) IN (rows loaded above))`, ordered by `occurred_at, id`.
4. Join each audit event to its revision via `revision_no`; produce the merged timeline.
5. **Cross-check** (also a test): every `review_decision` has exactly one matching success audit event, every frozen revision has `EXPENSE_SUBMITTED`/`EXPENSE_RESUBMITTED`, and the assessment ids referenced in the decision exist. Mismatches are shown to the auditor as an integrity warning rather than hidden.

Example timeline for a clarification case:

```mermaid
flowchart LR
    A["EXPENSE_CREATED"] --> B["EXPENSE_SUBMITTED rev 1"]
    B --> C["POLICY_ASSESSED VIOLATION v3"]
    C --> D["DUPLICATE_ASSESSED NO_MATCH"]
    D --> E["ML_ASSESSMENT_SUCCEEDED ELEVATED model iforest-2026.11.1"]
    E --> F["EXPLANATION_GENERATED"]
    F --> G["CLARIFICATION_REQUESTED"]
    G --> H["EXPENSE_RESUBMITTED rev 2 material"]
    H --> I["POLICY_ASSESSED COMPLIANT v3"]
    I --> J["EXPENSE_APPROVED with acknowledged signals"]
```

---

## 12. ML retry and reassess semantics (D11, D14)

Only a `REVIEWER`, never on an expense the caller owns (user-id comparison, section 5), may retry or reassess. TENANT_ADMIN holds no such right (D11). Both are idempotent operations (section 3), allowed on any frozen revision regardless of expense status, and **never change a recorded decision** (section 4.2 item 6). Both execute under the revision lock (section 4.2). Exactly one `ml_assessment` per revision is active (D14).

Retry = re-run the same assessment row (same pinned model, generation + 1). Reassess = supersede the active row with a new row (target = ACTIVE model by default, or an explicitly selected verified `REGISTERED` version, see [08 §6.3](08-ML-Pipeline-and-Inference.md)).

| Active assessment state | Retry | Reassess |
|---|---|---|
| `PENDING` | 409 `ML_ASSESSMENT_IN_PROGRESS` | 409 `ML_ASSESSMENT_IN_PROGRESS` |
| `SUCCEEDED` | 409 `ML_ASSESSMENT_NOT_RETRYABLE` | allowed, supersedes the row |
| `FAILED` | allowed: same row back to `PENDING`, generation + 1 | allowed |
| `UNAVAILABLE`, retryable cause | allowed: same row, generation + 1 | allowed |
| `UNAVAILABLE` `INSUFFICIENT_HISTORY` | 409 (not retryable) | allowed |
| `UNAVAILABLE` `NO_ACTIVE_MODEL` (null model) | allowed: pins the current ACTIVE model, else 409 `NO_ACTIVE_MODEL` | allowed if a target version exists |

ML-side codes and the authoritative status mapping: [08](08-ML-Pipeline-and-Inference.md). Wire codes: [10](10-API-Specification.md).

### 12.1 Concurrency under D1

- Retry and reassess take the revision lock, then re-read the active assessment under it, and the matrix above is evaluated on that state. Two concurrent retries: the first moves the row to `PENDING`, the second sees `PENDING` and gets `409 ML_ASSESSMENT_IN_PROGRESS` (or replays on the same idempotency key).
- A retry or reassess changes the active assessments and hence `evidenceToken`. A decision racing it either linearizes before (the retry then acts on a frozen revision and the decision is unchanged) or after (the decision gets `EVIDENCE_CHANGED`).
- A reassessment supersedes the active row and inserts the new row in one transaction, so "one active per revision" is never violated. Decisions keep their references to superseded rows.

## 13. Suspension semantics (D15)

A tenant suspension (or membership deactivation) blocks **subsequent protected user operations** only: no new command (submit, decide, retry, reassess, explanation request) succeeds after it takes effect (404/403 per ADR-006). Nothing is deleted or rolled back. Work already accepted completes: the ML worker finishes in-flight and queued ML attempts and records results on their assessment rows ([08 §6.2](08-ML-Pipeline-and-Inference.md)), audited as system events. A decision committed before suspension stays valid. An in-flight explanation generation re-checks tenant ACTIVE, membership ACTIVE and permission in its final persistence transaction ([09](09-LLM-Explanation-Design.md)). Reactivation resumes normal operation and needs no repair.

## 14. Requirements coverage

| AC | Where |
|---|---|
| AC-04.1 to AC-04.5 | sections 1, 2, 3 |
| AC-05.1, AC-05.2 (revision exclusion) | sections 1.1 (T3, T8), 7 |
| AC-06.1 to AC-06.7 | sections 1, 4.1, 5, 6, 7, 8 |
| AC-02.4 | section 5 |
| AC-08.5 | sections 3.2, 12 and [03](03-Backend-Component-Design.md) |
| AC-09.5 | section 2 (derived explanation currency, D4) |
| AC-11.1 to AC-11.4 | sections 9, 10, 11 |
| NFR-02, AC-N02 | sections 3, 4, 4.2, 9.3 |

---

## 15. Open points / assumptions

1. **Resubmission always creates a new revision**; "material" is a stored classification (assessment-input fields changed) used for display, not a gate. Resubmission with no changes and no response is rejected (`NO_CHANGES_ON_RESUBMIT`).
2. Expiry of NEEDS_CLARIFICATION and withdrawal of submitted expenses are out of scope for MVP (draft deletion was removed, D13).
3. **Audit of login events** (`LOGIN_SUCCEEDED/FAILED/LOGOUT`) is added as security events with `tenant_id` NULL, not demanded by requirements but consistent with FR-11.

---

## Change log 1.0-rc1

| ID | Sections changed |
|---|---|
| D1 (SG-001) | 1.1 (T4-T6), 1.2, 4 (check order, ML note), new 4.2 with sequence diagram, 6.2, 9.2 (decision events carry observed evidence, EVIDENCE_CHANGED as CONFLICT), 11 |
| D4 (SG-004) | 1.1 (T8), 2 rule 5, 2.1, 11 (derived explanation currency) |
| D5 (SG-005) | 9.2 (INVITATION_ISSUED/REISSUED/REDEEMED/REDEMPTION_FAILED/REVOKED) |
| D6 (SG-006) | 3 rewritten (link to 10 §1.2, workflow meaning only, explanation removed from idempotent operations) |
| D9 (SG-009) | 6.1, 6.2, 9.2 (new ack codes) |
| D10, D11 | 1.3, 5, 12, 9.2 (reviewer-only retry/reassess) |
| D12 (SG-012) | 10 (three read models, 10.1), 11 |
| D13 (SG-013) | 1.2, 15 |
| D14 (SG-014) | new 12 and 12.1 (state x action matrix, concurrency) |
| D15 (SG-015) | new 13, 9.2 |
| D17 (SG-017) | 8 (feedback immutability and identity) |
| D18 (SG-018) | 1.1, 1.2, 4, 7 (`REVISION_NOT_CURRENT`, blank reason 422 `VALIDATION_FAILED`) |
| Consistency pass (stage 2A) | Names aligned to 10/05 registry; single-owner links checked |
