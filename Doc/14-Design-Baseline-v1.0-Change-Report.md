# SpendGuard AI — Design Baseline v1.0 Change Report

**Status:** Design Baseline v1.0 (`1.0`) · 2026-11-25
**Inputs:** [Review findings](../SpendGuard_AI_Architecture_Review_Findings.md) SG-001…SG-008 · [Review response](../SpendGuard_AI_Architecture_Review_Response.md) (adds SG-009…SG-018) · design-owner approval with amendments · binding decisions D1–D18 in [01 §12](01-Architecture-Overview.md).
**Scope rule:** no MVP scope expansion, no new infrastructure, no application code. Product requirements remain authoritative.

---

## 1. Verification performed on this baseline

| Check | Result |
|---|---|
| Mermaid diagrams render (mermaid-cli 11.4.2, all `doc/*.md`) | **50 / 50 pass** |
| Mandatory AC coverage in the traceability matrix ([13](13-Testing-Strategy-and-Traceability.md)) vs requirements | **84 / 84** (79 FR + 5 NFR), no AC missing |
| LLM evaluation suite ([09 §11](09-LLM-Explanation-Design.md)) | 32 cases (E01–E32; ≥ 12 required), including D3 negatives without numbers |
| Retired-name scan across all docs (`isCurrent`, `is_current`, `missingSignals`, `POLICY_INCOMPLETE`, `ML_ELEVATED`, `ML_NOT_SUCCEEDED`, `STALE_REVISION`, `INSUFFICIENT_REFERENCE_DATA`, `/auth/activate`, `Idempotent-Replay`, `factText`, `ROWLOCK`, `X-Internal-Token`, `WORKING`, `PROCESSING`, old retry paths, draft `DELETE`, tenant credential reset) | Only occurrences that **describe the removal** remain |
| Cross-document consistency | Two staged passes: (1) 10 finalised as the wire-contract owner with a name registry; (2) every other doc aligned to it. Lock protocol cross-checked in 03/04/07/08 |
| Line endings | Mixed CRLF/LF normalised to LF in all edited docs (no content effect) |

Not verified (by nature of a design baseline): runtime behaviour, SQL Server lock-hint semantics, LLM output quality. See §4.

---

## 2. Mapping SG-001 … SG-018 → decisions → documents and sections

