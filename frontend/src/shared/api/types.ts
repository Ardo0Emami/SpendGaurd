// DTOs mirroring Doc/10-API-Specification.md. Money is always a decimal string.
export interface Money { amount: string; currency: string }
export interface Page<T> { items: T[]; page: number; size: number; totalItems: number; totalPages: number }
export interface CursorPage<T> { items: T[]; nextCursor: string | null }

export interface FieldError { field: string; code: string; message: string; rejectedValue?: string }
export interface ApiError {
  status: number; // 0 = network failure, -1 = client timeout
  code: string;
  title: string;
  detail?: string;
  correlationId?: string;
  errors?: FieldError[];
  retryAfter?: number;
  extra: Record<string, unknown>;
}

export type TenantStatus = 'ACTIVE' | 'SUSPENDED';
export interface Membership {
  tenantId: string; slug: string; displayName: string; tenantStatus: TenantStatus; membershipId: string; roles: string[];
}
export interface SessionUser { id: string; email: string; displayName: string; isPlatformAdmin: boolean }
export interface MeResponse { user: SessionUser; memberships: Membership[] }

export interface TenantSummary {
  id: string; slug: string; displayName: string; status: TenantStatus; defaultCurrency: string; timeZone: string;
  version: string; createdAt?: string; suspendedAt?: string | null;
}
export interface InvitationToken { token: string; expiresAt: string }
export interface Invitation { membershipId: string; status: 'INVITED'; email: string; expiresAt: string; invitation: InvitationToken }
export interface TenantCreated extends TenantSummary { initialAdmin: { membershipId: string; invitation: InvitationToken } }
export interface TenantMe {
  tenant: TenantSummary; membership: { id?: string; membershipId?: string; roles: string[] }; roles: string[]; permissions: string[];
}

export interface ModelVersion {
  id: string; version: string; sha256: string; threshold: number | string; featureSchemaVersion: string;
  status: 'REGISTERED' | 'ACTIVE' | 'RETIRED'; metadata?: Record<string, unknown>; createdAt?: string; activatedAt?: string | null;
  /** Opaque concurrency token (assumed name `rowVersion`; `version` is the model name). */
  rowVersion?: string;
}
export interface PlatformAdmin { userId: string; email: string; displayName: string }

export interface OrgUnit { id: string; name: string; parentId: string | null; version: string; children?: OrgUnit[] }
export interface MemberRow {
  id: string; status: 'INVITED' | 'ACTIVE' | 'DEACTIVATED'; email?: string; displayName: string; roles: string[];
  employeeRole?: string | null; orgUnitId?: string | null; version: string;
  invitationStatus?: 'VALID' | 'EXPIRED' | 'REVOKED' | 'LOCKED' | null; invitationExpiresAt?: string | null;
}
export interface Category { id: string; code: string; displayName: string; active: boolean; version: string }

export interface RuleInput {
  category: string | null; country: string | null; employeeRole: string | null; orgUnitId: string | null; limit: Money;
}
export interface Rule extends RuleInput { id?: string; version?: string }
export interface PolicySummary { id: string; name: string; description?: string | null; version: string }
export interface PolicyVersionSummary {
  id: string; versionNo?: number; status: 'DRAFT' | 'PUBLISHED'; effectiveFrom: string; version: string; publishedAt?: string | null;
  publishedBy?: { displayName?: string } | string | null;
}
export interface PolicyDetail extends PolicySummary { versions: PolicyVersionSummary[] }
export interface PolicyVersion extends PolicyVersionSummary { rules: Rule[] }

