// Fixtures mirroring the shapes of Doc/10 (sections 4.1 to 4.6).
import type {
  AssessmentBundle, Expense, Explanation, MeResponse, MlAssessment, MonitoringSummary, PolicyAssessment, DuplicateAssessment,
} from '@/shared/api/types';

export const T = '0192c490-0000-7000-8000-00000000aaaa';
export const EXP = '0192c4a1-7b1e-7c3a-9a55-3f0b3d1c2e10';
export const MEMBERSHIP = '0192c49f-2222-7000-8000-000000000002';

export const membership = (roles: string[], extra: Partial<MeResponse['memberships'][number]> = {}) => ({
  tenantId: T, slug: 'acme', displayName: 'Acme Corp', tenantStatus: 'ACTIVE' as const, membershipId: MEMBERSHIP, roles, ...extra,
});
export const meWith = (roles: string[], isPlatformAdmin = false): MeResponse => ({
  user: { id: 'u1', email: 'user@acme.test', displayName: 'Jordan Lee', isPlatformAdmin },
  memberships: roles.length ? [membership(roles)] : [],
});

export const policyViolation: PolicyAssessment = {
  id: 'pol-1', overall: 'VIOLATION', incomplete: false, reasons: [],
  policyVersion: { id: 'pv1', policyId: 'p1', effectiveFrom: '2026-01-01' },
  ruleResults: [{
    ruleId: 'r1', ruleSnapshot: { category: 'HOTEL', country: null, employeeRole: null, orgUnitId: null }, limit: { amount: '350.00', currency: 'CAD' },
    expenseAmount: { amount: '680.00', currency: 'CAD' }, outcome: 'EXCEEDS_LIMIT', excess: { amount: '330.00', currency: 'CAD' },
  }],
};
export const policyOk: PolicyAssessment = { id: 'pol-2', overall: 'COMPLIANT', incomplete: false, reasons: [], policyVersion: null, ruleResults: [] };
export const dupNone: DuplicateAssessment = { id: 'dup-1', status: 'NO_MATCH', matchType: null, matches: [] };
export const dupFound: DuplicateAssessment = {
  id: 'dup-2', status: 'POSSIBLE_DUPLICATE', matchType: 'EXACT_BASELINE', matches: [{ expenseId: '0192c4a1-0000-7000-8000-000000000999', revisionNo: 1, status: 'SUBMITTED' }],
};

export const mlWith = (p: Partial<MlAssessment>): MlAssessment => ({
  id: 'ml-1', status: 'PENDING', score: null, riskLevel: null, threshold: null, qualified: false, qualifiers: [], modelVersion: 'iforest-2026.11.1',
  signals: [], isActive: true, supersededBy: null, errorCode: null, generation: 1, retryable: false, attempts: [], ...p,
});
export const mlPending = mlWith({});
export const mlFailed = mlWith({ status: 'FAILED', errorCode: 'ML_TIMEOUT', retryable: true });
export const mlUnavailable = mlWith({ status: 'UNAVAILABLE', errorCode: 'NO_ACTIVE_MODEL', modelVersion: null });
export const mlLow = mlWith({ status: 'SUCCEEDED', score: 0.31, riskLevel: 'LOW', threshold: 0.72 });
export const mlElevated = mlWith({
  status: 'SUCCEEDED', score: 0.81, riskLevel: 'ELEVATED', threshold: 0.72,
  signals: [{ group: 'AMOUNT_VS_PEERS', observations: { amount: '680.00', peerMedian: '212.40' }, inference: 'Amount is high relative to this tenant historical HOTEL expenses.' }],
});

export const bundle = (p: Partial<AssessmentBundle> = {}): AssessmentBundle => ({
  policy: policyViolation, duplicate: dupNone, ml: mlElevated, evidenceToken: 'sha256:aaaa', ...p,
});

export const expense = (p: Partial<Expense> = {}): Expense => ({
  id: EXP, status: 'SUBMITTED', version: 'AAAAAAAAB9E=', employeeMembershipId: '0192c49f-1111-7000-8000-000000000001', currentRevisionNo: 1,
  currentRevision: {
    revisionNo: 1, state: 'FROZEN', transactionDate: '2026-11-20', category: 'HOTEL', merchant: 'Fairmont Royal York', merchantNormalized: 'fairmont royal york',
    amount: { amount: '680.00', currency: 'CAD' }, country: 'CA', description: 'Client workshop, 2 nights', receiptRef: 'RCPT-1', submittedAt: '2026-11-25T14:05:40.120Z',
  },
  createdAt: '2026-11-25T14:03:11.482Z', updatedAt: '2026-11-25T14:03:11.482Z', employee: { displayName: 'Jordan Lee' }, ...p,
});

