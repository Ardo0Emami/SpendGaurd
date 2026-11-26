# SpendGuard AI - Acceptance Report

Date: 2026-11-26. Branch `impl/mvp`. Scope: requirements section 9 (final acceptance gate) and the 84 mandatory acceptance criteria (AC-01.1 ... AC-12.5, AC-N01 ... AC-N05).
Everything below is backed by a run that happened on this machine (Windows 11, Docker Desktop, 20 logical CPUs, 16 GB). Nothing ran on GitHub: this repository has **no git remote**.

## 1. Result

| Status | Count | AC ids |
|---|---|---|
| PASS | 82 | all others |
| FAIL | 0 | none |
| BLOCKED | 2 | AC-N04, AC-N05 |

BLOCKED means the criterion depends on something that cannot exist on this machine (a git remote and a GitHub Actions run); the exact blocker and the smallest external action are in the table. "PASS" means the criterion is demonstrated by the named executed test(s) or report; where a planned check in Doc/13 was not written, the row says so. Doc/13 section 5 lists the test names that were *planned*; the names below are the ones that exist and ran, and this document supersedes the planned names.

## 2. Test and verification runs (this machine, 2026-11-26)

| Suite | Command | Result | Evidence |
|---|---|---|---|
| Backend unit, Modulith, ArchUnit | `./gradlew clean build` | 58 tests, 0 skipped, 0 failed | `Doc/evidence/ci-local/backend-build.log`, `junit-summary.md` |
| Backend integration (Testcontainers SQL Server 2022, RCSI ON) | `./gradlew integrationTest --rerun-tasks` | 204 tests, 0 skipped, 0 failed; gate script `scripts/assert_gate_reports.py` OK | `backend-integrationTest.log`, `backend-gate.log` |
| LLM evaluation E01-E32, fake provider | `./gradlew llmEval` | 32 executed, 0 failed, 4 marked skipped (the 4 integration-level cases E15, E18, E30, E31 run in `ExplanationEvalIT`, which passed) | `llm-eval-report.md`, `backend-llmEval.log` |
| ML | `ruff check .`, `pytest` | 69 passed, 0 skipped, 0 failed | `ml.log`, `ml-pytest.xml` |
| Frontend | `npm ci`, `lint`, `typecheck`, `test`, `build`, `audit --omit=dev --audit-level=high` | Vitest 83 passed (11 files); lint, typecheck, build exit 0; audit: 0 vulnerabilities | `frontend.log` |
| End to end (Playwright, chromium, through the gateway) | `npx playwright test` | 18/18 passed, 0 failed, 0 skipped (run 2026-11-26T23:09:56.659Z) | `Doc/evidence/e2e/summary.md`, `junit.xml`, `screenshots/` |
| Secret scan | gitleaks 8.21.2 over the full git history | no leaks (7 reviewed false positives in test constants were allow-listed in `.gitleaks.toml`) | `gitleaks.log` |
| Image scan | Trivy 0.58.1, CRITICAL/HIGH, fix available | core-api, gateway, ml-service: 0 findings after fixes (see section 6) | `trivy-image-*.txt`, `trivy-fs.txt` |
| Workflow lint | actionlint 1.7.4 | exit 0, no findings | `actionlint.txt` |
| Benchmark | k6 0.54.0 | section 5 | `Doc/evidence/benchmark/report.md` |

Local CI-equivalent summary and per-job results: `Doc/evidence/ci-local/README.md`.

## 3. Acceptance criteria

IT = backend `integrationTest` class, UT = backend unit test class, FE = Vitest file, ML = pytest file, E2E = Playwright spec (`e2e/tests/`), LLM-EVAL = case id in `llm-eval-report.md`.

