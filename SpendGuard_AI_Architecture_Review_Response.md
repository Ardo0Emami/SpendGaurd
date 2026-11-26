# SpendGuard AI — Independent Architecture Review Response

**Responds to:** `SpendGuard_AI_Architecture_Review_Findings.md` (SG-001 … SG-008)
**Baseline:** `Doc/` design set as of 2026-11-25 (01 v0.2 with §11 R1–R18, API spec v0.2, others v0.1)
**Status:** Proposed decisions — **nothing applied**. No design document or code has been changed. Every "Recommended" item below needs design-owner approval.
**Method:** each claim checked against the quoted text of the current documents (file:line references are to the current files) and against `SpendGuard_AI_Requirements.md`. Additional findings SG-009+ came from a cross-document consistency sweep; each was re-verified by quote before inclusion.

---

## 0. Decision table (summary)

| ID | Topic | Reviewer severity | Verdict | Our severity | Recommended decision (smallest correct) | Docs touched if approved |
|---|---|---|---|---|---|---|
| SG-001 | ML completion vs approval race | High | **Partially valid** | Medium | Locking read (`UPDLOCK, READCOMMITTEDLOCK`) of the revision's ML rows inside the decision tx + store observed evidence state in the decision. No shared aggregate version. | 01, 03, 04, 07, 10 |
| SG-002 | Outbox claim hints under RCSI | High | **Valid (unverified risk)** | Medium | `WITH (UPDLOCK, READPAST, READCOMMITTEDLOCK)`, drop `ROWLOCK`; one lease-recovery mechanism (reaper, as 03); mandatory Testcontainers proof | 03, 04, 08, 13 |
| SG-003 | LLM validation not semantic | High | **Valid** | High | No numerals/currencies/dates in LLM text; typed placeholders `{{REF.field}}` rendered server-side with labels; heuristics documented as defence-in-depth only | 09, 10, 11, 13 |
| SG-004 | Stale / concurrent explanations | Med–High | **Valid** | Medium | Delete the stored `is_current` flag; derive "current" at read time (current revision + current snapshot hash) | 01 (R16), 04, 09, 10, 11 |
| SG-005 | Account enumeration via invitations | Medium | **Valid (+1 extra leak)** | Medium | Tenant-scoped invitations (membership `INVITED`, token always returned, account created/linked only on acceptance); remove tenant-admin credential reset | 04, 05, 10, 11, 13 |
| SG-006 | Idempotency contracts | Medium | **Valid** | Medium | One contract owned by 10 §1.2; resource bound into hash; 24 h; `409` for different-key business repeats; **drop** idempotency requirement for explanations | 01 (R9), 03, 04, 07, 09, 10 |
| SG-007 | Insufficient-history status | Medium | **Already resolved — residual in 03 §8.5** | Low | 03 §8.5 replaced by reference to 08's error table; no fallback model | 03 |
| SG-008 | Evidence reproducibility on retry | Med–High | **Partially valid** | Low–Medium | Correct the false claim in 08; define contract: evidence fixed at first *successful* scoring (`features_json` + `evidence_hash` authoritative). Optional: persist evidence manifest | 08 (+04 if option B) |
| SG-009 | Ack signal codes differ (07 vs 10) | — | **New** | High | Use 10's codes everywhere (R18) | 07, 11 |
| SG-010 | Evidence summary leaks to employees | — | **New** | Medium–High | `EVIDENCE_READ` not granted to EMPLOYEE | 05, 10 |
| SG-011 | ML retry/reassess role mismatch | — | **New** | Medium | REVIEWER only (not own expense) | 07, 08 |
| SG-012 | Expense-journey authorization mismatch | — | **New** | Medium | Journey = AUDITOR only (as 05/10); remove 07 §10 extra rows | 07, 11 |
| SG-013 | Draft DELETE without state/audit | — | **New** | Medium | Remove the endpoint (07 already declares discard out of scope) | 05, 10 |
| SG-014 | Retry/reassessment edge cases (no model, non-terminal rows) | — | **New** | Medium | Pin ACTIVE model on retry of null-model row; reassess only from terminal rows, supersede atomically | 03, 07, 08, 10 |
| SG-015 | Tenant suspension vs async work undefined | — | **New** | Low–Medium | Workers complete already-accepted work; suspension blocks users only | 03, 08 |
| SG-016 | Monitoring feedback denominators inconsistent | — | **New** | Low–Medium | One definition in 08, labelled in 10; numerator ⊆ denominator | 08, 10 |
| SG-017 | Feedback supersede vs unique constraint | — | **New** | Low | Keep 04 rule (one per reviewer/signal/revision, `409`) | 10 |
| SG-018 | Contract naming drift (bundle) | — | **New** | Low | Mechanical renames listed in §SG-018 | 03, 07, 08, 09, 10 |