export const explanationGenerated: Explanation = {
  id: 'ex-1', expenseId: EXP, revisionNo: 1, status: 'GENERATED', current: true, stale: false, staleReason: null, reasons: [], aiGenerated: true,
  label: 'AI-generated, advisory', evidenceSnapshotHash: 'sha256:8f14e45fceea167a5a36dedd4bea2543', promptVersion: 'expl-v2', templateVersion: 'fact-templates-v1',
  provider: 'claude', modelId: 'claude-sonnet-5-5', createdAt: '2026-11-25T14:08:22.730Z',
  summary: 'The hotel expense is above the applicable limit, and the machine-learning assessment is elevated.',
  findings: [{
    type: 'POLICY_LIMIT_EXCEEDED', priority: 'HIGH', evidenceRefs: ['POL-1'],
    fact: "HOTEL expense of CAD 680.00 exceeds the CAD 350.00 limit of rule 'Travel / HOTEL' by CAD 330.00.", note: 'Check whether an exception applies.',
  }],
  recommendedChecks: [{ code: 'VERIFY_RECEIPT', refs: ['FACT-amount'], note: null, text: 'Compare the receipt with the stated amount and date.' }],
  limitations: [{ code: 'ADVISORY_ONLY', text: 'Advisory only. Not a fraud determination.' }],
  validationReport: { passed: true, checks: [{ id: 'G1', passed: true, detail: 'ok' }] }, rawOutput: null,
};

const rate = (value: number | null, numerator: number, denominator: number, extra: object = {}) => ({
  value, status: value === null ? 'UNAVAILABLE' : 'OK', numerator, denominator, ...extra,
});

export const monitoring = (p: Partial<MonitoringSummary> = {}): MonitoringSummary => ({
  period: { from: '2026-11-01', to: '2026-11-25' }, modelVersion: 'iforest-2026.11.1',
  cohort: { definition: 'succeeded', size: 398, includesSuperseded: true },
  inference: {
    attemptsTotal: 412, attemptsSucceeded: 398, attemptsFailed: 14, errorBreakdown: { TIMEOUT: 9 }, successRate: rate(0.966, 398, 412),
    assessmentsByStatus: { PENDING: 2, SUCCEEDED: 398, FAILED: 3, UNAVAILABLE: 4 },
    latencyMs: { p50: 41, p95: 118, p99: null, max: 640, sampleSize: 398 }, serviceLatencyMs: { p50: 7, p95: 22, max: 90, sampleSize: 398 },
  },
  riskDistribution: {
    basis: 'SUCCEEDED_ONLY', threshold: 0.62, levels: { LOW: 371, ELEVATED: 27 }, elevatedRate: rate(0.0678, 27, 398), qualifiedShare: rate(0.05, 20, 398),
    scoreHistogram: [{ from: 0, to: 0.1, count: 88 }, { from: 0.1, to: 0.2, count: 143 }],
  },
  feedbackAsOf: '2026-11-25T14:30:00.000Z',
  feedback: {
    coverage: rate(0.0779, 31, 398, { label: 'cohort assessments with at least one ML feedback record' }),
    usefulness: {
      LOW: { useful: 20, notUseful: 1, usefulRate: rate(0.9524, 20, 21, { denominatorLabel: 'useful+notUseful' }) },
      ELEVATED: { useful: 7, notUseful: 3, usefulRate: rate(0.7, 7, 10, { denominatorLabel: 'useful+notUseful' }) },
    },
    inconclusive: 2, disclaimer: 'Reviewer feedback is not verified fraud ground truth, usefulness is not model accuracy',
  },
  drift: { metric: 'PSI', status: 'STABLE', score: 0.08, currentN: 398, minimumCurrentN: 200, reference: { split: 'validation', n: 3600 }, features: [], caveat: 'PSI is an indication, not an alarm.' },
  ...p,
});

/** The zero-denominator summary exactly as the API returns it (Doc/10 section 4.5): value null + UNAVAILABLE, never 0. */
export const monitoringEmpty = (): MonitoringSummary => monitoring({
  cohort: { definition: 'succeeded', size: 0, includesSuperseded: true },
  inference: {
    attemptsTotal: 0, attemptsSucceeded: 0, attemptsFailed: 0, successRate: rate(null, 0, 0), assessmentsByStatus: {}, latencyMs: { status: 'UNAVAILABLE' },
  },
  riskDistribution: { basis: 'SUCCEEDED_ONLY', threshold: 0.62, levels: {}, elevatedRate: rate(null, 0, 0), qualifiedShare: rate(null, 0, 0), scoreHistogram: [] },
  feedback: { coverage: rate(null, 0, 0), usefulness: {}, inconclusive: 0, disclaimer: 'Reviewer feedback is not verified fraud ground truth, usefulness is not model accuracy' },
  drift: { metric: 'PSI', status: 'INSUFFICIENT_DATA', score: null, currentN: 0, minimumCurrentN: 200, reference: null },
});