| AC | Status | Evidence (executed tests / reports) |
|---|---|---|
| AC-01.1 | PASS | IT PlatformIT (createTenant..., duplicateSlugAndInvalidInputsAreRejected, lifecycleIsAuditedAnd...), TenantIsolationIT#suspendedTenantBlocksExistingSessions...; E2E sc00-setup |
| AC-01.2 | PASS | IT TenantIsolationIT#crossTenantIdManipulationIs404AcrossGetUpdateListAndSearch, #nonMemberNonexistentAndMalformedTenantAreIndistinguishable404, #foreignOrBodyTenantIdsAreRejected; MigrationIT#compositeTenantForeignKeysRejectCrossTenantReferences; E2E sc10-tenant-isolation |
| AC-01.3 | PASS | IT TenantIsolationIT#nonMemberNonexistentAndMalformedTenantAreIndistinguishable404, #deactivatedMembershipIsBlocked..., #foreignOrBodyTenantIdsAreRejected |
| AC-01.4 | PASS | IT TenantIsolationIT#suspendedTenantBlocksExistingSessionsWhileOthersWorkAndReactivationRestores; MlOrchestrationIT#suspendedTenantWorkStillCompletes; E2E sc10 (suspension blocks sessions) |
| AC-01.5 | PASS | IT TenantIsolationIT#suspendedTenantBlocksExistingSessionsWhileOthersWorkAndReactivationRestores (access restored); E2E sc10. Data-checksum comparison is not asserted |
| AC-01.6 | PASS | IT PlatformIT#lifecycleIsAuditedAndCurrencyZoneAndSlugAreImmutable; AuditIT |
| AC-02.1 | PASS | IT MembershipAdminIT#orgUnitsFormATreeWithUniqueNames..., InvitationIT#newAccountRedemption...; E2E sc00-setup; FE InvitationAcceptPage.test.tsx |
| AC-02.2 | PASS | IT AuthSessionIT#unauthenticatedRequestsAreRejectedWithProblemJson, AppSmokeIT#unauthenticatedBusinessRequestGetsProblemJson...; TenantIsolationIT#verticalEscalationIsDenied403; UT PermissionMatrixTest |
| AC-02.3 | PASS | IT TenantIsolationIT#verticalEscalationIsDenied403, ExpenseWorkflowIT#ac041_createdDraftHasRevisionOneAndIsPrivateToTheOwner, ReviewIT#reviewQueueFiltersAndRoleVisibility, ExplanationIT#accessControlMatrix |
| AC-02.4 | PASS | IT ReviewIT#selfReviewIsForbiddenEverywhereEvenWithBothRoles, MigrationIT#selfReviewIsRejectedByTheDatabaseToo, MlRetryReassessIT#permissionsSelfReviewAndIdempotencyKeyRules; UT PermissionMatrixTest |
| AC-02.5 | PASS | IT TenantIsolationIT#deactivatedMembershipIsBlocked..., #roleRemovalIsEffectiveOnTheNextRequest; AuthSessionIT#disabledAccountIsCutOffAtOnce...; InvitationIT |
| AC-02.6 | PASS | IT MembershipAdminIT#everyPrivilegeChangeIsAuditedWithActorTargetAndBeforeAfter, #grantingBeyondOwnScopeIsBlockedAndAuditedAsDenied |
| AC-03.1 | PASS | IT PolicyAdminIT#publishValidationCodesAndImmutability, #visibilityAndPermissionsByRole; PolicyAssessmentIT#ac031_hotelLimit350_boundaryAndViolationWithExactExcess; E2E sc00-setup |
| AC-03.2 | PASS | UT PolicyEvaluatorTest#boundaryEqualIsWithinAndOneCentOverIsAViolation, MoneyTest#boundaryAmountsAreExact; IT PolicyAssessmentIT#ac031...; E2E sc02-boundary |
| AC-03.3 | PASS | UT PolicyEvaluatorTest#unitScopeCoversDescendants..., #overlappingRulesAllAppearAndTheStrictestDecides; IT PolicyAssessmentIT#ac032_ruleScope..., #ac033_overlappingRulesAllEvaluatedAndStored |
| AC-03.4 | PASS | UT PolicyEvaluatorTest#versionSelectionUsesTheGreatestEffectiveDate...; IT PolicyAssessmentIT#ac034 (2 tests), PolicyAdminIT#concurrentPublishOfTheSameDraftHasExactlyOneWinner; E2E sc06-policy-versioning |
| AC-03.5 | PASS | IT MigrationIT#policyVersionPublishRulesAndImmutability, #frozenRevisionTerminalExpenseAndAssessmentsAreImmutable; PolicyAssessmentIT#ac034_futureVersion...; E2E sc06 |
| AC-03.6 | PASS | IT PolicyAdminIT#ac036_invalidRulesAreAllReportedTogetherAndNothingIsSaved; UT ProblemDetailsAdviceTest#validationFailureIs422WithFieldErrors |
| AC-03.7 | PASS | UT PolicyEvaluatorTest#noVersionAndNoRuleAreNotEvaluatedWithAReason, #currencyMismatchIsRecordedNeverConverted; IT PolicyAssessmentIT#ac037_notEvaluatedNeverCompliant...; E2E sc07 |
| AC-03.8 | PASS | IT PolicyAdminIT#visibilityAndPermissionsByRole, #categoriesCreateUpdateAndPermissions, #publishValidationCodesAndImmutability (audit assertions); AuditIT |
| AC-04.1 | PASS | IT ExpenseWorkflowIT#ac041_createdDraftHasRevisionOneAndIsPrivateToTheOwner, #draftEditsRequireTheCurrentVersionAndListFiltersWork; E2E sc01-ordinary-expense |
| AC-04.2 | PASS | IT ExpenseWorkflowIT#ac042_invalidInputsAreRejectedWithFieldErrors, #ac042_submitValidationFailureIsAtomicNothingPersisted; UT MoneyTest |
| AC-04.3 | PASS | IT ExpenseWorkflowIT#ac043_replayIsReauthorized..., #ac043_idempotentRetrySameKeyReplays..., #ac043_optionalIdempotencyOnCreate...; MlRetryReassessIT#idempotentReplayAndKeyReuse; FE SubmitDialog.test.tsx |
| AC-04.4 | PASS | IT ExpenseWorkflowIT#ac044_ac045_submittedAndFinalizedExpensesCannotBeEditedOrSubmittedAgain, ReviewIT#ac065_clarificationAndResubmission...; E2E sc08-clarification |
| AC-04.5 | PASS | IT ExpenseWorkflowIT#ac044_ac045_submittedAndFinalizedExpensesCannotBeEditedOrSubmittedAgain |
| AC-04.6 | PASS | IT ExpenseWorkflowIT#draftEditsRequireTheCurrentVersionAndListFiltersWork; FE pages.test.tsx (employee expense list and empty state); E2E sc01 |
| AC-05.1 | PASS | IT PolicyAssessmentIT (ac031-ac037), DuplicateIT#ac051..., AuditAtomicityIT#ac113_submitFault...; the evaluator fault-injection (explicit assessment-failure status) test planned in Doc/13 is not present |
| AC-05.2 | PASS | IT DuplicateIT#ac051_secondIdenticalSubmissionIsFlagged..., #ac052_ac053_otherEmployeesAndOtherTenantsNeverMatch,#ac052_ownRevisionsAreExcluded...; E2E sc04-possible-duplicate |
| AC-05.3 | PASS | IT DuplicateIT#ac052_ac053_otherEmployeesAndOtherTenantsNeverMatch, DuplicateIT#merchantNormalizationIgnoresCaseWhitespaceAndFullWidth; UT MerchantNormalizerTest; E2E sc10 |
| AC-05.4 | PASS | IT DuplicateIT#ac051_..._andItCoexists, PolicyAssessmentIT; E2E sc04, sc05-independent-ml-risk |
| AC-05.5 | PASS | IT MigrationIT#frozenRevisionTerminalExpenseAndAssessmentsAreImmutable; UT PolicyEvaluatorTest#identicalInputReproducesBothHashesRegardlessOfRuleListOrder |
| AC-06.1 | PASS | IT ReviewIT#reviewQueueFiltersAndRoleVisibility, #ac061_validTransitionsApproveRejectAndClarify; FE pages.test.tsx (five evidence regions), SignalPanels.test.tsx; E2E sc01, sc03 |
| AC-06.2 | PASS | IT ReviewIT#ac061_validTransitions..., #ac062_invalidTransitionsAndGuards |
| AC-06.3 | PASS | IT ReviewIT#ac063_competingDecisionsExactlyOneWins, RevisionLockIT (4 tests, 200 iterations x2); FE DecisionDialog.test.tsx (STALE_VERSION); E2E sc09-competing-decisions |
| AC-06.4 | PASS | IT ReviewIT#ac064_acknowledgementsAreRequiredToApprove; FE DecisionDialog.test.tsx, logic.test.ts; E2E sc03-policy-violation |
| AC-06.5 | PASS | IT ReviewIT#ac065_clarificationAndResubmissionCreateANewRevisionWithHistory; E2E sc08-clarification |
| AC-06.6 | PASS | E2E sc11-ml-unavailable, sc12-llm-unavailable; IT ExplanationDisabledIT, MlOrchestrationIT#serverErrorFailsAfterMaxAttempts, #timeoutRetriesThenUnavailableNeverAScore |
| AC-06.7 | PASS | IT ReviewIT#ac067_feedbackIsImmutableSeparateFromTheDecision...; E2E sc14-monitoring-feedback |
| AC-07.1 | PASS | ML test_datagen.py::test_generates_at_least_10000_records_3_tenants_4_categories, ::test_class_balance_documented_and_anomaly_types_mixed; ml/README.md commands; Doc/evidence/ml/dataset_manifest.json |
| AC-07.2 | PASS | ML test_datagen.py::test_same_seed_byte_identical_and_different_seed_differs |
| AC-07.3 | PASS | ML test_training.py::test_run_manifest_records_dataset_split_features_config_seed_dependencies; Doc/evidence/ml/run_manifest.json; documented commands in ml/README.md. A separate manual re-run procedure document was not written |
| AC-07.4 | PASS | ML test_training.py::test_temporal_70_15_15_no_overlap_ordered, ::test_test_split_frozen_until_selection_written, ::test_selection_made_on_validation_only; test_features.py::test_historical_aggregates_exclude_current_record_and_future, ::test_no_label_columns_in_inference_features |
| AC-07.5 | PASS | ML test_training.py::test_report_contains_required_metrics_for_baseline_and_model; Doc/evidence/ml/report.md, report.json |
| AC-07.6 | PASS | ML test_training.py::test_leakage_checks_near_prevalence; Doc/evidence/ml/report.md (recall by anomaly type; section 9 Error analysis; limitations) |
| AC-07.7 | PASS | ML test_artifact.py::test_metadata_and_sha256_written, ::test_service_rejects_missing_incompatible_or_hash_mismatch_artifact; IT ModelRegistryIT#failedVerificationChangesNothing, RealMlServiceIT |
| AC-07.8 | PASS | ML test_training.py::test_all_reports_labelled_synthetic; Doc/evidence/ml/report.md; ml/README.md header |
| AC-08.1 | PASS | IT RealMlServiceIT#realScoringEndToEndAndEvidenceHashParity, MlOrchestrationIT#successIsRecordedWithAttemptTaskAndAudit; ML test_service.py::test_score_returns_required_fields; E2E sc05-independent-ml-risk |
| AC-08.2 | PASS | ML test_parity.py (3 tests: vectors identical, scores reproducible, stable across restart); IT RealMlServiceIT#...EvidenceHashParity |
| AC-08.3 | PASS | ML test_service.py::test_missing_history_qualified_result, ::test_unseen_category_documented_behavior, ::test_insufficient_history_422_never_zero; IT MlOrchestrationIT#garbageSuccessBodyIsInvalidResponseNeverZeroScore, #insufficientHistoryIsTerminalUnavailable...; FE SignalPanels.test.tsx (missing ML is Unavailable, not zero) |
| AC-08.4 | PASS | IT MlOrchestrationIT (timeoutRetries..., serverErrorFailsAfterMaxAttempts, hashMismatch..., transientFailureStaysPending...), RealMlServiceIT; E2E sc11-ml-unavailable (ml-service container stopped) |
| AC-08.5 | PASS | IT MlRetryReassessIT (13 tests: state matrices, retryRecoversWithoutSecondActiveRow, concurrentIdenticalKeyAppliesOnce, concurrentRetryAndReassessExactlyOneSucceeds); E2E sc11 (retry recovers) |
| AC-08.6 | PASS | IT MlRetryReassessIT#reassessmentCreatesNewRowAndSupersedesOldOne, MlOrchestrationIT#newModelAffectsOnlyNewInference, ModelRegistryIT#activationKeepsExactlyOneActive..., #failedVerificationChangesNothing |
| AC-08.7 | PASS | IT EvidenceBundleIT#pointInTimeAndTenantIsolation, #tenantWindowAndCapsAndCanonicalForm; ML test_service.py::test_service_has_no_db_or_tenant_fields; ml/README.md (synthetic only) |
| AC-08.8 | PASS | Doc/evidence/ml-demo-selection.json (compliant+ELEVATED and violating+LOW chosen from real model scores); E2E sc05-independent-ml-risk |
| AC-09.1 | PASS | IT ExplanationIT#reviewerRequestsAnExplanationAndGetsServerRenderedFacts; LLM-EVAL E01; FE SignalPanels.test.tsx; E2E sc03 |
| AC-09.2 | PASS | LLM-EVAL E02, E04, E11; UT SnapshotAndRenderTest#factsAreRenderedFromSnapshotStringsOnly, OutputValidatorTest; E2E sc03 (excess 330.00) |
| AC-09.3 | PASS | LLM-EVAL E05, E06, E07; UT OutputValidatorTest#polarityDuplicateNegationAndMlNegation, #g2UnknownRefAndG6UnknownType |
| AC-09.4 | PASS | UT OutputValidatorTest (8 tests, gates G1-G9); LLM-EVAL E16, E20-E29; FE SignalPanels.test.tsx (WITHHELD shows no generated text) |
| AC-09.5 | PASS | IT ExplanationIT#explanationRowsAreInsertOnly, ExplanationEvalIT#e15DerivedCurrentnessWithoutAnyWrite, #lateResponseAfterResubmissionIsNotCurrent |
| AC-09.6 | PASS | IT ExplanationIT#providerFailuresAreResourceStatesNotHttpErrors, ExplanationDisabledIT, ExplanationProviderGuardIT; LLM-EVAL E17; E2E sc12-llm-unavailable |
| AC-09.7 | PASS | LLM-EVAL E12, E13, E32; UT SnapshotAndRenderTest#descriptionFlagFiresOnInstructionLikeText, #untrustedTextIsNormalizedEscapedAndTruncatedAfterEscaping; E2E sc13-prompt-injection |
| AC-09.8 | PASS | LLM-EVAL 32 cases E01-E32 with the deterministic fake provider (28 in llmEval, 4 integration-level in ExplanationEvalIT: E15, E18, E30, E31); Doc/evidence/ci-local/llm-eval-report.md. Live Claude evaluation NOT run and NOT claimed |
| AC-09.9 | PASS | IT ExplanationProviderGuardIT, LogRedactionIT#secretsNeverAppearInLogsOrAuditRows; UT ClaudeAdapterTest#noKeyMeansNoCredentials; LLM-EVAL E19; gitleaks clean (Doc/evidence/ci-local/gitleaks.log); only the fake provider was used, so no data was sent to any external LLM. No built-bundle secret scan test exists (the key is server-side only) |
| AC-10.1 | PASS | IT MonitoringIT#summaryReconcilesWithStoredRows; FE MonitoringPage.test.tsx; E2E sc14-monitoring-feedback |
| AC-10.2 | PASS | IT MonitoringIT#zeroDenominatorsAreUnavailableNeverZero; FE MonitoringPage.test.tsx (zero denominator is Unavailable, coverage separate from usefulness) |
| AC-10.3 | PASS | IT MonitoringIT#controlRunIsStableAndAmountScaleShiftIsSignificant, #missingReferenceIsInsufficientData; UT PsiTest; ML test_drift.py (4 tests) |
| AC-10.4 | PASS | IT MonitoringIT#summaryReconcilesWithStoredRows (independent recount); TenantIsolationIT; E2E sc14 |
| AC-10.5 | PASS | IT MonitoringIT#failedInferenceIsNeverCountedAsSuccess |
| AC-10.6 | PASS | Not implemented by design: the only schedulers in core-api are the ML outbox/task schedulers (OutboxScheduler, MlScheduler); there is no retraining, auto-promotion or alerting code; IT ModelRegistryIT#concurrentActivationsLeaveExactlyOneActive, MlRetryReassessIT (historical rows never overwritten) |
| AC-11.1 | PASS | IT AuditAtomicityIT#ac111_journeyOfAClarificationCaseIsReconstructable..., AuditIT#expenseJourneyIsAuditorOnlyOldestFirst...; E2E sc01 (auditor journey) |
| AC-11.2 | PASS | IT AuditIT#theApplicationLoginCannotUpdateOrDeleteAuditRows, #thereIsNoRouteThatWritesAuditEvents...; MigrationIT#auditEventIsDeniedToTheAppLoginAndGuardedByATrigger... |
| AC-11.3 | PASS | IT AuditAtomicityIT (ac113 x4 fault injection), AuditIT#stateChangeAndItsAuditEventCommitOrRollBackTogether |
| AC-11.4 | PASS | IT AuditIT#deniedAndConflictEventsSurviveTheRollbackOfTheFailedOperation, ReviewIT#ac065..., AuditAtomicityIT#ac111 |
| AC-11.5 | PASS | IT LogRedactionIT (3 tests), AuditIT; UT RedactorTest |
| AC-12.1 | PASS | E2E sc00-setup (tenant lifecycle, invitations, org unit, policy publish); FE routes.test.tsx |
| AC-12.2 | PASS | E2E sc01-ordinary-expense; FE DecisionDialog.test.tsx, pages.test.tsx |
| AC-12.3 | PASS | FE SignalPanels.test.tsx (separate headed regions, AI label, unavailable not zero, no axe violations); E2E sc05, sc11, sc12 (screenshots in Doc/evidence/e2e/screenshots) |
| AC-12.4 | PASS | FE routes.test.tsx (role guards, identical not-available page); IT TenantIsolationIT#verticalEscalationIsDenied403 (same actions through the raw API); E2E sc10, sc01 (auditor) |
| AC-12.5 | PASS | E2E a11y.spec.ts (axe scans of key screens, keyboard-only decision flow); FE vitest-axe in SignalPanels/InvitationAcceptPage/pages tests; SignalPanels.test.tsx (text labels, not colour only) |
| AC-N01 | PASS | IT AuthSessionIT (unauthenticated, CSRF, session fixation, lockout), TenantIsolationIT (horizontal, vertical, cross-tenant), ReviewIT/MembershipAdminIT (unauthorized state changes, self-review), MaliciousInputIT (SQLi/markup payloads inert, oversized/malformed bodies 4xx, mass assignment, unsafe correlation id), LogRedactionIT (secret handling); gitleaks clean. No critical authz/isolation defect is known (no open-defects register file exists) |
| AC-N02 | PASS | UT PolicyEvaluatorTest, MoneyTest (boundaries); IT ExpenseWorkflowIT#ac043..., MlRetryReassessIT (duplicates/retry), ReviewIT#ac063 + RevisionLockIT (concurrent decisions), AuditAtomicityIT, AuditIT (audit preservation); E2E sc11, sc12 (manual review with ML and LLM down) |
| AC-N03 | PASS | Doc/evidence/benchmark/report.md (targets declared first; request counts, concurrency, dataset, environment, p50/p95/p99, error rates, bottlenecks). Two targets were MISSED and are reported as missed (B4a ML p95 622 ms vs 150; B4b lag in the full sequential run). Dependency-failure traceability: IT MlOrchestrationIT (attempt rows with correlation id, task and audit per failure) |
| AC-N04 | BLOCKED | BLOCKED on the CI half: no git remote, so no clean GitHub runner ran. Local half done: README commands executed (compose up, train-model, seed-demo, reset-demo, e2e 18/18 incl. sc15 restart persistence) and the local CI-equivalent in Doc/evidence/ci-local/. Smallest action: add a remote, push, enable Actions, confirm the `gate` job is green |
| AC-N05 | BLOCKED | BLOCKED on 'all mandatory criteria pass' (AC-N04 is blocked) and on CI trace-gate (no remote; no generator-based trace-gate job exists). The matrix itself is this document plus Doc/13 section 5; external dependencies use controlled doubles (fake LLM, WireMock/stub ML in ITs) and no live claim is made |