**Cross-cutting recommendation (maintainability):** most of SG-006/007/009/016/018 are the same root cause — normative content duplicated across documents. Adopt a **single-owner rule** and replace copies by links:

| Contract | Owner doc |
|---|---|
| Endpoint paths, DTO fields, error/ack codes, headers | 10 |
| Tables, columns, constraints, isolation | 04 |
| Transaction boundaries, outbox/worker mechanics | 03 |
| State machine, acknowledgement rules, audit catalogue | 07 |
| Permission matrix | 05 |
| ML service error codes, features, metric semantics | 08 |
| LLM snapshot, output contract, gate | 09 |

---

## SG-001 — Race between ML completion and expense approval

**Verdict:** Partially valid. **Severity:** Medium (reviewer: High).

**Evidence**
- 07 §4 l.145: "ML completion does **not** touch the `expense` row … the acknowledgement requirement is recomputed server-side at decision time."
- 07 §6.2 l.221: "Required signals are recomputed under the same transaction as the decision, so an ML result that completed after the reviewer opened the page … the call fails with `ACKNOWLEDGEMENT_REQUIRED`."
- 04 §1 l.20 and 03 l.487: `READ_COMMITTED_SNAPSHOT ON`; "Concurrency-critical statements use conditional updates, not isolation upgrades."
- 03 §8.3 step 4: worker completes with `UPDATE ml_assessment … WHERE id=? AND status='PENDING'` in its own short transaction.

**Scenario (confirmed)**
1. t0 decision tx reads `ml_assessment` = `PENDING` (RCSI statement snapshot). Required = {`ASSESSMENT_UNAVAILABLE`}; the reviewer acknowledged it.
2. t1 the worker commits `SUCCEEDED / ELEVATED` (no lock conflict: the decision tx holds no lock on that row).
3. t2 the decision tx updates `expense` (rowversion unchanged → succeeds), inserts `review_decision`, commits.

**Where we challenge the reviewer.** The worker never reads `expense` or `review_decision`, so the execution is **serializable as "decision → ML completion"**. The approval is valid against the evidence it observed: ML was not available, and that was acknowledged, which is what AC-06.4 asks for ("incomplete assessment … acknowledgement"). The financial decision itself is therefore not wrong. The real defects are:
- (a) the documented guarantee in 07 l.221 is **false** in the t0–t2 window;
- (b) **audit ambiguity (AC-11.1):** the decision references the ML assessment by id, the row later shows `SUCCEEDED/ELEVATED`, and `completed_at` (assigned before commit) can be earlier than `decided_at`. An auditor would see "approved an ELEVATED expense without ELEVATED acknowledgement".

**Affected:** AC-06.4, AC-11.1, AC-N02. Docs: 03 §8.3, 04 (`review_decision`), 07 §4/§6, 10 decision DTO.

**Alternatives**

| Option | Pros | Cons |
|---|---|---|
| A. Shared aggregate version: worker bumps `expense.rowversion` on completion | Single linearization token | Couples the worker to the expense row; every ML completion makes open reviewer pages fail with `STALE_VERSION`; employee draft edits are unaffected but the review UX churns |
| **B. Locking read** of the current revision's ML rows in the decision tx: `SELECT … FROM ml_assessment WITH (UPDLOCK, READCOMMITTEDLOCK) WHERE revision_id=? AND is_active=1` before computing required signals | Commit order = logical order (the worker's completion UPDATE waits a few ms until the decision commits); no new columns; no external IO under lock | Must be done for every read that feeds the acknowledgement rule; needs an integration test |
| C. SERIALIZABLE decision tx | No code-level locking | Range locks, higher deadlock risk, global behaviour change |
| D. Store observed evidence state in the decision | Fixes audit (b) | Alone does not fix (a) |

**Recommended:** **B + a minimal D.**
- In the decision transaction, take the locking read (B) on the revision's ML rows in a fixed order (ML rows → expense row). The worker never locks `expense`, so no lock cycle exists.
- Persist `review_decision.observed_evidence_json` = `{policyAssessmentId, duplicateAssessmentId, ml:[{id, status, riskLevel}], explanationId?}` and include the same in the `EXPENSE_APPROVED` audit event.
- This also resolves the dangling "explanation if viewed" reference in 07 l.215, which has no column in 04.
- Policy and duplicate assessments are immutable after submit, so they need no lock.
- Reassessment already updates the old row's `is_active` and is therefore serialized by the same lock.

