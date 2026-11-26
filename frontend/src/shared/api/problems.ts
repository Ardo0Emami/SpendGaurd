import type { ApiError } from './types';

export function isApiError(e: unknown): e is ApiError {
  return typeof e === 'object' && e !== null && 'code' in e && 'status' in e && 'title' in e;
}

export function asApiError(e: unknown): ApiError {
  if (isApiError(e)) return e;
  return { status: 0, code: 'UNKNOWN', title: 'Something went wrong', extra: {} };
}

/** Readable messages per problem+json `code` (catalogue: Doc/10 section 2.1). Clients branch on code, never on title. */
const MESSAGES: Record<string, string> = {
  MALFORMED_REQUEST: 'The request was not understood. Reload the page and try again.',
  UNKNOWN_PARAMETER: 'One of the filters is not supported.',
  INVALID_SORT: 'That sort order is not supported.',
  INVALID_CURSOR: 'The list position expired. Reload the list.',
  IDEMPOTENCY_KEY_REQUIRED: 'The request could not be sent safely. Try again.',
  INVALID_IDEMPOTENCY_KEY: 'The request could not be sent safely. Try again.',
  AUTHENTICATION_REQUIRED: 'Please sign in to continue.',
  SESSION_EXPIRED: 'Your session expired. Sign in again.',
  INVALID_CREDENTIALS: 'The email or password is not correct.',
  INVALID_TOKEN: 'This token is not valid. Ask for a new one.',
  ACCESS_DENIED: 'You do not have permission to do this.',
  CSRF_TOKEN_INVALID: 'Your session security token expired. Try again.',
  TENANT_SUSPENDED: 'This workspace is suspended. Contact your platform administrator.',
  SELF_REVIEW_FORBIDDEN: 'You cannot review, decide or request analysis on your own expense.',
  SCOPE_EXCEEDED: 'That change is outside your administrative scope.',
  RESOURCE_NOT_FOUND: 'Not found, or you do not have access.',
  PAYLOAD_TOO_LARGE: 'The request is too large.',
  UNSUPPORTED_MEDIA_TYPE: 'The request format is not supported.',
  STALE_VERSION: 'Someone else changed this item. The latest version has been loaded; review it and try again.',
  REVISION_NOT_CURRENT: 'A newer revision of this expense exists. Reload to see it.',
  EVIDENCE_CHANGED: 'The evidence changed while you were deciding. Review the updated evidence and confirm again.',
  INVALID_STATE_TRANSITION: 'This action is not allowed in the current state. The latest state has been loaded.',
  DUPLICATE_RESOURCE: 'An item with the same unique value already exists.',
  FEEDBACK_ALREADY_RECORDED: 'Feedback was already recorded for this signal. Feedback cannot be changed.',
  IDEMPOTENCY_IN_PROGRESS: 'The same request is still being processed. Waiting for it to finish.',
  IDEMPOTENCY_KEY_REUSED: 'This request key was already used for a different request. Start the action again.',
  LAST_TENANT_ADMIN: 'A workspace must keep at least one active administrator.',
  LAST_PLATFORM_ADMIN: 'The platform must keep at least one administrator.',
  POLICY_VERSION_OVERLAP: 'Another version with the same effective date was published at the same time. Choose a different date.',
  POLICY_EFFECTIVE_DATE_NOT_AFTER_LATEST: 'The effective date must be after the latest published version.',
  POLICY_EFFECTIVE_DATE_IN_PAST: 'The effective date cannot be in the past.',
  POLICY_DRAFT_EXISTS: 'This policy already has an open draft.',
  POLICY_VERSION_NOT_DRAFT: 'Only a draft can be changed or published.',
  POLICY_VERSION_IMMUTABLE: 'Published versions cannot be changed. Create a new draft instead.',
  POLICY_VERSION_EMPTY: 'Add at least one rule before publishing.',
  ORG_UNIT_NOT_EMPTY: 'This unit still has members or sub-units.',
  ORG_UNIT_CYCLE: 'A unit cannot be moved under itself.',
  CATEGORY_IN_USE: 'This category is in use. Deactivate it instead.',
  ML_ASSESSMENT_IN_PROGRESS: 'Scoring is in progress. Try again when it finishes.',
  ML_ASSESSMENT_NOT_RETRYABLE: 'This assessment cannot be retried. Use reassess instead.',
  NO_ACTIVE_MODEL: 'No model is active.',
  MODEL_VERIFICATION_FAILED: 'The model artifact could not be verified. Nothing was changed.',
  MODEL_NOT_ACTIVATABLE: 'This model version cannot be used for that action.',
  EXPENSE_NOT_SUBMITTED: 'This expense has not been submitted yet.',
  NO_CHANGES_ON_RESUBMIT: 'Change at least one field or add a response before resubmitting.',
  VALIDATION_FAILED: 'Some fields need attention.',
  ACKNOWLEDGEMENT_REQUIRED: 'Acknowledge every listed signal before approving.',
  INVITATION_INVALID: 'This invitation link is not valid. Ask your administrator for a new one.',
  LOGIN_RATE_LIMITED: 'Too many sign-in attempts. Wait a moment and try again.',
  EXPLANATION_RATE_LIMITED: 'Too many explanation requests right now. The deterministic evidence summary is still available.',
  EXPLANATION_BUDGET_EXCEEDED: 'The daily AI explanation budget is used up. The deterministic evidence summary is still available.',
  RATE_LIMITED: 'Too many requests. Wait a moment and try again.',
  INTERNAL_ERROR: 'Something went wrong on our side.',
  BOOTSTRAP_BUSY: 'Setup is busy. Try again in a moment.',
  SERVICE_UNAVAILABLE: 'The service is temporarily unavailable. Try again shortly.',
  GATEWAY_TIMEOUT: 'The service took too long to answer. Try again.',
  REQUEST_TIMEOUT: 'The request took too long. Try again.',
  NETWORK_ERROR: 'Could not reach the server. Check your connection and try again.',
  WEAK_PASSWORD: 'That password does not meet the password policy.',
  PASSWORD_REUSED: 'Choose a password you have not used before.',
};

export function messageFor(e: ApiError): string {
  const base = MESSAGES[e.code];
  const retry = e.retryAfter ? ` Retry in ${e.retryAfter} s.` : '';
  if (base) return base + retry;
  return [e.title, e.detail].filter(Boolean).join(': ') + retry;
}

export const fieldErrorMessage = (e: { code: string; message: string }): string => e.message || e.code;