## 4. Requirements section 9 deliverables

| # | Deliverable | Status | Evidence and caveats |
|---|---|---|---|
| 1 | Working application | PASS | Compose stack, seed, 18 e2e specs (SC00-SC15, a11y) green (first on a reset and reseeded stack, re-run after the dependency changes on the post-benchmark stack); screenshots in `Doc/evidence/e2e/screenshots/`. No screen recording was made |
| 2 | Source repository | PASS locally, CI part BLOCKED | `README.md` (up, seed, reset, e2e), `backend/README.md`, `ml/README.md`, `frontend/README.md` commands were executed; gitleaks clean; `.env` is git-ignored. The planned `readme-verify` CI job does not exist and no clean-runner run happened |
| 3 | Design documentation | PASS with caveat | `Doc/01-15`. Doc/13 and Doc/14 verification statuses were updated from this report; the documents were not re-audited line by line against the code in this pass |
| 4 | ML evidence | PASS | `Doc/evidence/ml/` (dataset manifest, run manifest, report with threshold rationale and error analysis, model metadata with SHA-256, selection), `ml/README.md`, pytest xml, `Doc/evidence/ml-demo-selection.json`. All data and results are SYNTHETIC |
| 5 | LLM evidence | PASS for the fake provider; live Claude BLOCKED and NOT claimed | `Doc/09`, E01-E32 report, injection and failure tests. No `ANTHROPIC_API_KEY` exists here. Smallest action: set `ANTHROPIC_API_KEY`, run `./gradlew liveLlm`, and record one synthetic demo (provider `claude`) |
| 6 | Delivery evidence | Compose PASS; CI BLOCKED; K8s/S3 not claimed | Images build and run (`docker-build.log`); CI on GitHub never ran (no remote). Smallest action: add a remote, push, enable Actions, confirm the `gate` job. Image publishing (`release.yml`, GHCR) BLOCKED for the same reason; the workflow is linted and uses least privilege (`contents: read`, `packages: write`, only `GITHUB_TOKEN`). No Kubernetes manifests, AWS or S3 capability is claimed |
| 7 | Quality evidence | PASS with caveats | This matrix; automated results (section 2); benchmark report (two targets missed, reported). The planned manual verification records `MV-*` were not written: their ground is covered by e2e specs instead |
| 8 | Demo evidence | PASS | Seeded scenarios `SCN-*` (README), e2e specs SC01-SC14, screenshots from the actual application |
| 9 | Final review | This document | FAIL: none. BLOCKED: AC-N04, AC-N05. Skipped tests, mocked integrations and deferred items: sections 6 and 7 |

