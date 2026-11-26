// View-model logic for assessments. The server stays authoritative (required acknowledgements are recomputed under the lock);
// these mirror Doc/07 section 6 and the D14 matrix of Doc/11 section 6.4 for UX only.
import type { AckCode, AssessmentBundle, MlAssessment } from '@/shared/api/types';

export const ACK_ORDER: AckCode[] = ['POLICY_VIOLATION', 'POSSIBLE_DUPLICATE', 'ELEVATED_ML_RISK', 'ASSESSMENT_INCOMPLETE', 'ASSESSMENT_UNAVAILABLE'];

export function requiredAcks(b: Pick<AssessmentBundle, 'policy' | 'duplicate' | 'ml'>): AckCode[] {
  const out = new Set<AckCode>();
  if (b.policy?.overall === 'VIOLATION') out.add('POLICY_VIOLATION');
  if (!b.policy || b.policy.overall === 'NOT_EVALUATED' || b.policy.incomplete) out.add('ASSESSMENT_INCOMPLETE');
  if (b.duplicate?.status === 'POSSIBLE_DUPLICATE') out.add('POSSIBLE_DUPLICATE');
  if (!b.ml || b.ml.status !== 'SUCCEEDED') out.add('ASSESSMENT_UNAVAILABLE'); // PENDING/FAILED/UNAVAILABLE is never low risk
  else if (b.ml.riskLevel === 'ELEVATED') out.add('ELEVATED_ML_RISK');
  return ACK_ORDER.filter((c) => out.has(c));
}

export function ackLabel(code: AckCode, b: Pick<AssessmentBundle, 'policy' | 'duplicate' | 'ml'>): string {
  switch (code) {
    case 'POLICY_VIOLATION': {
      const excess = b.policy?.ruleResults?.find((r) => r.excess)?.excess;
      return `I acknowledge a policy VIOLATION${excess ? ` (excess ${excess.currency} ${excess.amount})` : ''}`;
    }
    case 'POSSIBLE_DUPLICATE': {
      const m = b.duplicate?.matches?.[0];
      return `I acknowledge a POSSIBLE DUPLICATE${m ? ` of expense ${m.expenseId} (revision ${m.revisionNo})` : ''}`;
    }
    case 'ELEVATED_ML_RISK':
      return 'I acknowledge ELEVATED ML risk (statistical and advisory)';
    case 'ASSESSMENT_INCOMPLETE':
      return `I acknowledge an INCOMPLETE assessment${b.policy?.reasons?.length ? ` (${b.policy.reasons.join(', ')})` : ''}`;
    case 'ASSESSMENT_UNAVAILABLE':
      return `I acknowledge an UNAVAILABLE assessment: ML scoring is ${b.ml ? b.ml.status : 'UNAVAILABLE'}`;
  }
}

export type ActionState = 'enabled' | 'disabled' | 'hidden';
export interface MlActions { retry: ActionState; reassess: ActionState; note?: string }

/** D14 matrix. `retryable` from the API (when present) refines the UNAVAILABLE/FAILED row. */
export function mlActions(ml: MlAssessment | null, opts: { canAct: boolean; modelAvailable: boolean }): MlActions {
  if (!opts.canAct) return { retry: 'hidden', reassess: 'hidden' };
  if (!ml) return { retry: 'hidden', reassess: opts.modelAvailable ? 'enabled' : 'disabled', note: opts.modelAvailable ? undefined : 'No model is active' };
  switch (ml.status) {
    case 'PENDING':
      return { retry: 'disabled', reassess: 'disabled', note: 'Scoring in progress' };
    case 'SUCCEEDED':
      return { retry: 'hidden', reassess: 'enabled' };
    case 'FAILED':
      return { retry: ml.retryable === false ? 'hidden' : 'enabled', reassess: 'enabled' };
    case 'UNAVAILABLE': {
      if (ml.errorCode === 'INSUFFICIENT_HISTORY') return { retry: 'hidden', reassess: 'enabled' };
      if (ml.errorCode === 'NO_ACTIVE_MODEL') {
        return { retry: 'enabled', reassess: opts.modelAvailable ? 'enabled' : 'disabled', note: opts.modelAvailable ? undefined : 'No model is active' };
      }
      return { retry: ml.retryable === false ? 'hidden' : 'enabled', reassess: 'enabled' };
    }
  }
}

export { humanize } from '@/shared/lib/text';
