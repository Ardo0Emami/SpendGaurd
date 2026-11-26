import { describe, expect, it } from 'vitest';
import { mlActions, requiredAcks } from './logic';
import { bundle, dupFound, dupNone, mlElevated, mlFailed, mlLow, mlPending, mlUnavailable, mlWith, policyOk, policyViolation } from '@/test/fixtures';

describe('requiredAcks (Doc/07 section 6, UX mirror)', () => {
  it('requires nothing for compliant + no duplicate + low ML risk', () => {
    expect(requiredAcks(bundle({ policy: policyOk, duplicate: dupNone, ml: mlLow }))).toEqual([]);
  });
  it('maps each signal to exactly one of the five codes', () => {
    expect(requiredAcks(bundle({ policy: policyViolation, duplicate: dupFound, ml: mlElevated }))).toEqual(['POLICY_VIOLATION', 'POSSIBLE_DUPLICATE', 'ELEVATED_ML_RISK']);
  });
  it.each([['PENDING', mlPending], ['FAILED', mlFailed], ['UNAVAILABLE', mlUnavailable]])('ML %s is never low risk: requires ASSESSMENT_UNAVAILABLE', (_n, ml) => {
    expect(requiredAcks(bundle({ policy: policyOk, duplicate: dupNone, ml }))).toEqual(['ASSESSMENT_UNAVAILABLE']);
  });
  it('treats a missing ML assessment as unavailable and policy NOT_EVALUATED or incomplete as incomplete', () => {
    expect(requiredAcks(bundle({ policy: policyOk, duplicate: dupNone, ml: null }))).toEqual(['ASSESSMENT_UNAVAILABLE']);
    expect(requiredAcks(bundle({ policy: { ...policyOk, overall: 'NOT_EVALUATED' }, duplicate: dupNone, ml: mlLow }))).toEqual(['ASSESSMENT_INCOMPLETE']);
    expect(requiredAcks(bundle({ policy: { ...policyViolation, incomplete: true }, duplicate: dupNone, ml: mlLow }))).toEqual(['POLICY_VIOLATION', 'ASSESSMENT_INCOMPLETE']);
  });
});

describe('mlActions (D14 matrix)', () => {
  const opts = { canAct: true, modelAvailable: true };
  it('PENDING disables both', () => expect(mlActions(mlPending, opts)).toMatchObject({ retry: 'disabled', reassess: 'disabled' }));
  it('SUCCEEDED offers reassess only', () => expect(mlActions(mlLow, opts)).toMatchObject({ retry: 'hidden', reassess: 'enabled' }));
  it('FAILED and retryable UNAVAILABLE allow both', () => {
    expect(mlActions(mlFailed, opts)).toMatchObject({ retry: 'enabled', reassess: 'enabled' });
    expect(mlActions(mlWith({ status: 'UNAVAILABLE', errorCode: 'MODEL_LOAD_FAILED', retryable: true }), opts)).toMatchObject({ retry: 'enabled', reassess: 'enabled' });
  });
  it('INSUFFICIENT_HISTORY is not retryable, reassess allowed', () => {
    expect(mlActions(mlWith({ status: 'UNAVAILABLE', errorCode: 'INSUFFICIENT_HISTORY' }), opts)).toMatchObject({ retry: 'hidden', reassess: 'enabled' });
  });
  it('NO_ACTIVE_MODEL: retry enabled, reassess only when a model is available', () => {
    expect(mlActions(mlUnavailable, opts)).toMatchObject({ retry: 'enabled', reassess: 'enabled' });
    expect(mlActions(mlUnavailable, { canAct: true, modelAvailable: false })).toMatchObject({ retry: 'enabled', reassess: 'disabled', note: 'No model is active' });
  });
  it('is hidden for non-reviewers and on the reviewer\'s own expense', () => {
    expect(mlActions(mlFailed, { canAct: false, modelAvailable: true })).toEqual({ retry: 'hidden', reassess: 'hidden' });
  });
});