## 5. Benchmark (AC-N03) headline

Full report: `Doc/evidence/benchmark/report.md` (targets declared and committed before the run in `targets.md`). Dataset: 1,000+ SUBMITTED expenses in the benchmark tenant, fake LLM, real ML model, k6 container limited to 1 CPU on the same machine.

| Scenario | p50 / p95 ms | Error rate | p95 target | Met |
|---|---|---|---|---|
| B1 review list, 20 req/s | 21 / 30 | 0.00 % | 300 | YES |
| B1c review list, 10 VUs closed | 42 / 56 | 0.00 % | 300 | YES |
| B2 expense detail, 20 req/s | 12 / 23 | 0.00 % | 300 | YES |
| B3 submission (sync), ramp 1-10 req/s | 25 / 38 | 0.00 % | 600 | YES |
| B4a ML service latency (DB rows, n=2206) | 572 / 620 | n/a | 150 | **NO** |
| B4b submit to ML complete lag, full sequential run (backlog from B3) | 205897 / 206864 | 0 failed | 5000 | **NO** |
| B4b re-run alone at 2 req/s | 1425 / 2338 | 0 failed | 5000 | YES |
| B5 explanation, fake provider, 5 req/s | 31 / 50 | 0.00 % | 500 | YES |

Bottleneck: ml-service CPU (about 570 ms per score, about 3.8 cores busy); under sustained submission above ML throughput the lag grows without bound until the backlog drains. The HTTP paths have large headroom. Live Claude latency was not measured.

