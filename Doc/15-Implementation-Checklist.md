# SpendGuard AI — Implementation Checklist

**Baseline:** Design Baseline 1.0 (docs 00–14). Requirements are authoritative. This checklist tracks execution; evidence lives in `Doc/evidence/` and CI artifacts.
Status legend: ☐ todo · ◐ in progress · ☑ done (verified by the named check)

| # | Phase / item | Acceptance criteria | Verifying check | Status (2026-11-26) |
|---|---|---|---|---|
| **P1** | **Foundation** | | | |
| 1.1 | Monorepo layout (`backend/`, `frontend/`, `ml/`, `deploy/`, `e2e/`, `scripts/`, `Doc/`), dependency locks (Gradle wrapper + version catalog, `package-lock.json`, `uv.lock`/pinned requirements) | AC-N04 | clean build | ☑ Gradle wrapper/catalog, `package-lock.json`, pinned ml requirements |
| 1.2 | Flyway migrations for the full 04 schema, logins/roles, DENY on audit, RCSI ON | AC-11.2, AC-11.3 | `MigrationIT` | ☑ `MigrationIT` (12 tests) |
| 1.3 | Docker Compose (gateway, core-api, ml-service, sqlserver, db-init), healthchecks, volumes, profiles | AC-N04 | `compose up` smoke | ☑ compose up/seed/restart exercised by the e2e run (sc15) |
| 1.4 | CI workflow skeleton (backend, frontend, ml, db-integration, llm-eval, e2e, images, scans) | AC-N04 | GitHub Actions YAML lint | ◐ workflows pass `actionlint` and every job was run locally (`Doc/evidence/ci-local/`); a GitHub run is **BLOCKED** (no remote) |
| **P2** | **SQL Server concurrency proofs** (real SQL Server 2022, RCSI asserted) | | | |
| 2.1 | Outbox claim SQL (D2), concurrent claims, reaper, lease expiry, stale-worker fencing | AC-08.4, AC-08.5, AC-N02 | `OutboxClaimIT` | ☑ `OutboxClaimIT` (7) |
| 2.2 | Revision lock protocol (D1), evidenceToken, worker blocked during decision, 200-iteration deadlock exercise | AC-06.3, AC-06.4, AC-N02 | `RevisionLockIT` | ☑ `RevisionLockIT` (4) |
| 2.3 | Bootstrap applock (C1), duplicate-detection applock (R12), policy publish race | AC-01.1, AC-05.2, AC-03.4 | `BootstrapConcurrencyIT`, `DuplicateApplockIT` | ☑ `BootstrapConcurrencyIT`, `DuplicateApplockIT`, `PolicyAdminIT#concurrentPublish...` |
| **P3** | **Identity, tenancy, security, audit** | | | |
| 3.1 | Accounts (Argon2id), sessions (Spring Session JDBC), CSRF, login throttling, bootstrap | AC-02.2, AC-N01 | `AuthIT`, `CsrfIT` | ☑ `AuthSessionIT` (11), `BootstrapApiIT` |
| 3.2 | Tenants lifecycle, TenantAccessFilter, 404/403 policy, suspension | AC-01.1–01.6 | `TenantIsolationIT` | ☑ `TenantIsolationIT`, `PlatformIT` |
| 3.3 | Org units, invitations (D5), roles, deactivation, last-admin rule, platform reset | AC-02.1, 02.3–02.6 | `InvitationIT`, `MembershipIT` | ☑ `InvitationIT`, `MembershipAdminIT` |
| 3.4 | Atomic audit + independent DENIED/FAILURE audit, fault injection | AC-11.2–11.5 | `AuditAtomicityIT` | ☑ `AuditAtomicityIT`, `AuditIT` |
| **P4** | **Deterministic workflow** | | | |
| 4.1 | Categories, policies, versions, rules, publish validation (06) | AC-03.1–03.8 | `PolicyEvaluatorTest`, `PolicyPublishIT` | ☑ `PolicyEvaluatorTest`, `PolicyAdminIT`, `PolicyAssessmentIT` |
| 4.2 | Expenses, drafts, revisions, submit (idempotent), validation, filters | AC-04.1–04.6 | `SubmissionIT`, `IdempotencyIT` | ☑ `ExpenseWorkflowIT` |
| 4.3 | Policy assessment snapshot, duplicate detection | AC-05.1–05.5 | `DuplicateDetectorIT` | ☑ `DuplicateIT`, `PolicyAssessmentIT` |
| 4.4 | Review queue, decisions, acknowledgements, clarification/resubmission, history read models | AC-06.1–06.7, AC-11.1 | `ReviewDecisionIT` | ☑ `ReviewIT`, `AuditAtomicityIT` |
| 4.5 | Frontend: auth, tenant switch, admin, policy editor, employee, reviewer, decision dialog, history | AC-12.1–12.5 | Vitest + Playwright | ☑ Vitest 83 tests + Playwright 18 specs |
| **P5** | **ML** | | | |
| 5.1 | Synthetic generator (seeded, manifest, ≥10k rows, ≥3 tenants) | AC-07.1, 07.2, 07.8 | `test_datagen.py` | ☑ `test_datagen.py` |
| 5.2 | `spendguard_features` (point-in-time), parity tests | AC-07.4, 08.2 | `test_features.py`, `test_parity.py` | ☑ `test_features.py`, `test_parity.py` |
| 5.3 | Baseline + Isolation Forest + HGB; temporal split; threshold; report | AC-07.3–07.6 | `train`/`evaluate` CLI, report | ☑ `test_training.py`; `Doc/evidence/ml/report.md` |
| 5.4 | Artifact + metadata + SHA-256, registry, activation | AC-07.7, 08.6 | `test_artifact.py`, `ModelRegistryIT` | ☑ `test_artifact.py`, `ModelRegistryIT` |
| 5.5 | FastAPI service, error mapping (08 §5.3.1) | AC-08.1–08.3 | `test_service.py` | ☑ `test_service.py` |
| 5.6 | Outbox worker, retry/reassess matrix (D14), suspension (D15) | AC-08.4–08.8 | `MlOrchestrationIT` | ☑ `MlOrchestrationIT`, `MlRetryReassessIT` |
| **P6** | **Explanations** | | | |
| 6.1 | Deterministic evidence summary | AC-09.4, 09.6 | `EvidenceSummaryTest` | ☑ `SnapshotAndRenderTest`, `ExplanationIT` |
| 6.2 | Snapshot, escaping (C3), prompt, fake/claude/disabled providers, gate G1–G9, rendering, derived currentness, caching | AC-09.1–09.9 | `ExplanationGateTest`, eval suite E01–E32 | ☑ `OutputValidatorTest`, eval suite E01-E32 (fake provider; live Claude **BLOCKED**, no API key) |
| **P7** | **Monitoring, feedback, auditor, a11y, acceptance** | | | |
| 7.1 | Feedback (D17), monitoring (D16), drift, shift injection | AC-10.1–10.6, 06.7 | `MonitoringReconciliationIT` | ☑ `MonitoringIT`, `ReviewIT` |
| 7.2 | Auditor journey, admin audit | AC-11.1, 11.4, 12.4 | `AuditJourneyIT` | ☑ `AuditIT`, e2e sc01 |
| 7.3 | E2E demo scenarios (14) through gateway/UI, restarts, AI failures, keyboard/axe | AC-12.x, §7 | Playwright | ☑ 18/18 (`Doc/evidence/e2e/`) |
| 7.4 | Benchmark ≥1,000 expenses (k6) | AC-N03 | `Doc/evidence/benchmark/` | ☑ report written; B4a and the full-run B4b targets **MISSED** (reported as missed) |
| 7.5 | README, traceability evidence, final acceptance report | AC-N04, AC-N05 | `Doc/16-Acceptance-Report.md` | ◐ `Doc/16-Acceptance-Report.md`; AC-N04 and AC-N05 **BLOCKED** (no remote) |