**Regression / concurrency tests**
1. Fault-inject a pause after required-signal computation. The worker attempts completion during the pause and must block. The decision commits with observed `PENDING`; the worker then commits `ELEVATED`. The decision is unchanged and the audit shows the observed state.
2. Worker commits first, then decision with only `ASSESSMENT_UNAVAILABLE` acknowledged → `422 ACKNOWLEDGEMENT_REQUIRED` with `ELEVATED_ML_RISK`.
3. ML completion after a final decision: recorded, expense state unchanged (AC-06.6), no new decision.
4. Reassessment concurrent with approval: one of them waits, no deadlock (run 200 iterations).
5. The journey (AC-11.1) shows the decision's observed ML state, not the later state.

---

## SG-002 — SQL Server outbox claim hints under RCSI

**Verdict:** Valid as an unverified runtime risk, plus an internal inconsistency. **Severity:** Medium (reviewer: High). It fails loudly, not silently: if the statement is rejected, the first integration test or first poll fails. It cannot corrupt data.

**Evidence**
- 03 §8.2 l.523-535: `FROM outbox_task WITH (UPDLOCK, READPAST, ROWLOCK)` under database `READ_COMMITTED_SNAPSHOT ON` (04 l.20).
- 04 l.818 and 08 §6 l.503 repeat the hint set. 08 adds expired-lease reclaim inside the claim query, while 03 §8.4 uses a separate **reaper**. These are two different recovery designs for the same table.
- 08 says the poll interval is 1 s with backoff "5 s, 15 s, 45 s, 2 min, 5 min"; 03 §8.4 says 2 s and 5/15/45/135 s.

**Verification attempt:** I tried to run the statement against SQL Server 2022 locally, but pulling the image from `mcr.microsoft.com` failed (network EOF). The verdict therefore rests on Microsoft's documented hint restrictions for READPAST under RCSI, which say to use `READCOMMITTEDLOCK`, plus a required test. It is **not** empirically confirmed.

**Scenario:** the statement is rejected, or READPAST behaves unexpectedly under RCSI. Either no task is ever claimed (all ML stays `PENDING` → reviewers must acknowledge `ASSESSMENT_UNAVAILABLE`; AC-08.1 demo fails) or workers block instead of skipping.

**Affected:** AC-08.1, AC-08.4, AC-08.5, AC-N02.

**Alternatives**

| Option | Notes |
|---|---|
| **A. `WITH (UPDLOCK, READPAST, READCOMMITTEDLOCK)`** (drop `ROWLOCK`; row locks result from the index seek anyway) | Documented compatible form; minimal change |
| B. `UPDLOCK` only (no READPAST) | Always valid. A second claimer briefly waits for the first claim tx, which lasts milliseconds. Acceptable at MVP scale (one instance, four threads). **Fallback if A fails the test.** |
| C. Session `SET TRANSACTION ISOLATION LEVEL REPEATABLE READ` for the claim | Works, but broader locking and an easy-to-forget session state |
| D. Message broker | Contradicts ADR-007; rejected |

**Recommended:** A, with B as the documented fallback chosen by the test result. Keep **one** lease-recovery mechanism: the **03 reaper**, which resets expired leases to `PENDING`, or to `DEAD` + `ml_assessment UNAVAILABLE WORKER_ABANDONED` when attempts are exhausted. Remove reclaim-in-claim from 08. 03 owns poll and backoff values; 08 links to them.

**Tests** (Testcontainers SQL Server 2022; assert `sys.databases.is_read_committed_snapshot_on = 1` first)
1. The production claim SQL executes without error.
2. Two claimers with overlapping candidate sets → disjoint claimed ids (1,000 iterations).
3. Claimer 1 holds its tx open; claimer 2 skips those rows (A) or waits and then gets the rest (B). No row is claimed twice.
4. Lease expiry → reaper → re-claim; the stale worker's fenced completion updates 0 rows and discards its result.
5. attempts = max with an expired lease → `DEAD`; the assessment becomes `UNAVAILABLE`; one audit event.
6. Starvation: 50 due tasks, 4 workers → all `DONE` within bound.

---

## SG-003 — LLM validation does not establish semantic correctness

**Verdict:** Valid. **Severity:** High.

**Evidence**
- 09 §6.1 check 4: "Allowed value set = all numeric snapshot values … any money value in text must be **some** snapshot/derived money value".
- Checks 5–6 are regex lexicons and polarity words.
- The reviewer's example ("expense is CAD 350, limit CAD 680") passes checks 2, 4, 5 and 6: both numbers exist, the currency pairs correctly, the finding cites `POL-1` with `EXCEEDS_LIMIT`, and the text contains "exceeds".

**Scenario:** a GENERATED explanation states swapped values. The reviewer reads authoritative-looking but false financial facts. This violates AC-09.2 ("numbers must agree with the source evidence") and AC-09.4.

**Affected:** AC-09.2, AC-09.3, AC-09.4, AC-09.8. Docs: 09 §4.2.1/§6, 10 explanation DTO, 11 explanation panel, 13 eval cases.