## 6. Failures, skipped tests, mocked integrations, deferred items

Failures: none in any executed suite after the fixes below. Two benchmark targets were missed (section 5) and are reported as missed.

Fixed during this verification pass:
- `ci.yml` / `release.yml` referenced `ml/service/Dockerfile` and a `web` image that do not exist; now `ml/Dockerfile` and the `gateway` image. The ml job ran commands that do not exist (`mypy`, `python -m datagen --n-records`, `training --smoke`); replaced by `ruff check` + `pytest` (which runs real datagen, training, export and parity). `npm test -- --coverage` had no coverage provider; removed. The e2e job now trains the model and seeds before Playwright.
- Trivy: Spring Boot 3.3.5 -> 3.5.16 (with Modulith 1.4.14, springdoc 2.8.17, Testcontainers 1.21.4, bcprov 1.87) and Tomcat 10.1.62 / Jackson 2.21.7 pins; frontend `zod` 3 -> 4 and `react-router-dom` 6 -> 7 (npm audit high) with `@hookform/resolvers` 5; `apk upgrade` / `apt-get upgrade` in the gateway and ml images; the gateway now runs as non-root (port 8080 inside the container); gitleaks allow-list for reviewed test constants. The full backend, frontend and e2e suites were re-run after these changes.
- `ruff` added to the ml CI (config in `ml/pyproject.toml`); 15 unused imports / f-strings auto-fixed, pytest re-run green.

