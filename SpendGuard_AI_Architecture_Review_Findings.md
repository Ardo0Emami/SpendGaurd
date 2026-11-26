# SpendGuard AI — Architecture Review Findings

**Status:** Preliminary review findings; pending independent verification and design-owner approval.
**Baseline:** Design documentation uploaded on 2026-11-25, including API specification v0.2 and other design documents v0.1.
**Decision:** REQUEST CHANGES (conditional approval of the overall architecture).

These are findings from a static design review, not confirmed implementation defects. Verify each claim against the authoritative requirements and the current repository documents. The recommended fixes are proposals, not approved architecture decisions. Do not implement code or modify design documents until the design owner approves the decisions.

## SG-001 — Race between ML completion and expense approval

**Severity:** High — financial correctness / concurrency.

**References:** `07-Expense-Lifecycle-and-Review-Workflow.md`, sections 4 and 6; `03-Backend-Component-Design.md`; `04-Data-Model.md`. Related acceptance criteria: AC-06.4, AC-N02.

**Claim:** ML completion does not change the expense rowversion. Recomputing required acknowledgements inside the review transaction is insufficient by itself if an ML worker can commit a new assessment between that check and the decision commit under the documented isolation level.

**Example:** A reviewer acknowledges `ML_NOT_SUCCEEDED` while ML is `PENDING`. The worker commits an `ELEVATED` risk assessment before the approval commits. The approval may succeed without acknowledgement of that elevated risk because the expense rowversion has not changed.

**Recommended fix:** Establish an explicit linearization point for reviewer decisions and updates to decision-relevant evidence. Consider a shared aggregate/evidence version checked atomically on decision, or a shared lock acquired by both paths before checking/updating evidence. Define which evidence must be acknowledged at that point. Do not require a long-lived lock during external inference.

**Regression test:** Force ML completion between acknowledgement validation and approval persistence. Verify that either approval is rejected as stale and requires updated acknowledgement, or the operations are serialized so the decision is valid against its authoritative evidence snapshot. Also test ML completion after a valid final decision.

## SG-002 — SQL Server outbox claim hints under RCSI

**Severity:** High — runtime correctness.

**References:** `04-Data-Model.md`, isolation convention; `03-Backend-Component-Design.md`, outbox claim SQL; `12-Deployment-DevOps-Observability.md`; `13-Testing-Strategy-and-Traceability.md`.

**Claim:** The database enables `READ_COMMITTED_SNAPSHOT ON`, while the outbox claim query uses `WITH (UPDLOCK, READPAST, ROWLOCK)`. Under default READ COMMITTED isolation with RCSI enabled, SQL Server restricts use of READPAST. The exact proposed SQL may fail or require different locking hints/isolation settings.

**Recommended fix:** Validate the actual claim statement under the documented SQL Server 2022 settings. Evaluate a compatible locking-read configuration such as `READCOMMITTEDLOCK` with `UPDLOCK, READPAST`, taking account of SQL Server's restrictions on combining hints (do not simply append `READCOMMITTEDLOCK` to `ROWLOCK`). Preserve atomic claiming, lease ownership and concurrent worker safety. See Microsoft documentation: https://learn.microsoft.com/en-us/sql/t-sql/queries/hints-transact-sql-table

**Regression test:** Run the production claim SQL against real SQL Server with RCSI enabled. Exercise two concurrent workers, locked rows, lease expiry and recovery; verify no duplicate successful claim of the same lease and no permanent starvation in the tested scenario.

## SG-003 — LLM validation does not establish semantic correctness

**Severity:** High — AI / financial correctness.

**References:** `09-LLM-Explanation-Design.md`, output validation gate; `03-Backend-Component-Design.md`, explanation module; `13-Testing-Strategy-and-Traceability.md`. Related requirement: FR-09.