**Alternatives**

| Option | Pros | Cons |
|---|---|---|
| A. Better numeric heuristics (value-to-label proximity parsing) | No contract change | Still unprovable; brittle English parsing |
| B. Second LLM / NLI verifier | Catches some semantics | Non-deterministic, costly, itself unverifiable; adds a dependency |
| C. Fully templated findings (LLM only ranks) | Provably correct | The LLM adds almost nothing beyond the deterministic summary |
| **D. Facts by reference:** LLM text may not contain numerals, currency codes/symbols or dates; it inserts typed placeholders `{{POL-1.amount}}`, `{{POL-1.limit}}`, `{{POL-1.excess}}`, `{{FACT-amount}}`, `{{ML-1.score}}`, … from a per-evidence-type field whitelist. The server renders each placeholder **with its label**, e.g. "CAD 680.00 (expense amount) exceeds CAD 350.00 (policy limit) by CAD 330.00 (excess)" | Every rendered number is correct by construction; a misbinding becomes visible because the label travels with the value; deterministic gate | Prompt and schema change; residual risk of a wrong relationship in prose |

**Recommended:** **D.**
- Gate rules:
  - any digit outside placeholders and evidence ids → `WITHHELD NUMERIC_LITERAL`;
  - an unknown placeholder or field → `UNKNOWN_EVIDENCE_REF`;
  - a placeholder whose ref is not cited in that finding's `evidenceRefs` → `KIND_REF_MISMATCH`.
- Keep the lexicon and polarity checks, but 09 must state explicitly that they are **heuristic defence-in-depth, not proof of semantic correctness**.
- The UI keeps the label "AI-generated, advisory; authoritative facts shown alongside" and always shows the deterministic evidence summary (ADR-016).

**Tests** (add to the 09 eval suite; deterministic fake provider)

| Injected output | Expected result |
|---|---|
| Raw numerals | WITHHELD |
| Swapped placeholders | Renders self-labelled; additionally polarity case "within limit" with `EXCEEDS_LIMIT` → WITHHELD |
| Wrong currency literal | WITHHELD |
| Placeholder from an uncited ref | WITHHELD |
| Unknown field | WITHHELD |
| "approve this", "fraudulent", "intentionally" | WITHHELD |
| Unsupported causal claim | Documented as residual risk; lexicon catches the listed forms |

Also: CAD 680 / 350 renders excess 330.00 exactly (AC-09.2), and an injection description never produces a placeholder outside the whitelist.

---

## SG-004 — Stale or concurrently generated explanations

**Verdict:** Valid. **Severity:** Medium.

**Evidence**
- 09 §2 diagram: after the provider call, "explanation(GENERATED, is_current=true), older is_current=false".
- 09 §8 l.325-327: resubmission sets earlier revisions' explanations `is_current = 0` "in the same transaction that creates revision N+1". Stale-within-revision is computed on read via hash.

**Scenario (confirmed):** request A builds a snapshot for revision 2 → the employee resubmits (revision 3; revision-2 explanations cleared) → A's response arrives and is stored `GENERATED, is_current=true` for revision 2. A query for "the current explanation of the expense" returns a revision-2 explanation, which violates AC-09.5 ("a material resubmission invalidates the explanation as current"). The second race: two requests with different snapshot hashes (ML completed in between) finish in reverse order, so the older one wins `is_current`. The read-time stale flag masks this, but the stored flag is wrong.

**Affected:** AC-09.5, AC-11.1. Docs: 01 R16, 04 `explanation`, 09 §2/§8, 10, 11.

**Alternatives:**
- A. Atomic revalidation before publish (a conditional insert that recomputes revision and hash under lock). Correct, but it needs locks on assessment rows and still needs the read-time stale check, because ML can complete right after publish.
- **B. Derive currentness; store nothing mutable.** The current explanation is the latest `GENERATED` row whose `revision_no` equals the expense's last submitted revision **and** whose `evidence_snapshot_hash` equals the hash recomputed from current persisted assessments (already computed on every read per 09 §8).

**Recommended:** B. Delete the `is_current` column and its updates. Rows become insert-only, late responses are harmless, history is retained, and there is no race left to test except the derivation itself. Our recommendation for SG-006 (no idempotency key on explanations) relies on this.

**Tests**
1. Block the provider, complete ML, release → the result is stored but not current (hash differs).
2. Block the provider, resubmit, release → not current (revision differs); visible in history under revision 2.
3. Two requests completing in reverse order → current = the row matching the current hash.
4. A cache hit returns only a row matching the current hash.

---

## SG-005 — Cross-tenant account enumeration through invitations

**Verdict:** Valid, plus one additional leak. **Severity:** Medium.