Accepted Trivy exceptions (`.trivyignore`): CVE-2025-59250 (mssql-jdbc 12.10.2.jre11 is in the fixed list; version-string false positive); CVE-2026-47884 and CVE-2026-47890 (spring-webmvc XsltView; fix only in Spring Framework 7.0.9 / Boot 4; core-api is JSON-only and uses no XSLT views).

Skipped: 4 LLM-eval cases are marked skipped in `llmEval` because they run as `ExplanationEvalIT` (passed). No other skipped test.

Mocked or doubled integrations: LLM provider is the deterministic `fake` provider (default, labelled in the UI); ML stubs in some backend integration tests (`MlStub`; `RealMlServiceIT` uses the real service); frontend tests mock HTTP with MSW. SQL Server is real (Testcontainers and the compose container), never mocked.

BLOCKED (external):
- Live Claude integration: no `ANTHROPIC_API_KEY`. Smallest action: set the key, `./gradlew liveLlm`, one synthetic demo with provider `claude`.
- CI on GitHub (`ci.yml` job results, AC-N04, AC-N05): no git remote. Smallest action: add a remote, push, enable Actions, confirm the `gate` job is green.
- Image publishing (`release.yml`, GHCR, SBOM): same blocker; also needs a `v*` tag.

Not claimed: Kubernetes, AWS, S3, any hosted deployment.