export type ExpenseStatus = 'DRAFT' | 'SUBMITTED' | 'NEEDS_CLARIFICATION' | 'APPROVED' | 'REJECTED';
export interface Revision {
  revisionNo: number; state: 'DRAFT' | 'FROZEN'; transactionDate: string | null; category: string | null; merchant: string | null;
  merchantNormalized?: string | null; amount: Money | null; country: string | null; description: string | null; receiptRef: string | null;
  submittedAt: string | null; clarificationResponse?: string | null;
}
export interface Expense {
  id: string; status: ExpenseStatus; version: string; employeeMembershipId: string; currentRevisionNo: number;
  currentRevision: Revision; createdAt: string; updatedAt: string; employee?: { displayName: string } | null;
}
export interface ExpenseListItem {
  id: string; status: ExpenseStatus; version: string; currentRevisionNo: number; transactionDate: string | null; category: string | null;
  merchant: string | null; amount: Money | null; country?: string | null; submittedAt: string | null; updatedAt: string;
}
export interface ExpenseInput {
  transactionDate?: string; category?: string; merchant?: string; amount?: Money; country?: string; description?: string; receiptRef?: string;
}
export interface RevisionSummary { revisionNo: number; state: 'DRAFT' | 'FROZEN'; submittedAt: string | null }

export type PolicyOverall = 'COMPLIANT' | 'VIOLATION' | 'NOT_EVALUATED';
export interface RuleResult {
  ruleId: string; ruleSnapshot: Record<string, unknown>; limit: Money; expenseAmount?: Money; outcome: string; excess?: Money | null;
}
export interface PolicyAssessment {
  id?: string; overall: PolicyOverall; incomplete: boolean; reasons: string[];
  policyVersion?: { id: string; policyId: string; effectiveFrom: string } | null; ruleResults?: RuleResult[];
}
export interface DuplicateAssessment {
  id?: string; status: 'NO_MATCH' | 'POSSIBLE_DUPLICATE'; matchType: string | null;
  matches: { expenseId: string; revisionNo: number; status?: string; matchType?: string }[];
}
export type MlStatus = 'PENDING' | 'SUCCEEDED' | 'FAILED' | 'UNAVAILABLE';
export interface MlSignal {
  group: string; contribution?: number; direction?: string; observations?: Record<string, unknown>; inference?: string;
}
export interface MlAttempt { status?: string; latencyMs?: number | null; errorCode?: string | null; startedAt?: string; completedAt?: string; createdAt?: string }
export interface MlAssessment {
  id: string; status: MlStatus; score: number | null; riskLevel: 'LOW' | 'ELEVATED' | null; threshold: number | null; qualified?: boolean;
  qualifiers?: string[]; modelVersion: string | null; signals?: MlSignal[]; isActive?: boolean; supersededBy?: string | null;
  errorCode?: string | null; generation?: number; retryable?: boolean; attempts?: MlAttempt[]; completedAt?: string | null; createdAt?: string;
}
export interface AssessmentBundle {
  policy: PolicyAssessment | null; duplicate: DuplicateAssessment | null; ml: MlAssessment | null; evidenceToken: string;
}
export interface SubmitResponse {
  expense: { id: string; status: ExpenseStatus; version: string; currentRevisionNo: number }; revisionNo: number; submittedAt: string;
  assessments: { policy: PolicyAssessment; duplicate: DuplicateAssessment; ml: MlAssessment };
}

export type DecisionType = 'APPROVE' | 'REJECT' | 'REQUEST_CLARIFICATION';
export type AckCode = 'POLICY_VIOLATION' | 'ASSESSMENT_INCOMPLETE' | 'POSSIBLE_DUPLICATE' | 'ELEVATED_ML_RISK' | 'ASSESSMENT_UNAVAILABLE';
export interface DecisionRequest {
  decision: DecisionType; revisionNo: number; expectedVersion: string; evidenceToken: string; reason: string;
  viewedExplanationId?: string; acknowledgedSignals?: AckCode[];
}
export interface Decision {
  id: string; expenseId: string; revisionNo: number; decision: DecisionType; reason: string; acknowledgedSignals: AckCode[];
  decidedBy?: { membershipId: string; displayName: string }; decidedAt: string; expense?: { status: ExpenseStatus; version: string };
}
export interface ReviewQueueItem extends ExpenseListItem {
  employee?: { membershipId?: string; displayName: string } | null;
  policy?: { overall: PolicyOverall; incomplete: boolean } | null;
  duplicate?: { status: string } | null;
  ml?: { status: MlStatus; riskLevel: string | null; score: number | null } | null;
}