**Evidence**
- 05 §3.7 l.152: "If the account exists (other tenant), only the membership is created and **no token is issued** … `activationToken` is null where not applicable". 10 l.192 and l.164 say the same.
- Identical shape with different values still leaks existence.
- **Extra leak:** 10 l.198 / 05 l.154: credential reset returns `403 ACCESS_DENIED` when the target has memberships in other tenants. This tells a tenant admin that the user belongs elsewhere.
- **Consent gap:** an existing account is silently attached to a new tenant.

**Scenario:** a tenant admin of tenant A invites `x@corp.com`. A null token means the person has an account in another tenant. That is a cross-tenant inference, which AC-01.2 forbids ("infer the existence").

**Affected:** AC-01.2, AC-01.3, AC-02.6, AC-N01. Docs: 04 (`membership.status`, invitation table), 05 §3.7, 10, 11, 13.

**Alternatives:**
- A. Always return a dummy token for existing accounts. This deceives the admin, and redeeming it reveals the truth.
- B. Email-based invitations. No email in MVP; out of scope.
- **C. Tenant-scoped invitations:**
  - The membership is created with status `INVITED`, and an invitation token is **always** returned with an identical shape.
  - No account is created or linked at invite time, so both paths perform identical writes.
  - On acceptance (`POST /auth/invitations/accept {token}`), if no account exists for the invited email, the user sets a password and the account is created.
  - If an account exists, the user must **authenticate as that account** to accept, so there is no takeover and consent is explicit.

**Recommended:** C, and **remove tenant-admin credential reset**:
- Tenant admins may only re-issue tokens for memberships still `INVITED`.
- Password reset for active accounts is a platform-admin action; there is no email in MVP.
- `membership.status` gains `INVITED` (no access until `ACTIVE`).
- The platform initial-admin flow (10 l.164) uses the same mechanism.

**Tests**
1. Invite an unknown email vs an email existing only in tenant B → identical status code, fields (token non-null), membership state `INVITED` and audit shape.
2. Timing: no account write in either path.
3. Accepting an invitation for an existing account without logging in → `401`; no password is changed.
4. An `INVITED` membership cannot access tenant resources.
5. Tenant admin calling credential reset → endpoint absent / `403` uniformly for every target.
6. Re-invite issues a new token and the old token is invalid.

---

## SG-006 — Inconsistent idempotency contracts

**Verdict:** Valid. **Severity:** Medium.

**Evidence (confirmed contradictions)**

| Aspect | Doc A | Doc B |
|---|---|---|
| Retention | 10 l.33 and B3 l.586: "retained 24 h" | 04 l.853, 03 l.859, 07 l.104: 2 days |
| Different key on an already-submitted revision | 10 l.33: "returns the existing result" | 07 l.115: `409 STALE_VERSION` / `INVALID_STATE_TRANSITION` |
| Replay header | 10: `Idempotent-Replayed` | 07 l.111: `Idempotent-Replay` |
| Scope | 10: "(tenant, user, method + path template)" — the path template excludes the expense id | 07: hash includes the expense id |
| Operations | 10: expense creation "optional but honoured" | 04/07: operation set lacks creation |

Explanation requests are declared idempotent "in the same transaction as the command" (04 l.856, R9), but the explanation flow calls the provider for up to 35 s **outside** any transaction (09 §2). The protocol cannot apply without holding a transaction across external IO, and it is otherwise undefined for crashes.

**Scenario:** a client reuses one key for submitting expenses A and B with byte-identical bodies. Under 10's scope (path template) plus a body-only hash, B's submit replays A's response. B is never submitted, yet the client sees success.

**Affected:** AC-04.3, AC-08.5, AC-09.6, NFR-02.