## 7. Known limitations

- Single-instance assumptions: explanation rate limiter and single-flight are in memory (`ExplanationRateLimiter`); documented in Doc/09.
- ML throughput: ~570 ms per score, roughly 2-3 completions per second on this machine; sustained submission above that builds an assessment backlog (reviewers see PENDING). Not profiled further.
- nginx gateway re-resolves `core-api` with a variable `proxy_pass`, which disables upstream keep-alive; at about 2,000 req/s of trivial responses it exhausted ephemeral ports (observed in invalid benchmark runs). The valid run peaked at ~230 req/s without errors.
- Core-api keeps at most 5 sessions per user (design); benchmark clients replay one session per account.
- Benchmark ran on the post-e2e demo state (not `reset --full`), on the same machine as the system under test; DB wait statistics and slow-query logs were not collected.
- Test naming: Doc/13 section 5 planned names (e.g. `CrossTenantIsolationSecurityIT`, `DegradedDependenciesIT`, `UiBypassSecurityIT`, `FrontendBundleSecretScanTest`) were implemented under other names or as e2e specs; some planned checks do not exist (evaluator fault-injection for AC-05.1, built-bundle secret scan, `MV-*` manual records, `readme-verify` and `trace-gate` CI jobs, an enumerated-from-registry unauthenticated-endpoint test). `MaliciousInputIT` is a small suite, not a scanner.
- ArchUnit has two rules (wall clock, printStackTrace) plus Modulith structure verification.
- No retraining, auto-promotion or drift alerting (not required, AC-10.6).
- ML data and results are synthetic; labels mean "simulated anomaly", not fraud.
- `ruff format` is not enforced; only `ruff check`.