export type Signal = 'POLICY' | 'DUPLICATE' | 'ML';
export type Usefulness = 'USEFUL' | 'NOT_USEFUL' | 'INCONCLUSIVE';
export interface FeedbackItem { signal: Signal; usefulness: Usefulness; comment?: string | null; modelVersion?: string | null; createdAt?: string }

export interface EvidenceFact { evidenceRef: string; fact: string; type?: string }
export interface EvidenceSummary { items: EvidenceFact[] }

export interface Explanation {
  id: string; expenseId: string; revisionNo: number; status: 'GENERATED' | 'WITHHELD' | 'UNAVAILABLE'; current: boolean; stale: boolean;
  staleReason: 'REVISION_SUPERSEDED' | 'EVIDENCE_CHANGED' | null; reasons: string[]; aiGenerated: boolean; label: string;
  evidenceSnapshotHash?: string; promptVersion?: string; templateVersion?: string; provider?: string; modelId?: string; createdAt: string;
  summary: string | null;
  findings: { type: string; priority: 'HIGH' | 'MEDIUM' | 'LOW'; evidenceRefs: string[]; fact: string; note: string | null }[] | null;
  recommendedChecks: { code: string; refs: string[]; note: string | null; text: string }[] | null;
  limitations: { code: string; text: string }[] | null;
  validationReport?: { passed: boolean; checks: { id: string; passed: boolean; detail: string }[] } | null;
  rawOutput?: unknown;
}

export interface HistoryItem {
  occurredAt: string; kind: 'REVISION_SUBMITTED' | 'STATUS_CHANGED' | 'DECISION' | 'CLARIFICATION_MESSAGE'; revisionNo: number;
  fromStatus?: string | null; toStatus?: string | null; decision?: DecisionType | null; reason?: string | null; message?: string | null;
  actor?: { displayName: string } | null;
  assessmentSummary?: {
    policy?: { overall: string; incomplete: boolean }; duplicate?: { status: string }; ml?: { status: string; riskLevel: string | null };
  } | null;
}
export interface AuditEvent {
  id: string; occurredAt: string; actorType: 'USER' | 'SYSTEM'; actorId: string | null; tenantId: string; resourceType: string;
  resourceId: string | null; action: string; expenseId: string | null; revisionNo: number | null;
  outcome: 'SUCCESS' | 'DENIED' | 'CONFLICT' | 'FAILURE'; before?: unknown; after?: unknown; correlationId?: string;
}

export interface Rate {
  value: number | null; status: 'OK' | 'UNAVAILABLE' | string; numerator: number; denominator: number; label?: string; denominatorLabel?: string;
}
export interface Latency { p50?: number | null; p95?: number | null; p99?: number | null; max?: number | null; sampleSize?: number; status?: string }
export interface MonitoringSummary {
  period: { from: string; to: string }; modelVersion: string | null;
  cohort: { definition: string; size: number; includesSuperseded?: boolean };
  inference: {
    attemptsTotal: number; attemptsSucceeded: number; attemptsFailed: number; errorBreakdown?: Record<string, number>; successRate: Rate;
    assessmentsByStatus: Record<string, number>; latencyMs: Latency; serviceLatencyMs?: Latency;
  };
  riskDistribution: {
    basis: string; threshold: number | null; levels: Record<string, number>; elevatedRate: Rate; qualifiedShare: Rate;
    scoreHistogram: { from: number; to: number; count: number }[];
  };
  feedbackAsOf: string;
  feedback: {
    coverage: Rate;
    usefulness: Record<string, { useful: number; notUseful: number; usefulRate: Rate }>;
    inconclusive: number; disclaimer: string;
  };
  drift: {
    metric: string; status: string; score: number | null; currentN: number; minimumCurrentN: number; reference?: { split: string; n: number } | null;
    features?: { name: string; psi: number | null; status: string }[]; caveat?: string;
  };
}
export interface InferenceAttempt {
  id?: string; status: string; expenseId?: string; revisionNo?: number; errorCode?: string | null; latencyMs?: number | null; createdAt?: string;
}