| SG | Decision (01 §12) | Resolution summary | Documents and sections changed |
|---|---|---|---|
| SG-001 | D1 | Revision lock on the frozen `expense_revision` row for decisions, ML completion, retry, reassess. Fixed lock order: revision → `ml_assessment` → `expense` → inserts. No IO under locks. `evidenceToken` with `409 EVIDENCE_CHANGED`. Immutable `observed_evidence_json`. No aggregate version counter | 01 §6, §7.2, §11, §12 · 02 ADR-025, ADR-010 amendment · 03 §4.7, §7, **§7.1**, §8.3–8.4, §13 · 04 §1, §3.4, §10 · 07 §1.1–1.2, §4, **§4.2**, §6.2, §9.2, §11 · 08 §6.2–6.3 · 10 §1.3, §2, §3.6–3.7, §4.3 · 11 §6.2, §7.4.1–7.4.2 · 12 §5.2a · 13 §1.1, AC-06.3, §5a, §5b |
| SG-002 | D2 | Claim `WITH (UPDLOCK, READPAST, READCOMMITTEDLOCK)`, no `ROWLOCK`, PENDING only. The reaper is the sole lease recovery. Fallback without READPAST. **Verification pending** | 01 §12 · 02 ADR-007 amendment · 03 §8.1, §8.2, §8.4, §18 · 04 §1, §3.5, §11 · 08 §6.2 · 12 §5.2, **§5.2a (required CI gate)** · 13 §1.1, §5a, §5b |
| SG-003 | D3 | Closed finding-type catalogue bound to evidence. Server-rendered fact sentences. Closed catalogue of authorised manual checks. Gate G1–G9 rejects contradictory relationships, wrong outcomes, omissions and unauthorised advice, including statements with no numbers. Residual limits documented | 02 ADR-026, ADR-015/016 amendments · 03 §11 · 04 §9 · **09 §1, §3.5.1, §4.2–4.5, §5.3, §6 (G1–G9, residual limits), §7, §10, §11 (E20–E28)** · 10 §3.8, §4.4 · 11 §7.4.1, §8, §9 · 13 AC-09.2, §5a, §6 |
| SG-004 | D4 | `is_current` removed; currentness derived (latest submitted revision + recomputed snapshot hash); rows insert-only | 01 §6, §7.3 · 02 ADR-027 · 03 §4.8, §7, §11 · 04 §2.3, §3.4 · 07 §1.1, §2, §11 · 09 §2, §8.2 · 10 §3.8, §4.4 (`current`, `stale`, `staleReason`) · 11 §6.2, §7.4.1 · 13 AC-09.5, §5a |
| SG-005 | D5 | Tenant-scoped invitations: `INVITED` membership, uniform token response, no account write at invite. Redemption modes `NEW_ACCOUNT` / `EXISTING_ACCOUNT` (authenticated + consent). Token lifecycle: hashed, single use, 72 h, reissue/revoke, fragment/POST only, 5-failure lock. Tenant-admin credential reset removed; platform reset invalidates all sessions and tokens. Trusted-delivery limitation documented | 01 §6 · 02 ADR-028 · 03 §2.1, §4.3 · 04 §2.1, §3.2 (`membership_invitation`, `platform_reset_token`) · **05 §3.3, §3.7 (3.7.1–3.7.6), §3.8, §6.3, §9, §15, §16, §17** · 07 §9.2 · 10 §2.1, §3.1–3.3, §4.6 · 11 §2, §3, §7.2, §7.7 · 12 §2.6 · 13 AC-02.5, §5a |
| SG-006 | D6 | Single idempotency contract owned by 10 §1.2. Scope (tenant, user, operation, key); resource bound into the hash; 24 h; checks re-run before replay; a different key gets the normal 409 guards. No key on explanation requests; duplicate provider calls and billing documented | 01 §11 (R9 superseded) · 02 ADR-010, ADR-027 (durable LLM reservation rejected) · 03 §7, §11, §12, §16 · 04 §3.5, §8.3 · 07 §3 · 09 §2, §8.1, §8.3 · **10 §1.2**, §3.8, B3, B6 · 11 §7.4.1 · 12 §8.6 · 13 AC-04.3, §5a |
| SG-007 | D7 | 08 is the single owner of ML codes and status mapping; 03 links to it; no fallback model | 03 §8.5 (table replaced by a link), §10 · **08 §5.3.1** · 13 §5a |
| SG-008 | D8 | Option D. The successful inference's features, model version, schema version, evidence hash and attempts are authoritative. The false reproducibility claim is corrected. Raw history is not guaranteed reconstructible. No manifest | 03 §8.3, §8.6, §9 · 04 §3.4 · **08 §3.2, §6.4, §6.5**, §9 · 13 §5a (late-commit test) |
| SG-009 | D9 | Ack codes owned by 10: `POLICY_VIOLATION`, `ASSESSMENT_INCOMPLETE`, `POSSIBLE_DUPLICATE`, `ELEVATED_ML_RISK`, `ASSESSMENT_UNAVAILABLE` | 06 §14 · 07 §6.1, §6.2, §9.2 · 10 §2, §2.1 · 11 §7.4.2 · 13 §5a (enum contract test) |
| SG-010 | D10 | `EVIDENCE_READ` not granted to EMPLOYEE | 02 ADR-016 · 05 §6.2 HC7, §6.3 row 31, §16 · 09 §8.1 · 10 §3.8 · 11 §7.4.1 · 13 §5a |
| SG-011 | D11 | ML retry and reassess are REVIEWER only, never on own expense | 03 §4.6, §8.6 · 05 §6.3 row 23 · 07 §1.3, §5, §12 · 08 §6.3 · 10 §3.6 · 13 §5a |
| SG-012 | D12 | Workflow history (`GET …/history`) for owner employee and reviewer; full journey AUDITOR only; administrative audit for TENANT_ADMIN | 05 §6.3 rows 28a/28b/32/33, §15, §16 · 07 §10, §10.1, §11 · 09 §8.1 · 10 §3.5, §3.9, §4.6 · 11 §3, §7.3, §7.5 · 13 §5a |
| SG-013 | D13 | Draft deletion removed | 04 §8.3 · 05 §6.3 row 17 · 07 §1.2, §15 · 10 §3.5 · 11 §7.3 · 13 (tests removed) |
| SG-014 | D14 | One active ML assessment per revision. Full retry/reassess state × action matrix. Null-model retry pins the ACTIVE model. Reassess targets ACTIVE or a verified REGISTERED version and supersedes atomically. All under the D1 lock | 01 §6, §11 (R4 superseded) · 02 ADR-029 · 03 §7.1, **§8.6** · 04 §2.3, §3.4 · **07 §12, §12.1** · 08 §6.3, §6.3.1 · 10 §2.1, §3.6 · 11 §6.4 · 13 AC-08.5, AC-08.6, §5a |
| SG-015 | D15 | Suspension blocks users only; accepted ML work completes. An in-flight LLM result is re-checked in its final transaction, then discarded as `UNAVAILABLE ACCESS_REVOKED_DURING_GENERATION` with the normal 403/404 | 02 ADR-007/015 amendments · 03 §6.1, §8.3, §11 · 04 §3.4 · 05 §11, §15, §16 · 07 **§13**, §9.2 · 08 §6.2 · 09 §2, §6.2, §8.3 (E30) · 10 §3.8 · 11 §7.4.1, §9 · 12 §8.6 · 13 §5a |
| SG-016 | D16 | Cohort = SUCCEEDED by `completed_at` per model version, superseded included. `feedbackAsOf` cutoff. Coverage counts distinct assessments; usefulness counts feedback records per risk level; INCONCLUSIVE separate; a zero denominator gives `null` + `UNAVAILABLE`; disclaimer | 04 §3.4, §10 · **08 §7.1, §7.1.1, §7.2, §7.3** · 10 §3.10, §4.5 · 11 §7.6, §9 · 13 §5a |
| SG-017 | D17 | Feedback immutable; identity = (assessment, reviewer) via filtered unique indexes; `409 FEEDBACK_ALREADY_RECORDED` | 04 §3.4, §4 · 07 §8 · 08 §7.2 · 10 §2.1, §3.7 · 13 §5a |
| SG-018 | D18 | `REVISION_NOT_CURRENT`; blank reason gives `422 VALIDATION_FAILED`; policy publish codes in 10 with 06 as semantic owner; tenant time zone immutable; explanation request REVIEWER only; ML timings owned by 03 | 03 §4.8, §8.4, §13, §15 · 06 §8 · 07 §1.1, §1.2, §4, §7 · 09 §2 (diagram fixed) · 10 §1.3, §2.1, §3.2, §3.4, B12 · 11 §7.4.1–7.4.2 · 13 §5a |
| Ownership | 12.1 | Single-owner rule; the error catalogue names each code's semantic owner; restated rules replaced by links | 01 §12.1 · 02 ADR-030 · 03 §3, §8.5, §14 · 10 §2 (owner column) |

