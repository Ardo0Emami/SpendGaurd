# Backend JUnit summary (local CI-equivalent run, 2026-11-26)

Source: `backend/build/test-results/{test,integrationTest}` and `backend/build/reports/llm-eval/junit` after `./gradlew clean build`, `integrationTest --rerun-tasks`, `llmEval` (Spring Boot 3.5.16 build). Logs: `backend-*.log`.

## unit (build): 58 tests, 0 skipped, 0 failed

| Class | Tests | Skipped | Failed |
|---|---|---|---|
| ai.spendguard.ArchitectureRulesTest | 2 | 0 | 0 |
| ai.spendguard.ModularityTests | 2 | 0 | 0 |
| ai.spendguard.assessment.MerchantNormalizerTest | 1 | 0 | 0 |
| ai.spendguard.audit.RedactorTest | 2 | 0 | 0 |
| ai.spendguard.explanation.ClaudeAdapterTest | 2 | 0 | 0 |
| ai.spendguard.explanation.OutputValidatorTest | 8 | 0 | 0 |
| ai.spendguard.explanation.SnapshotAndRenderTest | 10 | 0 | 0 |
| ai.spendguard.identity.PasswordTest | 3 | 0 | 0 |
| ai.spendguard.identity.PermissionMatrixTest | 2 | 0 | 0 |
| ai.spendguard.monitoring.PsiTest | 2 | 0 | 0 |
| ai.spendguard.policy.PolicyEvaluatorTest | 7 | 0 | 0 |
| ai.spendguard.shared.CorrelationIdFilterTest | 2 | 0 | 0 |
| ai.spendguard.shared.MoneyTest | 5 | 0 | 0 |
| ai.spendguard.shared.ProblemDetailsAdviceTest | 6 | 0 | 0 |
| ai.spendguard.shared.SpendGuardPropertiesTest | 2 | 0 | 0 |
| ai.spendguard.shared.UuidV7IdGeneratorTest | 2 | 0 | 0 |

## integrationTest: 204 tests, 0 skipped, 0 failed

| Class | Tests | Skipped | Failed |
|---|---|---|---|
| ai.spendguard.AppSmokeIT | 4 | 0 | 0 |
| ai.spendguard.assessment.EvidenceBundleIT | 2 | 0 | 0 |
| ai.spendguard.assessment.MlOrchestrationIT | 17 | 0 | 0 |
| ai.spendguard.assessment.MlRetryReassessIT | 13 | 0 | 0 |
| ai.spendguard.assessment.RealMlServiceIT | 3 | 0 | 0 |
| ai.spendguard.audit.AuditAtomicityIT | 5 | 0 | 0 |
| ai.spendguard.audit.AuditIT | 8 | 0 | 0 |
| ai.spendguard.db.BootstrapConcurrencyIT | 3 | 0 | 0 |
| ai.spendguard.db.DuplicateApplockIT | 4 | 0 | 0 |
| ai.spendguard.db.MigrationIT | 12 | 0 | 0 |
| ai.spendguard.db.OutboxClaimIT | 7 | 0 | 0 |
| ai.spendguard.db.RevisionLockIT | 4 | 0 | 0 |
| ai.spendguard.expense.DuplicateIT | 5 | 0 | 0 |
| ai.spendguard.expense.ExpenseWorkflowIT | 8 | 0 | 0 |
| ai.spendguard.expense.MaliciousInputIT | 4 | 0 | 0 |
| ai.spendguard.expense.PolicyAssessmentIT | 6 | 0 | 0 |
| ai.spendguard.explanation.ExplanationDisabledIT | 1 | 0 | 0 |
| ai.spendguard.explanation.ExplanationEvalIT | 8 | 0 | 0 |
| ai.spendguard.explanation.ExplanationIT | 10 | 0 | 0 |
| ai.spendguard.explanation.ExplanationProviderGuardIT | 2 | 0 | 0 |
| ai.spendguard.identity.AuthSessionIT | 11 | 0 | 0 |
| ai.spendguard.identity.BootstrapApiIT | 4 | 0 | 0 |
| ai.spendguard.identity.InvitationIT | 11 | 0 | 0 |
| ai.spendguard.identity.LogRedactionIT | 3 | 0 | 0 |
| ai.spendguard.identity.MembershipAdminIT | 6 | 0 | 0 |
| ai.spendguard.identity.TenantIsolationIT | 11 | 0 | 0 |
| ai.spendguard.modelregistry.ModelRegistryIT | 6 | 0 | 0 |
| ai.spendguard.monitoring.MonitoringIT | 5 | 0 | 0 |
| ai.spendguard.platform.PlatformIT | 6 | 0 | 0 |
| ai.spendguard.policy.PolicyAdminIT | 6 | 0 | 0 |
| ai.spendguard.review.ReviewIT | 9 | 0 | 0 |

## llmEval: 32 tests, 4 skipped, 0 failed

| Class | Tests | Skipped | Failed |
|---|---|---|---|
| ai.spendguard.explanation.LlmEvalSuite | 32 | 4 | 0 |