**Claim:** Checking whether numbers in generated prose occur somewhere in the evidence is not enough to establish that each number is attached to the correct fact. Forbidden-word filters also cannot guarantee that generated prose contains no unauthorized conclusions.

**Example:** Verified expense amount = CAD 680, policy limit = CAD 350, excess = CAD 330. A generated explanation says the expense is CAD 350 and the limit is CAD 680. Both amounts appear in the source evidence, yet the statement is false.

**Recommended fix:** Bind each asserted fact to a typed evidence reference, validate the relationship as well as the value, and render sensitive financial facts deterministically from verified data. Consider constrained explanation templates or structured selections instead of relying on arbitrary generated factual prose. Preserve a deterministic fallback and do not claim that arbitrary text can be fully semantically verified by a numeric or keyword filter.

**Regression test:** Submit swapped values, incorrect comparisons, wrong currencies, mismatched evidence references, unsupported causal claims and unauthorized approval/fraud conclusions. Verify incorrect output is withheld or cannot be represented by the output contract.

## SG-004 — Stale or concurrently generated explanations

**Severity:** Medium–High — evidence consistency.

**References:** `09-LLM-Explanation-Design.md`, generation flow and current explanation semantics; `03-Backend-Component-Design.md`, explanation transaction boundaries; `04-Data-Model.md`; `10-API-Specification.md`. Related acceptance criterion: AC-09.5.

**Claim:** The explanation snapshot is created in one transaction, the external provider is called outside it, and the result is persisted in another transaction. The evidence can change during that interval (e.g., ML completion, reassessment or a new expense revision). A late response may be treated as current despite describing old evidence, depending on the intended scope of `is_current` and how reads select explanations.

**Recommended fix:** Define currentness precisely (per revision, evidence snapshot and/or current expense view). Before publishing a result as current, atomically revalidate the relevant revision and evidence identity. Retain historical explanations without presenting them as current evidence. Make concurrent identical requests and late responses safe; avoid holding DB locks during external IO.

**Regression test:** Block a provider response, change ML evidence or resubmit a new revision, then release the response. Verify it cannot replace the explanation of newer evidence. Test two simultaneous generation requests completing in reverse order.

## SG-005 — Cross-tenant account enumeration through invitations

**Severity:** Medium — security / privacy.

**References:** `05-Security-and-Tenancy.md`, membership invitation/activation flow; `10-API-Specification.md`; `11-Frontend-Design.md`. Related criteria: AC-01.2, AC-01.3.

**Claim:** The described membership creation flow returns an activation token for a newly created global account, but returns `activationToken = null` for an existing global account. Identical response shape does not prevent inference if the values differ. A tenant administrator may be able to distinguish whether an email already belongs to an account outside their tenant.

**Recommended fix:** Design an invitation/activation flow with tenant-visible behavior independent of global account existence. A uniform tenant-scoped invitation response with private account activation/acceptance handling is one option. Check status codes, response fields, subsequent reads and obvious timing differences. Avoid returning account credentials or enabling an administrator to take over an existing account.

**Regression test:** Compare invitations for an unknown email and for an email registered only in another tenant. Verify the caller cannot distinguish global account existence from the supported API responses or visible membership state, while legitimate onboarding still works.

## SG-006 — Inconsistent idempotency contracts

**Severity:** Medium — API contract / reliability.

**References:** `10-API-Specification.md`, section 1.2; `07-Expense-Lifecycle-and-Review-Workflow.md`, idempotency section; `04-Data-Model.md`, idempotency records; `03-Backend-Component-Design.md`.

**Claim:** The initial review identified potentially inconsistent definitions of retention (24 vs 48 hours), business-level replay with a different key (return existing result vs 409), and support for optional expense creation keys versus the operation set in the data model. These differences must be checked against the current documents and canonical precedence rules, not assumed to be defects if they describe distinct cases. External LLM requests also need explicit handling of in-flight calls and crash recovery.