**Recommended contract** (owned by 10 §1.2; others link to it):
- Scope = (tenant, user, operation, key). `request_hash` = SHA-256 of canonical JSON of {operation, path parameters, body}, so the same key on a different resource → `422 IDEMPOTENCY_KEY_REUSED`.
- Retention 24 h. Client retries happen within minutes, so a smaller table is enough.
- Replay header `Idempotent-Replayed: true`. Replay goes only to the same user, **after** re-running authentication, the tenant filter and permission checks. If permissions were revoked, the normal `403/404` applies and nothing is replayed.
- In flight: the second request blocks on the unique index, then replays; past 5 s → `409 IDEMPOTENCY_IN_PROGRESS`. Errors are not stored.
- **A different key for an already-applied business command → normal guards (`409`)** (07's rule). This is safer than silently "returning the existing result", which would hide stale clients. AC-04.3 is still met because no second revision is created.
- Operations: `SUBMIT`, `ML_RETRY`, `ML_REASSESS`, and an optional key on `CREATE_EXPENSE`.

**Where we challenge the reviewer:** do **not** build durable reservations or leases for LLM calls. An explanation request changes no business state. Duplicates are already absorbed by the snapshot-hash cache plus in-process single-flight, and they are harmless once currentness is derived (SG-004). Cost is bounded by the rate limiter. **Remove `Idempotency-Key` from explanation requests** (amend R9). The `EXPLANATION_REQUESTED` audit event is written before the call; a crash leaves a truthful "requested, no outcome" trail. We document that the system guarantees nothing about provider billing for interrupted calls.

**Tests:**
- same key + same payload → replay;
- same key + different payload → 422;
- **same key + different resource → 422**;
- different key on a submitted revision → 409, and no new revision;
- concurrent identical → one effect;
- expired key → treated as new, then rejected by guards;
- permission revoked before replay → 403/404, no replay;
- double-click explanation → at most one provider call per instance, and the second response is the cached result.

---

## SG-007 — Inconsistent insufficient-history ML behaviour

**Verdict:** Already resolved in substance; one residual contradiction. **Severity:** Low.

**Evidence of resolution:**
- 01 §11 R3 states that `INSUFFICIENT_HISTORY` (n_P < `MIN_PEER` = 10) is `UNAVAILABLE` and non-retryable, and that limited-but-sufficient history yields `SUCCEEDED` with a qualifier.
- 08 l.150, l.249-251, l.408, l.499; 10 l.536/544; and 13 l.54 all agree.
- The two statements apply to *different populations*, which is not a conflict: below 10 peers there is no score; from 10 up to 30 peers, or with short employee history, there is a qualified score.

**Residual:** 03 §8.5 (l.562-575) has its own mapping:
- no `INSUFFICIENT_HISTORY` row, so a 422 would map to `FAILED ML_INVALID_INPUT`;
- `404` unknown model maps to `FAILED`, while 08 l.409 says `UNAVAILABLE`;
- l.575 says "missing history is **not** a failure".

**Challenge:** the reviewer suggests defining a "fallback order". We recommend **no fallback**: a baseline score substituted under another model version would muddy AC-08.1/08.6 version semantics. Unavailable stays unavailable, and the reviewer acknowledges it.

**Recommended:** replace the 03 §8.5 table with a link to 08's error table, keeping only the retry/terminal column. 08 is the single owner of ML codes.

**Tests:**
- n_P ∈ {0, 9} → `UNAVAILABLE INSUFFICIENT_HISTORY`, `score=null`, worker attempts = 1 (no retry), retry endpoint → `409 ML_ASSESSMENT_NOT_RETRYABLE`, approval requires `ASSESSMENT_UNAVAILABLE`, UI says "Not scored — insufficient history" (never 0 or low);
- n_P = 10 → `SUCCEEDED` with `LOW_PEER_HISTORY`;
- n_P = 30 with employee history 0 → `SUCCEEDED` with `LOW_EMPLOYEE_HISTORY`.

---

## SG-008 — Historical ML evidence reproducibility on retry

**Verdict:** Partially valid. **Severity:** Low–Medium (reviewer: Medium–High).

**Evidence**
- 08 l.167: "Using `as_of = submitted_at` makes retries, delayed worker processing and explicit reassessments reproduce the same bundle (history rows are immutable)." This is **false as stated**. `submitted_at` is assigned before commit, so a concurrently submitting expense Y with `submitted_at < X.as_of` can commit after X's first bundle build and appear in a later rebuild.
- 08 l.521 relies on the same claim for AC-08.8 fixture selection.

**Where we challenge the reviewer**
- Retry is permitted only from `FAILED/UNAVAILABLE` (10 l.236), so the "original logical assessment" never produced a score.
- The successful attempt persists `features_json` and `evidence_hash` (03 §8.3 step 4), so **AC-08.2 holds**: the score is reproducible from stored features within tolerance.
- AC-08.5 (no duplicate active results) is unaffected.
- What breaks is (a) the documented claim and (b) exact re-derivation of a successful bundle from the database later. The window is milliseconds to seconds, and it does not occur for bulk-seeded AC-08.8 fixtures, which are loaded before scoring.

**Alternatives**

| Option | Pros | Cons |
|---|---|---|
| A. Persist the full bundle per assessment | Exact replay | ~50–150 KB × assessments; duplicates other employees' amounts (data minimization) |
| B. Persist an evidence **manifest** (revision ids + scalar tenant stats + `as_of` + schema version) on the successful assessment | Exact reconstruction from immutable revisions; ~13 KB | New column; reconstruction code path |
| C. Safety lag (`as_of − Δ` with Δ > max tx duration) | No storage | Relies on a clock/timeout invariant; hides rapid repeat submissions, which is one of the anomaly types |
| **D. Correct the contract** | Zero code | No exact DB re-derivation (not required by any AC) |

D means: evidence is fixed at the **first successful** scoring; `features_json` + `evidence_hash` are authoritative. Retries of unsuccessful attempts and explicit reassessments rebuild with the same `as_of` and may include late-committed rows; differences are visible via `evidence_hash`, and a reassessment is a new row.

**Recommended:** **D**. Adopt B only if you want audit-grade re-derivation of the raw bundle; it is a clean, additive change.

**Tests:**
1. Hold Y's submit tx open with `submitted_at < X.as_of`; score X with the stub failing; commit Y; retry → success. Assert that the stored `evidence_hash`/`features_json` equal the bundle the stub actually received, and that the score recomputed from `features_json` matches within tolerance.
2. Reassessment → new row with its own hash; the original row is unchanged (AC-08.6).

---

## Additional findings (cross-document sweep)

### SG-009 — Acknowledgement signal codes differ between 07 and 10 · **High**
- **Evidence:** 07 §6.1 l.199-203 `POLICY_INCOMPLETE`, `ML_ELEVATED`, `ML_NOT_SUCCEEDED`; 10 l.89/l.404 `ASSESSMENT_INCOMPLETE`, `ELEVATED_ML_RISK`, `ASSESSMENT_UNAVAILABLE`.
- **Impact:** `review_decision.required_signals_json` would store one vocabulary while the API validates another, so AC-06.4 cannot be implemented consistently.
- **Fix:** adopt 10's codes in 07 and 11 (R18).
- **Test:** a contract test enumerating the ack-code enum from the OpenAPI schema equals the `AcknowledgementPolicy` enum.

### SG-010 — Evidence summary exposes duplicate/ML status to employees · **Medium–High (security)**
- **Evidence:** 10 l.264 evidence-summary requires `EVIDENCE_READ`, which employees hold per the agent sweep of 05. 09 §3.5.1 says the summary contains "Duplicate check …" and "ML assessment …".
- **Conflict:** R10 and 05 HC7: "employees do not see duplicate matches, ML scores or explanations".
- **Fix:** do not grant `EVIDENCE_READ` to EMPLOYEE; employees already get the policy result via `ASSESSMENT_READ_OWN`. This is smaller than a second redacted DTO.
- **Test:** an employee calling evidence-summary on their own expense → 403; on others' → 404.

### SG-011 — ML retry/reassessment role mismatch · **Medium**
- **Evidence:** 08 l.513-514 and 07 l.310: "REVIEWER or TENANT_ADMIN"; 05 row 23 `ASSESSMENT_RETRY` is REVIEWER only, and 05 l.297 says TENANT_ADMIN has no financial access.
- **Fix:** REVIEWER only (not own expense); amend 07 and 08.
- **Test:** a TENANT_ADMIN-only user → 403/404.

### SG-012 — Expense-journey authorization mismatch · **Medium**
- **Evidence:** 07 §10 l.350-352 and l.381 grant journey reads to REVIEWER and to EMPLOYEE (filtered); 10 l.276 requires `AUDIT_READ_ALL` (auditor only), and 05 row 32 matches 10. No filtered endpoint exists.
- **Fix:** keep 05/10 (auditor-only journey). Employees and reviewers see status history through the expense detail (revisions + decisions), which already exists. Delete the extra 07 §10 rows; adjust 11's `StatusTimeline` to the detail endpoint.
- **Test:** reviewer/employee calling `/audit-events` → 403; auditor reconstructs the journey (AC-11.1).

### SG-013 — Draft DELETE endpoint without transition or audit · **Medium**
- **Evidence:** 10 l.229 `DELETE {t}/expenses/{id}` (never-submitted DRAFT) and 05 row 17, while 07 l.422 says "Draft discard/withdraw … out of scope for MVP". There is no state transition and no audit event (AC-11.3).
- **Fix:** remove the endpoint and permission (not required by any AC).
- **Alternative:** add transition T0 plus `EXPENSE_DRAFT_DISCARDED` (a soft delete, since hard-deleting audit-referenced rows conflicts with append-only history).

### SG-014 — Retry/reassessment edge cases undefined · **Medium**
- **Evidence:**
  - 03 l.567: no active model → `UNAVAILABLE`, `model_version_id NULL`, no task.
  - 08 l.513: retry "sets the same row back to PENDING", but the row has no model to score with, and `CK_ml_assessment_success` (04) requires a model on success.
  - 08 l.514: reassessment is defined only from `SUCCEEDED`.
  - R4's filtered unique (revision, model) where `is_active=1` collides if reassessing to the same model while the active row is `FAILED/UNAVAILABLE`.
- **Fix:**
  - Retry of a null-model row pins the currently ACTIVE model, or returns `409 NO_ACTIVE_MODEL`.
  - Reassessment is allowed only when the active row is terminal (`SUCCEEDED/FAILED/UNAVAILABLE`); it sets `is_active=0` on that row and inserts the new one in one transaction. `PENDING` → `409`.
  - Retry and reassessment are mutually exclusive by that state rule.
- **Tests:** each state × action matrix cell; concurrent retry + reassess → exactly one succeeds.

### SG-015 — Tenant suspension vs asynchronous work undefined · **Low–Medium**
- **Evidence:** 07 T3 requires tenant ACTIVE to submit; the worker (03 §8.3, 08 §6) never checks tenant status; 03 l.451 covers only the request filter.
- **Fix (simplest):** suspension blocks *users* (AC-01.4); system workers complete already-accepted work (ML scoring), and results are visible after reactivation. LLM calls are user-initiated and therefore already blocked. Document this in 03 §8.
- **Test:** suspend with ML `PENDING` → the worker completes, no user can read the result while suspended, and the result is readable after reactivation.

### SG-016 — Monitoring feedback denominators inconsistent · **Low–Medium**
- **Evidence:** 08 l.559-561: `usefulRate = useful/(useful+notUseful)` over all ML feedback, and coverage over "SUCCEEDED active assessments in the period" while feedback is filtered by feedback time, so the numerator is not a subset of the denominator. 10 l.460 scopes the rate to "ELEVATED assessments".
- **Affected:** AC-10.2, AC-10.4.
- **Fix:** 08 owns the definitions; select the assessment set first (`SUCCEEDED` by `completed_at` in the period, by model version), then join feedback, so numerator ⊆ denominator. `usefulRate` is computed for ELEVATED and LOW separately, as 10 shows; 10 only labels.
- **Test:** reconciliation fixture with known counts (AC-10.4).

### SG-017 — Feedback "supersedes" vs unique constraint · **Low**
- **Evidence:** 10 l.256 "a later submission … supersedes the earlier one"; 04 l.745 `UQ_review_feedback (revision_id, signal_type, reviewer_membership_id)` "corrections are out of MVP scope".
- **Fix:** keep 04; 10 returns `409` on a duplicate.

### SG-018 — Contract naming drift (bundle) · **Low**
Mechanical alignment to the owner document:
- `STALE_REVISION` (03 l.820, 07 l.48/251) → `REVISION_NOT_CURRENT` (10).
- Blank reason `400` (07 l.213) → `422 VALIDATION_FAILED` (10 l.132).
- Policy publish codes in 06 l.259-263 (`POLICY_EFFECTIVE_DATE_NOT_AFTER_LATEST`, `…_IN_PAST`, `POLICY_DRAFT_EXISTS`, `POLICY_VERSION_NOT_DRAFT`) must be added to 10 §2 (AC-03.6 "actionable errors").
- 03 l.845 "Changing a tenant's time_zone …" contradicts the immutability in 10 l.166 / B7 → delete the sentence.
- 09 §2 diagram "authZ (REVIEWER / AUDITOR scope)" contradicts 09 §8 "only REVIEWER may request" → REVIEWER.
- 08 §6 poll and backoff values → link to 03 §8.4 (see SG-002).

---

## Coverage of the requested consistency areas

| Area | Result |
|---|---|
| State transitions | 07 state machine matches 04 constraints (verified). Issues: SG-013 (delete), SG-014 (ML state × action). |
| API contracts | SG-006, SG-009, SG-017, SG-018. |
| Authorization | SG-005, SG-010, SG-011, SG-012. Self-review, 404/403 policy and platform-admin isolation are consistent. |
| Transaction boundaries | SG-001, SG-006 (explanations), SG-013. The state + audit + outbox single-tx design (AC-11.3) is sound. |
| Asynchronous processing | SG-002, SG-014, SG-015. |
| Model versioning | One ACTIVE model and historical immutability (AC-08.6) are consistent; SG-014 covers the edge cases. |
| Historical evidence | SG-001 (decision evidence), SG-004 (explanations), SG-008 (ML bundle). Policy snapshots (AC-03.5) are consistent. |
| Duplicate detection vs FR-05 | Consistent (06 §… and R12 match the requirement text). |

## What is deliberately *not* recommended

- No message broker, no MLflow, no durable LLM reservation table, and no shared aggregate version counter. Each fix above stays inside existing tables or removes something.
- No change to the optional K8s/S3 path; none of the findings touches it.

## Limitations of this review

- **SG-002 is not empirically verified.** The local SQL Server image pull failed. The recommended Testcontainers test is the acceptance gate.
- The lock behaviour assumed in SG-001 (a locking read under RCSI reads the latest committed row and blocks the worker's UPDATE) is standard SQL Server behaviour, but it is also gated by its test.
- 12 and 13 were checked only for the items above, not line by line.