Each document also carries its own detailed `## Change log 1.0-rc1` section.

---

## 3. Owner decisions taken during consolidation

These are within the approved decisions and are recorded in the owning docs:

| Topic | Decision | Recorded in |
|---|---|---|
| Platform-admin onboarding | No tenant membership, so a one-time credential-setup token is redeemed at `/auth/credential-reset/redeem`. Same token properties as invitations | 05 A13, 10 B11 |
| `POLICY_VERSION_OVERLAP` | Kept: the outcome of the concurrent-publish race on the unique `(policy_id, effective_from)` constraint | 10 B12, 06 §8 |
| Raw `WITHHELD` LLM output | AUDITOR only (`EXPLANATION_RAW_READ`); `EXPLANATION_READ` for REVIEWER and AUDITOR; requests REVIEWER only, never own expense | 05 A16, 10 B16 |
| `membership.user_id` | Nullable while `INVITED` (D5: no account linked at invite); filtered unique index | 04 §3.2 |
| Audit catalogue additions | `ML_REASSESS_REQUESTED`, `EXPLANATION_REQUESTED`, `PLATFORM_BOOTSTRAPPED`, `LOGIN_THROTTLED`, invitation events | 07 §9.2 |
| Prompt version | `expl-v2` (D3 output contract) with `templateVersion` for fact templates | 09 §4.1, 04 `explanation.template_version` |

---

## 4. Design resolution vs implementation verification

| SG | Design status | Implementation verification required |
|---|---|---|
| SG-001 | Resolved (D1) | **VERIFIED 2026-11-26** (`RevisionLockIT`, 4 tests incl. both 200-iteration no-deadlock runs, RCSI asserted ON; evidence `Doc/evidence/ci-local/backend-integrationTest.log`, `Doc/evidence/backend/p2-concurrency.md`): lock semantics under RCSI, worker blocked during a decision, `EVIDENCE_CHANGED`, ML completion after the decision, 200-iteration reassess-vs-approve and retry-vs-approve runs |
| SG-002 | Resolved (D2) | **VERIFIED 2026-11-26** (`OutboxClaimIT`, 7 tests, 1,000-iteration disjoint-claim run on SQL Server 2022 CU28 with RCSI ON; the production hints work, no fallback; evidence `Doc/evidence/backend/sg002.md`, `Doc/evidence/ci-local/backend-gate.log`) |
| SG-003 | Resolved (D3) | **VERIFIED 2026-11-26** for the deterministic provider: `OutputValidatorTest` plus E01–E32 (`Doc/evidence/ci-local/llm-eval-report.md`). Live-provider evidence is NOT produced and live integration is NOT claimed (BLOCKED: no `ANTHROPIC_API_KEY`) |
| SG-004 … SG-018 | Resolved | Regression tests planned in 13 §5a; no open design question |

---

## 5. Remaining open items (none block implementation)