**Recommended fix:** Specify one consistent contract per operation: key scope (including concrete resource identity or equivalent payload binding), canonical request hash, retention, response replay, changed payload, concurrent requests, business-level duplicate commands, and authorization checks before replay. For LLM requests, define durable reservation/lease/recovery behavior and distinguish idempotent local effects from any guarantee about external provider calls or billing.

**Regression test:** Same key/same payload; same key/different payload; same key/different resource; different key/same logical operation; concurrent requests; expired key; revoked permissions before replay; crash before/after external call and before final result persistence.

## SG-007 — Inconsistent insufficient-history ML behavior

**Severity:** Medium — ML service contract.

**References:** `03-Backend-Component-Design.md`, evidence and ML result handling; `08-ML-Pipeline-and-Inference.md`, minimum peer history; `07-Expense-Lifecycle-and-Review-Workflow.md`; `10-API-Specification.md`; `11-Frontend-Design.md`.

**Claim:** The backend design describes limited historical context as potentially producing `SUCCEEDED` with qualification, while the ML design specifies `UNAVAILABLE` below ten historical peers. Verify whether these statements apply to the same feature population and fallback stage; if so, they conflict.

**Recommended fix:** Define the exact minimum-data gate, fallback order (if any), status and reason code. Prefer `UNAVAILABLE` when the minimum data necessary for a valid score cannot be met; do not display unavailable as low risk. Ensure training, serving, backend, API, UI and reviewer acknowledgement rules agree.

**Regression test:** Zero peers, just below threshold, exactly at threshold, sufficient peers with missing optional features, and failed fallback. Verify consistent status, score presence/absence, display and acknowledgement behavior.

## SG-008 — Historical ML evidence may not be reproducible on retry

**Severity:** Medium–High — ML reproducibility.

**References:** `08-ML-Pipeline-and-Inference.md`, point-in-time bundle selection; `03-Backend-Component-Design.md`, ML orchestration and retries; `04-Data-Model.md`, assessments and artifacts. Related criteria: AC-08.2, AC-08.5.

**Claim:** Filtering historical records by `submitted_at` before a target expense's timestamp does not alone guarantee the same evidence set on retries. A concurrent transaction can assign an earlier timestamp but commit after the original evidence selection. A later query with the same cutoff may include the late-committed record. A hash detects differences but cannot reconstruct missing original inputs.

**Recommended fix:** Clarify the reproducibility contract: distinguish a retry of an existing assessment from an intentional new reassessment. For exact replay, persist the original evidence bundle or sufficient immutable inputs/references and selection metadata, along with the model version and feature/schema version. Reuse these for retry; define explicitly when reassessment may use different evidence. Consider retention, tenant isolation and data minimization.

**Regression test:** Create a late-committing historical submission, build an evidence bundle before it commits, then retry after commit. Verify the retry uses the same inputs and model version as the original logical assessment, or follows a separately documented and justified contract. Test that intentional reassessment is distinguishable in history.

## Independent review instructions

For each SG finding:

1. Classify it as valid, partially valid, invalid, or already resolved, with exact references to current design files and relevant requirement/AC identifiers.
2. Provide a concrete execution scenario or contract contradiction; distinguish confirmed defects from theoretical risks and differences in scope.
3. Identify impacted documents and downstream behavior.
4. Compare reasonable alternatives, including the smallest correct solution, and explain trade-offs.
5. Recommend a decision and regression/acceptance tests.

Perform the cross-document consistency review alongside these findings, consolidating overlapping issues. Cover state transitions, API contracts, authorization, transaction boundaries, asynchronous processing, model versioning and historical evidence. Raise additional findings with unique IDs. Prioritize correctness, security and maintainability; preserve mandatory requirements and keep optional infrastructure outside the MVP critical path.

Return a single review report with an actionable decision table. Do not automatically accept these recommendations. Do not modify design documents or implementation until the design owner explicitly approves the proposed decisions.