| Item | Nature | Owner doc |
|---|---|---|
| UUIDv7 vs SQL Server GUID ordering (index fragmentation) | Implementation detail of `IdGenerator` | 03 §18, 04 §11 |
| Synthetic generator parameters (rates, medians, σ) | Reconciled after the first generated manifest | 08 O-8 |
| In-memory rate limits and single-flight | Assume a single Core API instance; multi-instance needs DB-backed limits | 03, 09 O-3 |
| Free-text LLM residual semantic risk | Accepted and documented (D3) | 09 §6.3, O-4 |
| Admin self-redemption inference; email squatting in the local demo | Accepted trusted-delivery limitation | 05 A11, A12 |
| CSP `'unsafe-inline'` for MUI styles; no pepper; no MFA | Accepted MVP hardening gaps | 05 P1–P4 |
| Live Claude model id and temperature acceptance | Verified at the live demonstration | 09 O-7 |
| Explanation endpoint synchronous (35 s deadline) | Can become asynchronous later without contract change to storage or gate | 09 O-2 |

**Contradictions remaining:** none known after the two consistency passes and the retired-name scan.

---

## 6. Baseline acceptance checklist

- [x] D1–D18 applied; ownership rule adopted (01 §12)
- [x] All docs at `1.0 (Design Baseline)` with change logs
- [x] 84/84 mandatory ACs traced; regression tests for SG-001…SG-018 planned
- [x] 50/50 Mermaid diagrams render
- [x] No new infrastructure; MVP scope unchanged (draft delete and tenant credential reset removed)
- [x] Owner sign-off done: promoted `1.0-rc1` → `1.0` with corrections C1–C3 (section 7)
- [x] Implementation verification gates (SG-002 claim SQL, SG-001 lock tests, C1 concurrent bootstrap, C3 emitted-prompt test E32) — **VERIFIED 2026-11-26** (section 4, section 7; `Doc/16-Acceptance-Report.md`)

---

## 7. Baseline 1.0 corrections

Three approved design corrections applied to the owning documents when promoting `1.0-rc1` to `1.0`. No scope, infrastructure or code change.

| ID | Correction | Owner and changed sections | Verification status |
|---|---|---|---|
| C1 | Platform bootstrap serialized: inside the transaction `sp_getapplock` (`spendguard:platform-bootstrap`, Exclusive, Transaction, 10 s; result < 0 gives 503 `BOOTSTRAP_BUSY`, nothing written), then `COUNT(*) ... WITH (READCOMMITTEDLOCK)` admin check (> 0 gives 404), else create user plus `PLATFORM_BOOTSTRAPPED` audit. A transaction alone is insufficient under RCSI | **05 §3.8**, T19, SEC-AUTH-12 · 04 §1 · **10** error catalogue (`BOOTSTRAP_BUSY`) and bootstrap endpoint · 13 §5a C1, §5b | **VERIFIED 2026-11-26** (`BootstrapConcurrencyIT#twentyConcurrentRequests_rcsiOn_exactlyOneAdminIsCreated_repeated10Times`, `BootstrapApiIT#twentyConcurrentBootstrapsCreateExactlyOneAdminAndOneAuditEvent`; evidence `Doc/evidence/ci-local/backend-integrationTest.log`): 20 concurrent requests, RCSI ON, exactly one 201, one admin row, one audit event |
| C2 | One timing table (LLM attempt 12 s, 2 attempts, budget 28 s, explanation deadline 35 s, gateway 75 s / 75 s / 5 s, SPA 90 s explanation and 30 s default, ML connect 2 s / read 10 s, lease 60 s, DB query 10 s); conflicting values (20 s, 30 s, 15 s, 3 attempts, 5 s read) removed | **03 §16.1** (also §8.4, §10, §11, §16) · 09 §2, §7 (provider table), O-2 · 10 §1 · 11 §6.1a · 12 §5 (nginx, variables) | Design only; checked by startup validation of the ordering rule |
| C3 | Explicit escaping for every untrusted field before wrapping: remove C0/C1 controls except newline and tab, NFKC, `&` then `<` then `>` escaped, truncate after escaping without splitting an entity. Eval case E32 (32 cases) | **09 §3.4**, §7, §11.2 (E32), O-8 · 13 §5a C3, §6 · 14 | **VERIFIED 2026-11-26** (`LlmEvalSuite` E32 emitted-prompt delimiter escaping plus `SnapshotAndRenderTest#untrustedTextIsNormalizedEscapedAndTruncatedAfterEscaping`; evidence `Doc/evidence/ci-local/llm-eval-report.md`; fake provider only, no live claim) |

Runtime verification status after implementation (2026-11-26): SG-001 lock tests, SG-002 claim SQL, C1 concurrent bootstrap and C3 emitted-prompt test are **VERIFIED**, each by the named test class (see the rows above and `Doc/16-Acceptance-Report.md`). At promotion to 1.0 they were pending.
