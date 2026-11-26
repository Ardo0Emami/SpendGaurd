# SpendGuard AI — API Specification

**Status:** 1.0 (Design Baseline) · **Version:** 1.0 · **Date:** 2026-11-25
**Refines:** [01-Architecture-Overview.md](01-Architecture-Overview.md) (canonical; section 12 decisions D1-D18 are binding). **This document owns the wire contract** (paths, DTO fields, HTTP statuses, error codes, ack codes, headers); semantic owners are linked per code in section 2.1.
**Related:** [03 Backend](03-Backend-Component-Design.md) · [04 Data Model](04-Data-Model.md) · [05 Security](05-Security-and-Tenancy.md) (permission codes, 404/403 policy) · [06 Policy](06-Policy-Engine-and-Duplicate-Detection.md) · [07 Workflow](07-Expense-Lifecycle-and-Review-Workflow.md) · [08 ML](08-ML-Pipeline-and-Inference.md) · [09 LLM](09-LLM-Explanation-Design.md)

Contents: 1 conventions · 2 errors · 3 endpoints · 4 key payloads · 5 ML service contract · 6 versioning and OpenAPI · 7 assumptions.

---

## 1. Conventions

### 1.1 Basics
| Topic | Rule |
|---|---|
| Base path | `/api/v1`. Tenant-scoped resources: `/api/v1/tenants/{tenantId}/...`. Platform-only: `/api/v1/platform/...`. Self/session: `/api/v1/auth/...`, `/api/v1/me`. |
| Media type | Requests and responses `application/json; charset=utf-8`; errors `application/problem+json`. Other request types -> `415`. |
| Naming | JSON properties `camelCase`; enum values `UPPER_SNAKE_CASE` exactly as in doc 01 (`NEEDS_CLARIFICATION`, `POSSIBLE_DUPLICATE`, ...); path segments `kebab-case`. |
| IDs | UUID (v7) strings. Malformed UUID in a path -> `404 RESOURCE_NOT_FOUND` (not 400, to avoid probing). |
| Money | Object `{"amount": "350.00", "currency": "CAD"}`. `amount` is a **decimal string** (never a JSON number), regex `^-?\d{1,15}(\.\d{1,4})?$`; scale must not exceed the currency's ISO-4217 minor units (CAD 2, JPY 0, BHD 3). Server returns amounts with the full currency scale (`"350.00"`). Negative values appear only in derived fields (none in MVP). No FX, no conversion. |
| Dates | Calendar dates `YYYY-MM-DD` (transaction date, policy `effectiveFrom`; interpreted in the tenant time zone). Timestamps ISO-8601 UTC with `Z` and millisecond precision, e.g. `2026-11-25T14:03:11.482Z`. |
| Countries / currencies | ISO-3166 alpha-2 uppercase; ISO-4217 uppercase. |
| Nulls | Absent optional fields are returned as `null` (stable shape); in requests, omitted = not provided. `PUT` replaces; `PATCH` (JSON merge semantics limited to listed fields) updates. |
| Unknown request fields | Rejected (`400 MALFORMED_REQUEST`), see 05 section 10. Server-owned fields are never accepted. |
| Authentication | Cookie `SG_SESSION` + header `X-XSRF-TOKEN` on non-safe methods. Prime with `GET /api/v1/auth/csrf`. |
| Authorization | Permission code per endpoint (doc 05 section 6.3, owner of permissions). `Visible-first` 404/403 policy (doc 05 section 9). |
| Safe methods | `GET` never mutates state. Commands that are not CRUD use `POST` on an action sub-resource (`/submit`, `/publish`, `/suspend`). |

### 1.2 Headers
| Header | Direction | Meaning |
|---|---|---|
| `X-Correlation-Id` | request (optional) / response (always) | Format `^[A-Za-z0-9-]{8,64}$`; generated (UUID) when absent/invalid; propagated to ML and written to logs/audit. Also returned in every problem body. |
| `Idempotency-Key` | request | UUID-like string 16-64 chars. **Required** (`400 IDEMPOTENCY_KEY_REQUIRED`) on the operations `SUBMIT` (`submit`), `ML_RETRY` (ML `retry`), `ML_REASSESS` (ML `reassessments`); **optional but honoured** on `CREATE_EXPENSE` (expense creation). **Explanation requests take no idempotency key** (D6; supersedes R9 for explanations). Contract (D6, owned by this section): (1) scope = (tenant, user, operation, key), so the same key under another operation or user is a different scope and never conflicts; (2) `request_hash` = SHA-256(canonical {operation, path params, body}); (3) retention 24 h in `idempotency_record` ([04](04-Data-Model.md)); (4) same scope + same hash -> the stored status/body is replayed with `Idempotent-Replayed: true`, no second side effect; (5) same scope + different hash -> `422 IDEMPOTENCY_KEY_REUSED`; (6) authentication, tenant filter (membership and tenant ACTIVE) and permission are **re-checked before any replay**, so a replay never bypasses access revocation; (7) in-flight duplicate -> the second request blocks briefly and then replays, or returns `409 IDEMPOTENCY_IN_PROGRESS` (+ `Retry-After: 1`); (8) error responses are **not stored** (a retry after an error re-executes); (9) a **different** key on an already-applied business command is not a replay: the normal guards apply (`409`, e.g. `INVALID_STATE_TRANSITION`, `ML_ASSESSMENT_NOT_RETRYABLE`). Business-level idempotency also holds independent of the header: submitting an already submitted current revision returns the existing result, never a second revision (AC-04.3). **Explanations, documented limits (D6):** duplicates are absorbed by the `evidence_snapshot_hash` cache and in-process single-flight; duplicate provider calls (and therefore provider billing) remain possible on client retries, multiple API instances or crashes. |
| `Idempotent-Replayed` | response | `true` only when a stored response is replayed (contract above); absent otherwise. |
| `Retry-After` | response | On `429`, `503`, idempotency in progress. |
| `Cache-Control: no-store` | response | All `/api/**`. |
| `Deprecation`, `Sunset` | response | Reserved for deprecation policy (section 6). |

### 1.3 Optimistic concurrency (decision)
**`expectedVersion` in the request body + `version` in resources** (consistent with ADR-010); **no ETag / If-Match** (one mechanism only).
- Every mutable resource (expense, membership, org unit, category, policy draft version, policy, tenant, model version) exposes `version`: an **opaque string** (R1; for `expense` the base64 of the SQL Server `rowversion`). Clients never parse, compare or increment it; they only echo it back as `expectedVersion` (string).
- Commands that depend on current state (`PUT` edit, `submit`, `decisions`, membership/role/org-unit/policy changes, `publish`, `activate`) **require** `expectedVersion`; mismatch -> `409 STALE_VERSION` with the current `version` string in the problem body extension `currentVersion`.
- Reads return `version`; list items include it.
- Review decisions additionally carry `revisionNo`; if it is not the current revision -> `409 REVISION_NOT_CURRENT` (the only code for this condition, D18). Review decisions also carry `evidenceToken` (3.6, D1); mismatch -> `409 EVIDENCE_CHANGED`. Decision protocol semantics: [07](07-Expense-Lifecycle-and-Review-Workflow.md).

### 1.4 Pagination, sorting, filtering
- **Offset pagination for business lists:** `?page=0&size=20` (0-based, default size 20, max 100 -> larger values are clamped to 100 and reported in `size`). Response envelope:
  ```json
  { "items": [ ... ], "page": 0, "size": 20, "totalItems": 137, "totalPages": 7 }
  ```
- **Cursor pagination for audit events and attempt logs (append-only, large, time-ordered):** `?limit=50&cursor=<opaque>` (limit max 200); response `{ "items": [...], "nextCursor": "…" | null }`. Cursor is opaque, signed (HMAC with an ephemeral key; invalid -> `400 INVALID_CURSOR`), and encodes `(occurredAt, id)` so results are stable while new events arrive.
- **Sorting:** `?sort=field,direction` (`asc`/`desc`; repeatable up to 2). Fields are **allow-listed per endpoint**; unknown field -> `400 INVALID_SORT`. Every sort has an implicit tiebreaker `id` for determinism.
- **Filtering:** explicit query parameters per endpoint, validated; enumerations accept comma-separated values (`status=SUBMITTED,NEEDS_CLARIFICATION`). Date ranges are inclusive `...From`/`...To` in tenant-local dates; timestamp ranges `from`/`to` in UTC. Unknown parameters are rejected with `400 UNKNOWN_PARAMETER` (catches typos silently widening a filter). Filtering by ids of foreign tenants simply yields empty results.
- Total counts are exact for business lists; the audit cursor endpoints omit totals.

### 1.5 Status codes
`200` read/command result · `201` created (+ `Location`) · `202` accepted for asynchronous work (none in MVP; ML scoring is reported inside the submit result) · `204` no body · `400` malformed request · `401` unauthenticated · `403` forbidden · `404` not found/not visible · `409` state/version/uniqueness conflict · `413` body too large · `415` media type · `422` semantic validation · `429` throttled · `500` unexpected · `503` dependency/saturation. Server deadlines and client timeouts are owned by [03 section 16.1](03-Backend-Component-Design.md): the explanation endpoint (35 s application deadline, gateway 75 s, SPA 90 s) is the only endpoint with a deadline above 10 s; a gateway `504` is possible there.

---

## 2. Error model (RFC 9457 `application/problem+json`)

```json
{
  "type": "https://spendguard.example/problems/stale-version",
  "title": "The resource was modified by someone else",
  "status": 409,
  "code": "STALE_VERSION",
  "detail": "The expected version is no longer current.",
  "instance": "/api/v1/tenants/7c9e.../expenses/3f2a.../decisions",
  "correlationId": "e6b1c9f0-4a1b-4e57-9d34-0e7a3d0f5a11",
  "timestamp": "2026-11-25T14:03:11.482Z",
  "currentVersion": "AAAAAAAAB9E="
}
```

- `type`: stable URI `https://spendguard.example/problems/{code-in-kebab-case}` (a documentation anchor, not necessarily resolvable). `code`: **stable machine-readable** `UPPER_SNAKE_CASE` — clients branch on `code`, never on `title`/`detail`. `detail` is human-readable, English, free of internals, never includes other tenants' data, stack traces or SQL.
- Validation errors add `errors`:
  ```json
  {
    "type": "https://spendguard.example/problems/validation-failed", "title": "Validation failed", "status": 422,
    "code": "VALIDATION_FAILED", "correlationId": "…", "timestamp": "…", "instance": "…",
    "errors": [
      { "field": "amount.amount", "code": "INVALID_SCALE", "message": "CAD allows at most 2 decimal places.", "rejectedValue": "350.001" },
      { "field": "transactionDate", "code": "DATE_IN_FUTURE", "message": "Transaction date cannot be after 2026-11-25 (tenant local date)." }
    ]
  }
  ```
  `rejectedValue` is included only for non-sensitive scalars and is omitted for free-text fields. Field error codes: `REQUIRED`, `TOO_LONG`, `TOO_SHORT`, `INVALID_FORMAT`, `INVALID_ENUM`, `NOT_POSITIVE`, `OUT_OF_RANGE`, `INVALID_SCALE`, `UNSUPPORTED_CURRENCY`, `DATE_IN_FUTURE`, `INVALID_DATE`, `UNKNOWN_REFERENCE`, `NOT_UNIQUE`, `INVALID_RULE`, `WEAK_PASSWORD`, `PASSWORD_REUSED`.
- `422 ACKNOWLEDGEMENT_REQUIRED` problem bodies add `requiredAcknowledgements` (the full server-computed required set) and `missingAcknowledgements` (required minus acknowledged). Ack codes are owned by this document (D9; algorithm in [07 section 6](07-Expense-Lifecycle-and-Review-Workflow.md)); exactly five exist: `POLICY_VIOLATION`, `ASSESSMENT_INCOMPLETE`, `POSSIBLE_DUPLICATE`, `ELEVATED_ML_RISK`, `ASSESSMENT_UNAVAILABLE`.
- `409 EVIDENCE_CHANGED` problem bodies add `currentEvidenceToken`. A blank decision `reason` -> `422 VALIDATION_FAILED` with field error `REQUIRED` on `reason` (D18).
- `500` bodies contain only `code: INTERNAL_ERROR` and `correlationId`.

### 2.1 Error code catalogue

| HTTP | Code | When | Semantic owner |
|---|---|---|---|
| 400 | `MALFORMED_REQUEST` | Invalid JSON, unknown/forbidden property (incl. mass-assignment attempts), wrong type, missing body | 05 section 10 |
| 400 | `UNKNOWN_PARAMETER` | Unknown query parameter | 10 |
| 400 | `INVALID_SORT` | Sort field not allow-listed | 10 |
| 400 | `INVALID_CURSOR` | Cursor tampered/expired | 10 |
| 400 | `IDEMPOTENCY_KEY_REQUIRED` | Missing key on `SUBMIT`, `ML_RETRY`, `ML_REASSESS` | 10 section 1.2 |
| 400 | `INVALID_IDEMPOTENCY_KEY` | Key format invalid | 10 section 1.2 |
| 401 | `AUTHENTICATION_REQUIRED` | No/invalid session (also `EXISTING_ACCOUNT` redemption without a session) | 05 section 3 |
| 401 | `SESSION_EXPIRED` | Idle or absolute timeout | 05 section 3.5 |
| 401 | `INVALID_CREDENTIALS` | Login failure (generic) | 05 section 3.4 |
| 401 | `INVALID_TOKEN` | Bootstrap or credential-reset token wrong, used or expired (generic). **Not used for invitations** (`INVITATION_INVALID`) | 05 sections 3.7, 3.8 |
| 403 | `ACCESS_DENIED` | Visible resource, missing permission (incl. employee on evidence summary, D10; non-reviewer ML retry/reassess, D11; in-flight explanation after access revoked, D15) | 05 sections 6, 9 |
| 403 | `CSRF_TOKEN_INVALID` | Missing/invalid CSRF token | 05 section 4 |
| 403 | `TENANT_SUSPENDED` | Member of suspended tenant (also an in-flight explanation request whose tenant was suspended, D15) | 05 section 5 |
| 403 | `SELF_REVIEW_FORBIDDEN` | Reviewer is the expense owner (`user_id`): decisions, clarification, feedback, explanation requests, ML retry/reassessment | 05 HC1 |
| 403 | `SCOPE_EXCEEDED` | Attempt to grant/act beyond administrative scope | 05 section 7 |
| 404 | `RESOURCE_NOT_FOUND` | Missing, foreign-tenant, invisible, malformed id, closed bootstrap (also an in-flight explanation request whose membership was deactivated, D15) | 05 section 9 |
| 405 | `METHOD_NOT_ALLOWED` | | 10 |
| 413 | `PAYLOAD_TOO_LARGE` | Body > 1 MiB | 05 section 10 |
| 415 | `UNSUPPORTED_MEDIA_TYPE` | Not JSON | 10 |
| 409 | `STALE_VERSION` | `expectedVersion` mismatch (includes losing a concurrent decision race) | 07 |
| 409 | `REVISION_NOT_CURRENT` | Decision or explanation request (feedback is allowed on any revision) targets a superseded revision where the operation needs the current one (the only code for this condition, D18) | 07 |
| 409 | `EVIDENCE_CHANGED` | Decision `evidenceToken` differs from the token recomputed under the revision lock; no decision, no state change; client re-reads `GET .../assessments` and decides again (D1) | 07 (protocol), 03 (lock) |
| 409 | `INVALID_STATE_TRANSITION` | Action not allowed in the current state (decide on APPROVED, edit SUBMITTED, second decision on a revision, reissue/revoke on a non-`INVITED` membership) | 07 |
| 409 | `DUPLICATE_RESOURCE` | Unique constraint (tenant slug, membership for the same email in the tenant, category code, org unit name under parent, policy name) | 04 |
| 409 | `FEEDBACK_ALREADY_RECORDED` | Feedback for the same (assessment, reviewer) already exists; feedback is immutable (D17) | 07 (workflow), 04 (indexes) |
| 409 | `IDEMPOTENCY_IN_PROGRESS` | Same key still executing | 10 section 1.2 |
| 409 | `LAST_TENANT_ADMIN` | Would leave tenant without active admin | 05 section 7 |
| 409 | `LAST_PLATFORM_ADMIN` | Would leave platform without admin | 05 section 7 |
| 409 | `POLICY_VERSION_OVERLAP` | Outcome of the **concurrent-publish race**: two publishes of the same policy with the same `effectiveFrom` pass the sequential check, and the loser violates the unique `(policy_id, effective_from)` constraint (decided; sequential cases yield `POLICY_EFFECTIVE_DATE_NOT_AFTER_LATEST`) | 06 |
| 409 | `POLICY_EFFECTIVE_DATE_NOT_AFTER_LATEST` | Publish with `effectiveFrom` not strictly after the latest published version of the policy (D18) | 06 |
| 409 | `POLICY_EFFECTIVE_DATE_IN_PAST` | Publish with `effectiveFrom` before the tenant-local current date (D18) | 06 |
| 409 | `POLICY_DRAFT_EXISTS` | Create a draft while the policy already has an open draft (D18) | 06 |
| 409 | `POLICY_VERSION_NOT_DRAFT` | Publish of a version that is not `DRAFT` (D18) | 06 |
| 409 | `POLICY_VERSION_IMMUTABLE` | Edit/delete of a published version | 06 |
| 409 | `POLICY_VERSION_EMPTY` | Publish with zero rules | 06 |
| 409 | `ORG_UNIT_NOT_EMPTY` | Delete unit with members or children | 04 |
| 409 | `ORG_UNIT_CYCLE` | Move would create a cycle | 04 |
| 409 | `CATEGORY_IN_USE` | Delete (instead of deactivate) a used category | 04 |
| 409 | `ML_ASSESSMENT_IN_PROGRESS` | Retry or reassess while the active assessment is `PENDING` (D14) | 07 (workflow), 08 (status) |
| 409 | `ML_ASSESSMENT_NOT_RETRYABLE` | Retry on an assessment that is `SUCCEEDED` or `UNAVAILABLE` with `INSUFFICIENT_HISTORY` (reassess is allowed) (D14) | 08 |
| 409 | `NO_ACTIVE_MODEL` | Retry of a `NO_ACTIVE_MODEL` assessment, or reassess without `modelVersionId`, while no model is `ACTIVE` (D14) | 08 |
| 409 | `MODEL_VERIFICATION_FAILED` | ML service `verify` failed (hash/compatibility/smoke score), on activate or on reassess with a `REGISTERED` model; nothing changed | 08 section 5.2 |
| 409 | `MODEL_NOT_ACTIVATABLE` | Model state does not allow the action (activate a `RETIRED`/unknown model; reassess with a `RETIRED` or unknown version) | 08 |
| 409 | `EXPENSE_NOT_SUBMITTED` | Reviewer operation on a never-submitted draft revision | 07 |
| 422 | `VALIDATION_FAILED` | Field-level validation (with `errors[]`), incl. blank decision `reason` (D18) | 10 section 2 |
| 422 | `ACKNOWLEDGEMENT_REQUIRED` | Approve/decision lacks required acknowledgement | 07 |
| 422 | `IDEMPOTENCY_KEY_REUSED` | Key reused with different payload | 10 section 1.2 |
| 422 | `INVITATION_INVALID` | **Single generic failure** of `POST /auth/invitations/redeem`: unknown, used, expired, revoked, reissued, locked, wrong mode, email mismatch, account already exists (`NEW_ACCOUNT`), no matching session account (`EXISTING_ACCOUNT`). Password-policy violations on a **valid** token are `422 VALIDATION_FAILED` `WEAK_PASSWORD`, returned only after the token check passed | 05 section 3.7 |
| 429 | `LOGIN_RATE_LIMITED` | Login throttled (with `Retry-After`) | 05 section 3.6 |
| 429 | `EXPLANATION_RATE_LIMITED` | Per-user, per-tenant or concurrency limit on explanation requests, before any provider call, no row stored (`Retry-After`) | 09 section 9 |
| 429 | `EXPLANATION_BUDGET_EXCEEDED` | Per-tenant daily token budget exhausted | 09 section 9 |
| 429 | `RATE_LIMITED` | General gateway/per-user limits on all other endpoints | 03 |
| 500 | `INTERNAL_ERROR` | Unexpected | 10 |
| 503 | `BOOTSTRAP_BUSY` | Bootstrap applock not acquired within 10 s (nothing written; retry) | 05 section 3.8 |
| 503 | `SERVICE_UNAVAILABLE` | Saturation (e.g. password hashing semaphore), DB unavailable | 03 |

Removed by decisions: `DELETE` expense and the tenant credential-reset endpoint (D13, D5), hence no related codes. AI dependency failures are **not** API errors: ML and LLM outcomes appear inside resource bodies as statuses (`FAILED`, `UNAVAILABLE`, `WITHHELD`), keeping submission and review functional (AC-06.6).

---

## 3. Endpoint catalogue

Legend: **Perm** = permission code from [05 section 6.3](05-Security-and-Tenancy.md); `-` = authentication only. `IK` = `Idempotency-Key` required, `ev` = `expectedVersion` required in body. Every `/tenants/{tenantId}/...` endpoint additionally implies the TenantAccessFilter (membership ACTIVE, tenant ACTIVE) and may return `401/403 TENANT_SUSPENDED/404`; these are omitted from status lists. Paths below omit the prefix `/api/v1`; `{t}` = `/tenants/{tenantId}`.

### 3.1 Auth and session
| Method | Path | Perm | Request | Success | Errors |
|---|---|---|---|---|---|
| GET | `/auth/csrf` | none (public) | - | 204 + `XSRF-TOKEN` cookie | - |
| POST | `/auth/bootstrap` | none (public, while no platform admin exists) | `{token, displayName, password}` | 201 `UserSummary` | 401 `INVALID_TOKEN`, 404 (closed), 422, 503 `BOOTSTRAP_BUSY` |
| POST | `/auth/login` | none (public) | `{email, password}` | 200 `MeResponse` + `Set-Cookie` | 401 `INVALID_CREDENTIALS`, 429 `LOGIN_RATE_LIMITED`, 503 |
| POST | `/auth/logout` | - | - | 204 | - |
| POST | `/auth/invitations/redeem` | none (public; `EXISTING_ACCOUNT` additionally requires a session) | `NEW_ACCOUNT`: `{mode:"NEW_ACCOUNT", token, password, displayName}`; `EXISTING_ACCOUNT`: `{mode:"EXISTING_ACCOUNT", token, consent:true}` | 200 `MeResponse` (`NEW_ACCOUNT`: new session; `EXISTING_ACCOUNT`: session id rotated; membership becomes `ACTIVE`) | 422 `INVITATION_INVALID` (the only failure code for any token/mode/email/account problem), 401 `AUTHENTICATION_REQUIRED` (`EXISTING_ACCOUNT` without session, evaluated before the token), 429 `LOGIN_RATE_LIMITED` |
| POST | `/auth/credential-reset/redeem` | none (public) | `{token, newPassword}` (token from platform credential reset or platform-admin creation) | 204; all sessions of the user invalidated | 401 `INVALID_TOKEN`, 422 `WEAK_PASSWORD` |
| GET | `/me` | - | - | 200 `MeResponse` (user, `isPlatformAdmin`, memberships with tenant status and roles) | 401 |
| POST | `/me/password` | - | `{currentPassword, newPassword}` | 204 (all other sessions revoked, current session id rotated) | 401 `INVALID_CREDENTIALS`, 422 `WEAK_PASSWORD`/`PASSWORD_REUSED` |
| GET | `{t}/me` | `TENANT_VIEW` | - | 200 `{tenant, membership, roles[], permissions[]}` (permissions for UI gating only) | 404, 403 |

### 3.2 Platform: tenants, platform admins, model registry, ops
| Method | Path | Perm | Request | Success | Errors |
|---|---|---|---|---|---|
| GET | `/platform/tenants` | `TENANT_LIFECYCLE_MANAGE` | `?status&q&page&size&sort` | 200 page of `TenantSummary` (metadata only) | - |
| POST | `/platform/tenants` | same | `{slug, displayName, defaultCurrency, timeZone, initialAdmin:{email, displayName}}` (`timeZone` immutable afterwards, D18) | 201 `TenantDetail` + `initialAdmin: {membershipId, invitation: InvitationToken}` (same invitation mechanism as 3.3: `INVITED` `TENANT_ADMIN` membership, one-time token shown once, identical shape whether or not an account with that email exists, D5) | 409 `DUPLICATE_RESOURCE` (slug), 422 |
| GET | `/platform/tenants/{tenantId}` | same | - | 200 `TenantDetail` incl. `status`, `version`, `createdAt`, `suspendedAt` | 404 |
| PATCH | `/platform/tenants/{tenantId}` | same | `{displayName, expectedVersion}` (`slug`, `defaultCurrency`, `timeZone` immutable; sending them -> `400 MALFORMED_REQUEST`, D18) | 200 | 409 `STALE_VERSION`, 422 |
| POST | `/platform/tenants/{tenantId}/suspend` | same | `{reason, expectedVersion}` | 200 `TenantDetail` | 409 `INVALID_STATE_TRANSITION` |
| POST | `/platform/tenants/{tenantId}/activate` | same | `{expectedVersion}` | 200 | 409 `INVALID_STATE_TRANSITION` |
| GET | `/platform/admins` | `PLATFORM_ADMIN_MANAGE` | - | 200 list | - |
| POST | `/platform/admins` | same | `{email, displayName}` | 201 `{userId, email, displayName, credentialSetup: {token, expiresAt}}`: one-time credential-setup token, shown once, 256-bit, hash stored, valid 72 h, redeemed at `/auth/credential-reset/redeem`. Decided (B11): platform admins have no tenant membership, so the tenant invitation does not apply; acceptable because platform admins are globally trusted | 409 `DUPLICATE_RESOURCE` (email already a platform admin) |
| DELETE | `/platform/admins/{userId}` | same | - | 204 | 409 `LAST_PLATFORM_ADMIN` |
| POST | `/platform/users/{userId}/credential-reset` | `PLATFORM_ADMIN_MANAGE` | - | 200 `{token}` (one-time, shown once, redeemed at `/auth/credential-reset/redeem`); **invalidates all sessions and all outstanding invitation/reset tokens of the user** (D5). The only credential-reset endpoint; the tenant-scoped one was removed | 404 |
| GET | `/platform/models` | `MODEL_VIEW` | `?status` | 200 list of `ModelVersion` | - |
| POST | `/platform/models` | `MODEL_REGISTRY_MANAGE` | `{version, sha256, threshold, featureSchemaVersion, artifactUri, metadata}` | 201 `ModelVersion` (`REGISTERED`) | 409 `DUPLICATE_RESOURCE`, 422 |
| GET | `/platform/models/{modelVersionId}` | `MODEL_VIEW` | - | 200 incl. evaluation metadata | 404 |
| POST | `/platform/models/{modelVersionId}/activate` | `MODEL_REGISTRY_MANAGE` | `{expectedVersion}` | 200 (previous `ACTIVE` becomes `RETIRED`; historical assessments unchanged; Core API verifies the ML service lists the artifact with the same SHA-256 first) | 409 `MODEL_NOT_ACTIVATABLE` |
| POST | `/platform/models/{modelVersionId}/retire` | same | `{expectedVersion}` | 200 | 409 |
| GET | `/platform/ops/overview` | `PLATFORM_OPS_VIEW` | `?from&to` | 200 aggregates only: tenant counts by status, inference attempts by status, latency percentiles, LLM attempts by status. **No financial or per-tenant record data.** | - |

### 3.3 Tenant administration: org units, employee grades, memberships, categories
| Method | Path | Perm | Request | Success | Errors |
|---|---|---|---|---|---|
| GET | `{t}` | `TENANT_VIEW` | - | 200 `TenantSummary` | - |
| GET | `{t}/org-units` | `ORGUNIT_VIEW` | `?parentId&page&size` (or `?tree=true` for the full tree) | 200 | - |
| POST | `{t}/org-units` | `ORGUNIT_MANAGE` | `{name, parentId?}` | 201 `OrgUnit` | 409 `DUPLICATE_RESOURCE`, 422 |
| GET | `{t}/org-units/{orgUnitId}` | `ORGUNIT_VIEW` | - | 200 | 404 |
| PUT | `{t}/org-units/{orgUnitId}` | `ORGUNIT_MANAGE` | `{name, parentId?, expectedVersion}` | 200 | 409 `ORG_UNIT_CYCLE`/`STALE_VERSION` |
| DELETE | `{t}/org-units/{orgUnitId}` | `ORGUNIT_MANAGE` | - | 204 | 409 `ORG_UNIT_NOT_EMPTY` |
| GET | `{t}/employee-roles` | `CATEGORY_VIEW` | - | 200 list of grades (`STAFF`, `MANAGER`, `EXECUTIVE`, ...) | - |
| PUT | `{t}/employee-roles` | `ORGUNIT_MANAGE` | `{codes:[...], expectedVersion}` (removal refused while referenced by memberships or rules) | 200 | 409 `CATEGORY_IN_USE` |
| GET | `{t}/memberships` | `MEMBERSHIP_VIEW` | `?status=INVITED,ACTIVE,DEACTIVATED&role&orgUnitId&q&page&size&sort` | 200 (reviewers get a name-only directory projection; `INVITED` memberships carry no token and no account information) | - |
| POST | `{t}/invitations` | `MEMBERSHIP_MANAGE` | `{email, displayName, orgUnitId?, employeeRole, roles:["EMPLOYEE", ...]}` | 201 `Invitation`: `{membershipId, status:"INVITED", email, expiresAt, invitation:{token, expiresAt}}`. Creates an `INVITED` membership only; **never creates or links an account**; the response **always** contains a one-time token, with identical shape whether or not an account with that email exists (D5); token shown once | 409 `DUPLICATE_RESOURCE` (membership for that email already exists in this tenant), 422, 403 `SCOPE_EXCEEDED` |
| POST | `{t}/invitations/{membershipId}/reissue` | `MEMBERSHIP_MANAGE` | `{expectedVersion}` | 201 `Invitation` with a new one-time token; the previous token is invalidated immediately | 409 `INVALID_STATE_TRANSITION` (membership not `INVITED`) / `STALE_VERSION`, 404 |
| POST | `{t}/invitations/{membershipId}/revoke` | `MEMBERSHIP_MANAGE` | `{expectedVersion}` | 204; outstanding token invalidated (membership stays `INVITED` without a valid token until reissued or deactivated) | 409 `INVALID_STATE_TRANSITION`, 404 |
| GET | `{t}/memberships/{membershipId}` | `MEMBERSHIP_VIEW` | - | 200 | 404 |
| PATCH | `{t}/memberships/{membershipId}` | `MEMBERSHIP_MANAGE` | `{orgUnitId?, employeeRole?, displayName?, expectedVersion}` | 200 | 409 `STALE_VERSION` |
| PUT | `{t}/memberships/{membershipId}/roles` | `ROLE_ASSIGN` | `{roles:["REVIEWER","EMPLOYEE"], expectedVersion}` (closed enum; full replacement) | 200 | 409 `LAST_TENANT_ADMIN`, 422 (unknown role incl. `PLATFORM_ADMIN`) |
| POST | `{t}/memberships/{membershipId}/deactivate` | `MEMBERSHIP_MANAGE` | `{reason?, expectedVersion}` | 200 (takes effect on next request; deactivating an `INVITED` membership also revokes its outstanding invitation token) | 409 `LAST_TENANT_ADMIN` |
| POST | `{t}/memberships/{membershipId}/activate` | `MEMBERSHIP_MANAGE` | `{expectedVersion}` | 200 | 409 |
| GET | `{t}/categories` | `CATEGORY_VIEW` | `?active` | 200 | - |
| POST | `{t}/categories` | `CATEGORY_MANAGE` | `{code, displayName}` (`^[A-Z][A-Z0-9_]{1,39}$`) | 201 | 409 |
| PUT | `{t}/categories/{categoryId}` | `CATEGORY_MANAGE` | `{displayName, active, expectedVersion}` | 200 | 409 |


Audit actions (names owned by [07 section 9.2](07-Expense-Lifecycle-and-Review-Workflow.md), used verbatim): issue `INVITATION_ISSUED` (+ `MEMBERSHIP_CREATED`), reissue `INVITATION_REISSUED`, revoke and revocation by deactivation `INVITATION_REVOKED`, successful redeem `INVITATION_REDEEMED`, every failed redeem `INVITATION_REDEMPTION_FAILED` (outcome `FAILURE`, locked after 5 failures), deactivate/reactivate `MEMBERSHIP_DEACTIVATED`/`MEMBERSHIP_REACTIVATED`, role changes `ROLE_GRANTED`/`ROLE_REVOKED`. Tokens are never audited.

`InvitationToken`: `{token, expiresAt}`; 256-bit random, shown once, valid 72 h, single use, never retrievable again, handed by the admin to the invitee out of band (trusted-delivery limitation: [05 section 3.7](05-Security-and-Tenancy.md)). Redemption rules and threat analysis are owned by 05; the SPA reads the token from the URL **fragment** and sends it in the POST body only.

### 3.4 Policies
| Method | Path | Perm | Request | Success | Errors |
|---|---|---|---|---|---|
| GET | `{t}/policies` | `POLICY_VIEW` | `?page&size` | 200 (non-admin: only policies having a published version) | - |
| POST | `{t}/policies` | `POLICY_MANAGE` | `{name, description?}` | 201 | 409 |
| GET | `{t}/policies/{policyId}` | `POLICY_VIEW` | - | 200 incl. version list summary | 404 |
| PATCH | `{t}/policies/{policyId}` | `POLICY_MANAGE` | `{name?, description?, expectedVersion}` | 200 | 409 |
| GET | `{t}/policies/{policyId}/versions` | `POLICY_VIEW` | `?status` | 200 (non-admins see `PUBLISHED` only) | - |
| POST | `{t}/policies/{policyId}/versions` | `POLICY_MANAGE` | `{effectiveFrom, copyFromVersionId?}` creates a `DRAFT` | 201 | 409 `POLICY_DRAFT_EXISTS`, 422 |
| GET | `{t}/policies/{policyId}/versions/{versionId}` | `POLICY_VIEW` | - | 200 with all rules | 404 |
| PUT | `{t}/policies/{policyId}/versions/{versionId}` | `POLICY_MANAGE` | `{effectiveFrom, rules:[RuleInput...], expectedVersion}` — **full replacement of a DRAFT** | 200 | 409 `POLICY_VERSION_IMMUTABLE`, 422 `INVALID_RULE` |
| POST | `{t}/policies/{policyId}/versions/{versionId}/rules` | `POLICY_MANAGE` | `RuleInput` | 201 | 409 immutable, 422 |
| PUT | `{t}/policies/{policyId}/versions/{versionId}/rules/{ruleId}` | `POLICY_MANAGE` | `RuleInput + expectedVersion` | 200 | same |
| DELETE | `{t}/policies/{policyId}/versions/{versionId}/rules/{ruleId}` | `POLICY_MANAGE` | - | 204 | same |
| DELETE | `{t}/policies/{policyId}/versions/{versionId}` | `POLICY_MANAGE` | - (DRAFT only) | 204 | 409 `POLICY_VERSION_IMMUTABLE` |
| POST | `{t}/policies/{policyId}/versions/{versionId}/publish` | `POLICY_PUBLISH` | `{expectedVersion}` | 200 (status `PUBLISHED`, immutable, `publishedAt/By`) | 409 `POLICY_VERSION_NOT_DRAFT`/`POLICY_EFFECTIVE_DATE_NOT_AFTER_LATEST`/`POLICY_EFFECTIVE_DATE_IN_PAST`/`POLICY_VERSION_EMPTY`/`POLICY_VERSION_OVERLAP`/`STALE_VERSION` (publish rules owned by [06](06-Policy-Engine-and-Duplicate-Detection.md)) |

`RuleInput`: `{ "category": "HOTEL"|null, "country": "CA"|null, "employeeRole": "STAFF"|null, "orgUnitId": uuid|null, "limit": {"amount":"350.00","currency":"CAD"} }` (null = any). Validation: positive limit, supported currency, scale, category/grade/org unit exist in tenant, no two identical rules in the version. Semantics in [06](06-Policy-Engine-and-Duplicate-Detection.md).

### 3.5 Expenses, drafts, revisions
| Method | Path | Perm | Request | Success | Errors |
|---|---|---|---|---|---|
| POST | `{t}/expenses` | `EXPENSE_CREATE` | `CreateExpenseRequest` (IK optional) | 201 `Expense` (`DRAFT`, revision 1 working) | 422 |
| GET | `{t}/expenses` | `EXPENSE_READ_OWN` or `EXPENSE_READ_ANY` | `?scope=mine\|all` (default `mine`; `all` needs `EXPENSE_READ_ANY` else 403) `&status&category&transactionDateFrom&transactionDateTo&employeeMembershipId&amountMin&amountMax&hasViolation&possibleDuplicate&riskLevel&q&page&size&sort` (sort: `transactionDate`, `submittedAt`, `amount`, `status`, `updatedAt`) | 200 page of `ExpenseListItem` (drafts of others never included) | 400 |
| GET | `{t}/expenses/{expenseId}` | owner or `EXPENSE_READ_ANY` | - | 200 `Expense` with `currentRevision`, status, `version`; employee view filtered per HC7 | 404 |
| PUT | `{t}/expenses/{expenseId}` | `EXPENSE_EDIT_OWN` | `UpdateExpenseRequest` (`expectedVersion`); allowed only in `DRAFT` and `NEEDS_CLARIFICATION` (the latter opens/edits a new working revision N+1 copied from N on first edit) | 200 | 409 `INVALID_STATE_TRANSITION`/`STALE_VERSION`, 422 |
| POST | `{t}/expenses/{expenseId}/submit` | `EXPENSE_SUBMIT_OWN` | `{expectedVersion}`; **IK required** | 200 `SubmitResponse` (status `SUBMITTED`, policy and duplicate assessments, ML `PENDING`) | 409 state/stale, 422 validation (nothing persisted, AC-04.2) |
| GET | `{t}/expenses/{expenseId}/history` | `HISTORY_READ_OWN` (owner) or `HISTORY_READ` (reviewer) | `?cursor&limit` | 200 `WorkflowHistory` (4.6; **workflow history**, D12 read model 1; oldest first): revision submissions (frozen time), status transitions, decisions with type and reason, clarification question and the employee's response. **Per-role content (07 section 10):** owner EMPLOYEE gets no duplicate, ML or explanation content; REVIEWER additionally gets `assessmentSummary` per revision (policy overall, duplicate status, ML status and risk level; no scores, features or matches). Never emails of other users; AUDITOR and TENANT_ADMIN get `403 ACCESS_DENIED`. Semantics owned by [07](07-Expense-Lifecycle-and-Review-Workflow.md). Not the audit journey (3.9) | 404 |
| GET | `{t}/expenses/{expenseId}/revisions` | owner or `EXPENSE_READ_ANY` | - | 200 list of revision summaries | 404 |
| GET | `{t}/expenses/{expenseId}/revisions/{revisionNo}` | same | - | 200 full revision (frozen fields, snapshot of org unit/grade, `submittedAt`) | 404 (also for the owner-only working revision when caller is not owner) |

### 3.6 Assessments
All under `{t}/expenses/{expenseId}/revisions/{revisionNo}/assessments`. Read perm: `ASSESSMENT_READ` (reviewer, auditor); owner gets only `ASSESSMENT_READ_OWN` -> policy part (employees never see duplicate matches, ML scores or explanations). Exactly **one active ML assessment per revision** (D14); superseded rows are retained and listed with `isActive=false`.

**ML status semantics (owner [08](08-ML-Pipeline-and-Inference.md)):** `PENDING` queued/in flight; `SUCCEEDED` valid score (may carry `qualifiers`); `FAILED` ML service reached but returned an error/invalid result for this input; `UNAVAILABLE` infrastructure, unusable/missing artifact, `INSUFFICIENT_HISTORY` or `NO_ACTIVE_MODEL` (then `modelVersion` is `null`). `score` is `null` unless `SUCCEEDED`. **Retry/reassess action matrix (D14):** `PENDING` -> both `409 ML_ASSESSMENT_IN_PROGRESS`; `SUCCEEDED` -> retry `409 ML_ASSESSMENT_NOT_RETRYABLE`, reassess allowed; `FAILED` or retryable `UNAVAILABLE` -> retry (same row, pinned model) or reassess; `UNAVAILABLE`/`INSUFFICIENT_HISTORY` -> retry `409 ML_ASSESSMENT_NOT_RETRYABLE`, reassess allowed; `UNAVAILABLE`/`NO_ACTIVE_MODEL` -> retry pins the current ACTIVE model, else `409 NO_ACTIVE_MODEL`. Error codes are owned by [08 sections 5.3.1 and 6.3](08-ML-Pipeline-and-Inference.md) (matrix identical in [07 section 12](07-Expense-Lifecycle-and-Review-Workflow.md)); `INSUFFICIENT_HISTORY` is a non-retryable cause (history is fixed at `as_of`), so retry on it is always `409 ML_ASSESSMENT_NOT_RETRYABLE` and only reassess helps. Retry and reassess are **REVIEWER only and never on the reviewer's own expense** (D11; `403 ACCESS_DENIED` for other roles, `403 SELF_REVIEW_FORBIDDEN` for own), allowed on any frozen revision regardless of expense status, and never change a decision.
| Method | Path | Perm | Request | Success | Errors |
|---|---|---|---|---|---|
| GET | `/assessments` | `ASSESSMENT_READ` | - | 200 `AssessmentBundle`: `{policy, duplicate, ml, evidenceToken}` for the revision (`ml` = the active assessment). **`evidenceToken`** = SHA-256 over the canonical list of (assessment id, status, risk level) of the revision's active assessments (D1); echoed in the decision request. Token semantics: [07](07-Expense-Lifecycle-and-Review-Workflow.md) | 404 |
| GET | `/assessments/policy` | `ASSESSMENT_READ` / `ASSESSMENT_READ_OWN` | - | 200 `PolicyAssessment`: `overall`, `incomplete`, `reasons`, `policyVersion{id, policyId, effectiveFrom}`, `ruleResults[]` (rule snapshot, limit, `outcome`, `excess`) | 404 |
| GET | `/assessments/duplicate` | `ASSESSMENT_READ` | - | 200 `DuplicateAssessment`: `status`, `matchType`, `matches[{expenseId, revisionNo, ...}]` (same tenant only) | 404 |
| GET | `/assessments/ml` | `ASSESSMENT_READ` | `?includeAttempts=true` | 200 list of `MlAssessment` (the one active row and superseded rows; each with `status`, `score`, `riskLevel`, `threshold`, `qualified`, `qualifiers`, `modelVersion`, `signals`, `isActive`, `supersededBy`, `errorCode`, `generation`, `retryable`, `attempts[]`; `retryable` is the derived answer of the retry column of the matrix below, so clients need not re-implement it) | 404 |
| POST | `/assessments/ml/{mlAssessmentId}/retry` | `ASSESSMENT_RETRY` | - ; **IK required** (`ML_RETRY`) | 200 `MlAssessment` (same row re-queued `PENDING`, `generation+1`, pinned model; a `NO_ACTIVE_MODEL` row pins the current ACTIVE model). Audit `ML_RETRY_REQUESTED` | 409 `ML_ASSESSMENT_IN_PROGRESS`/`ML_ASSESSMENT_NOT_RETRYABLE`/`NO_ACTIVE_MODEL`, 403 `ACCESS_DENIED`/`SELF_REVIEW_FORBIDDEN` |
| POST | `/assessments/ml/reassessments` | `ASSESSMENT_RETRY` | `{modelVersionId?}` (default: the ACTIVE model; otherwise an explicitly selected `ACTIVE` or verified `REGISTERED` version); **IK required** (`ML_REASSESS`) | 201 new `MlAssessment` `PENDING`; the previous active row is superseded (`isActive=false`, `supersededBy`) in the same transaction. Audit `ML_REASSESS_REQUESTED` | 409 `ML_ASSESSMENT_IN_PROGRESS`/`NO_ACTIVE_MODEL`/`MODEL_NOT_ACTIVATABLE` (retired/unknown)/`MODEL_VERIFICATION_FAILED`, 403 `ACCESS_DENIED`/`SELF_REVIEW_FORBIDDEN` |
| GET | `{t}/ml-assessments/{mlAssessmentId}/attempts` | `ASSESSMENT_READ` | cursor | 200 attempts (status, latency, `errorCode`, timestamps) | 404 |

Policy and duplicate assessments are computed once per revision during submit and are immutable. Re-evaluating them requires a new revision; there is no endpoint that overwrites them (AC-05.5).

### 3.7 Review queue, decisions, feedback
| Method | Path | Perm | Request | Success | Errors |
|---|---|---|---|---|---|
| GET | `{t}/review-queue` | `REVIEW_QUEUE_VIEW` | `?status=SUBMITTED` (default) `&category&transactionDateFrom&transactionDateTo&hasViolation&possibleDuplicate&riskLevel&mlStatus&employeeMembershipId&amountMin&amountMax&page&size&sort` (sort: `submittedAt` default asc, `amount`, `transactionDate`, `riskScore`) | 200 page of `ReviewQueueItem` with compact signals: `policy.overall/incomplete`, `duplicate.status`, `ml.status/riskLevel/score` (unavailable score is `null`, never 0). The reviewer's own expenses are excluded. | - |
| POST | `{t}/expenses/{expenseId}/decisions` | `REVIEW_DECIDE` | `DecisionRequest` (**one decision per revision**; a second -> `409 INVALID_STATE_TRANSITION`). **`evidenceToken` required** (from `GET .../assessments`); `viewedExplanationId?` optional, must belong to the revision | 201 `Decision` incl. `observedEvidence` + new expense `version`/`status` | 403 `SELF_REVIEW_FORBIDDEN`, 409 `STALE_VERSION`/`REVISION_NOT_CURRENT`/`EVIDENCE_CHANGED`/`INVALID_STATE_TRANSITION`, 422 `ACKNOWLEDGEMENT_REQUIRED`/`VALIDATION_FAILED` (blank `reason`, missing `evidenceToken`, unknown `viewedExplanationId`) |
| GET | `{t}/expenses/{expenseId}/decisions` | `DECISION_READ` | - | 200 decisions across all revisions (owner sees decision, reason, clarification request only) | 404 |
| POST | `{t}/expenses/{expenseId}/revisions/{revisionNo}/feedback` | `FEEDBACK_WRITE` | `{items:[{signal:"POLICY"\|"DUPLICATE"\|"ML", usefulness:"USEFUL"\|"NOT_USEFUL"\|"INCONCLUSIVE", comment?}]}` | 201 `Feedback[]` (records actor, time, assessment ids and `modelVersion`). **Feedback is immutable; identity = (referenced assessment, reviewer)**; nothing supersedes anything | 403 self-review, 409 `FEEDBACK_ALREADY_RECORDED` (duplicate for that assessment and reviewer; the whole request is rejected and nothing is stored), 409 revision not submitted, 422 |
| GET | `{t}/expenses/{expenseId}/revisions/{revisionNo}/feedback` | `FEEDBACK_READ` | - | 200 | 404 |

Audit actions ([07 section 9.2](07-Expense-Lifecycle-and-Review-Workflow.md), verbatim): successful decision `EXPENSE_APPROVED` / `EXPENSE_REJECTED` / `CLARIFICATION_REQUESTED` (each carries the observed evidence); self-review attempt `DECISION_DENIED`; `STALE_VERSION`, `REVISION_NOT_CURRENT` and `EVIDENCE_CHANGED` attempts `DECISION_CONFLICT` (outcome `CONFLICT`); missing acknowledgements `ACKNOWLEDGEMENT_MISSING`; feedback `REVIEW_FEEDBACK_RECORDED`.

Feedback is independent of the decision (AC-06.7) and is never a fraud label.

### 3.8 Explanations and evidence summary
| Method | Path | Perm | Request | Success | Errors |
|---|---|---|---|---|---|
| GET | `{t}/expenses/{expenseId}/revisions/{revisionNo}/evidence-summary` | `EVIDENCE_READ` (REVIEWER, AUDITOR; **not EMPLOYEE**, D10) | - | 200 deterministic `EvidenceSummary` built on demand from stored assessments with the same fact templates as the AI explanation ([09 section 3.5.1](09-LLM-Explanation-Design.md); always available, no external dependency; each fact has an `evidenceRef`) | 403 `ACCESS_DENIED` (employee), 404 |
| POST | `{t}/expenses/{expenseId}/revisions/{revisionNo}/explanations` | `EXPLANATION_GENERATE` (**REVIEWER only**, not own expense; AUDITOR and TENANT_ADMIN get `403 ACCESS_DENIED`) | empty body or `{}`; **no Idempotency-Key** (D6; a header, if sent, is ignored); **no `regenerate` flag** (unknown fields are `400 MALFORMED_REQUEST`) | **201** new `Explanation` with `status` `GENERATED`, `WITHHELD` or `UNAVAILABLE` (provider and validation failures are resource states, not HTTP errors). **200** with the existing row when a `GENERATED` row with the same cache key (tenant, expense, revision, `evidenceSnapshotHash`, `promptVersion`, provider and model) exists: no provider call. `WITHHELD`/`UNAVAILABLE` are never cached, so a new request retries. When the evidence changed or a new revision exists the hash differs, so the same call produces a new row (the UI's "Regenerate"). **In-flight access revocation (D15):** if tenant, membership or permission is no longer valid when the final persistence transaction runs, the output is discarded, the row is stored `UNAVAILABLE` with reason `ACCESS_REVOKED_DURING_GENERATION`, and the caller receives the normal `403`/`404`, never the content | 403 `SELF_REVIEW_FORBIDDEN`/`ACCESS_DENIED`/`TENANT_SUSPENDED`, 404, 409 `REVISION_NOT_CURRENT` (not the latest submitted revision), 429 `EXPLANATION_RATE_LIMITED`/`EXPLANATION_BUDGET_EXCEEDED` |
| GET | `{t}/expenses/{expenseId}/revisions/{revisionNo}/explanations` | `EXPLANATION_READ` (REVIEWER, AUDITOR) | - | 200 `{items:[Explanation]}` of **all** rows of the revision, newest first (rows are insert-only; non-current rows are returned with `stale`/`staleReason`) | 404 |
| GET | `{t}/expenses/{expenseId}/revisions/{revisionNo}/explanations/current` | `EXPLANATION_READ` | - | 200 the derived current explanation (below) | 404 if none |
| GET | `{t}/explanations/{explanationId}` | `EXPLANATION_READ` | - | 200 `Explanation` | 404 |

Audit actions ([07 section 9.2](07-Expense-Lifecycle-and-Review-Workflow.md); `EXPLANATION_REQUESTED` is written by 09 before the provider call): `EXPLANATION_REQUESTED`, then `EXPLANATION_GENERATED` / `EXPLANATION_WITHHELD` / `EXPLANATION_UNAVAILABLE` (ids, hash, reasons; never text).

**Explanation wire DTO (the one naming, owned here; semantics, closed catalogues and gate in [09](09-LLM-Explanation-Design.md)): section 4.4.** Summary of the contract:
- `status` is `GENERATED`, `WITHHELD` or `UNAVAILABLE`. `GENERATED` carries `summary`, `findings[]`, `recommendedChecks[]`, `limitations[]`; for the other two these four are `null` and `reasons[]` explains. `reasons` is `[]` for `GENERATED`.
- `UNAVAILABLE` reasons (09 section 6.2, verbatim): `PROVIDER_DISABLED`, `MISSING_CREDENTIALS`, `PROVIDER_TIMEOUT`, `PROVIDER_RATE_LIMITED`, `PROVIDER_ERROR`, `PROVIDER_INVALID_RESPONSE`, `PROVIDER_NOT_PERMITTED_FOR_TENANT`, `SNAPSHOT_BUILD_FAILED`, `ACCESS_REVOKED_DURING_GENERATION` (stored, but never returned to the revoked caller; visible to later authorized readers).
- `WITHHELD` reasons (09 section 6.2, verbatim): `NO_TOOL_CALL`, `TRUNCATED_OUTPUT`, `SCHEMA_INVALID`, `UNKNOWN_EVIDENCE_REF`, `FINDING_EVIDENCE_MISMATCH`, `MANDATORY_FINDING_MISSING`, `PRIORITY_BELOW_FLOOR`, `DUPLICATE_FINDING`, `CONFLICT_WITHOUT_DIVERGENCE`, `UNKNOWN_FINDING_TYPE`, `UNKNOWN_CHECK_CODE`, `FREE_TEXT_NUMERIC`, `FREE_TEXT_MARKUP`, `FORBIDDEN_CLAIM`, `POLARITY_CONTRADICTION`. `validationReport` (`{passed, checks:[{id:"G1".."G9", passed, detail}]}`; `detail` is a fixed server phrase, never model text) is returned to every reader; the **raw model output** is returned only in `rawOutput` and **only to AUDITOR** (permission `EXPLANATION_RAW_READ`, 05); for every other reader `rawOutput` is `null`. TENANT_ADMIN has no financial access and no explanation access at all.
- **Derived currentness, no `isCurrent` and no stored flag (D4):** `current = status GENERATED AND latest GENERATED row of the expense's latest submitted revision AND evidenceSnapshotHash equals the hash recomputed on read from the revision's current persisted assessments`; `stale = status GENERATED AND NOT current`; `staleReason` is `REVISION_SUPERSEDED` (a newer submitted revision exists), `EVIDENCE_CHANGED` (assessment completed, retried or reassessed after generation) or `null`. `WITHHELD` and `UNAVAILABLE` rows have `current=false`, `stale=false`, `staleReason=null`. Concurrent identical generations may leave two `GENERATED` rows with the same hash; only the latest is `current`.
- Rows are insert-only; a changed assessment or a new revision only changes the derived flags (older explanations stay retrievable with their `revisionNo`, shown with a stale marker).


### 3.9 Audit
| Method | Path | Perm | Request | Success | Errors |
|---|---|---|---|---|---|
| GET | `{t}/audit-events` | `AUDIT_READ_ADMIN` (TENANT_ADMIN: server restricts `resourceType` to the administrative set, other values -> empty) or `AUDIT_READ_ALL` (AUDITOR: all tenant events) | cursor `?limit&cursor&from&to&resourceType&resourceId&action&actorId&outcome&correlationId` | 200 `{items:[AuditEvent], nextCursor}` (newest first; `before`/`after` redacted per 05 section 13). The **administrative audit endpoint** for TENANT_ADMIN (D12 read model 3) | 403 |
| GET | `{t}/expenses/{expenseId}/audit-events` | `AUDIT_READ_ALL` (**AUDITOR only**; not TENANT_ADMIN, not REVIEWER) | cursor, `?revisionNo` | 200 the **expense journey** (D12 read model 2), oldest first: submission, assessments, decisions, explanations, feedback, superseded revisions (AC-11.1/11.4). Owners and reviewers use `GET {t}/expenses/{expenseId}/history` | 403, 404 |

There is no write, update or delete endpoint for audit events (AC-11.2).

### 3.10 Monitoring
| Method | Path | Perm | Request | Success | Errors |
|---|---|---|---|---|---|
| GET | `{t}/models` | `MODEL_VIEW` | - | 200 active model and registered/retired history (no artifact paths) | - |
| GET | `{t}/monitoring/summary` | `MONITORING_VIEW` | `?from&to&modelVersion&bucket=day\|hour&feedbackAsOf` (`feedbackAsOf` default = request time, echoed in the response) | 200 `MonitoringSummary` (payload in 4.5; metric definitions owned by [08 section 7](08-ML-Pipeline-and-Inference.md), D16) | 422 invalid range (to < from, > 366 days) |
| GET | `{t}/monitoring/drift` | `MONITORING_VIEW` | `?modelVersion&from&to` | 200 the `drift` object of 4.5 with per-feature and score PSI and bin detail, or `status: "INSUFFICIENT_DATA"` (reference is the model's stored validation distribution, 08 section 7.3) | - |
| GET | `{t}/monitoring/inference-attempts` | `MONITORING_VIEW` | cursor `?status&modelVersion&from&to` | 200 attempts with `expenseId`, `revisionNo`, `errorCode`, `latencyMs` (traceability of failures to the affected expense, AC-N03) | - |

### 3.11 Operational (not versioned, not in the OpenAPI business contract)
`GET /actuator/health/liveness` and `/readiness` (public via gateway only if explicitly allowed; return `{"status":"UP"}` without detail). All other actuator endpoints are bound to the management port, not routed by the gateway.

---

## 4. Key payloads (examples)

### 4.1 Create expense — `POST /api/v1/tenants/{tenantId}/expenses`
Request (server derives `tenantId`, owner membership, status; extra fields are rejected):
```json
{
  "transactionDate": "2026-11-20",
  "category": "HOTEL",
  "merchant": "  Fairmont  Royal York ",
  "amount": { "amount": "680.00", "currency": "CAD" },
  "country": "CA",
  "description": "Client workshop, 2 nights",
  "receiptRef": "RCPT-2026-1120-0042"
}
```
Response `201` (`Location: /api/v1/tenants/{tenantId}/expenses/{expenseId}`):
```json
{
  "id": "0192c4a1-7b1e-7c3a-9a55-3f0b3d1c2e10",
  "status": "DRAFT",
  "version": "AAAAAAAAB9A=",
  "employeeMembershipId": "0192c49f-1111-7000-8000-000000000001",
  "currentRevisionNo": 1,
  "currentRevision": {
    "revisionNo": 1,
    "state": "DRAFT",
    "transactionDate": "2026-11-20",
    "category": "HOTEL",
    "merchant": "  Fairmont  Royal York ",
    "merchantNormalized": "fairmont royal york",
    "amount": { "amount": "680.00", "currency": "CAD" },
    "country": "CA",
    "description": "Client workshop, 2 nights",
    "receiptRef": "RCPT-2026-1120-0042",
    "submittedAt": null
  },
  "createdAt": "2026-11-25T14:03:11.482Z",
  "updatedAt": "2026-11-25T14:03:11.482Z"
}
```
Drafts are saved with lenient validation (type/format only); the full rule set (required fields, positive amount, scale, currency, no future date) is enforced on submit (AC-04.2).

### 4.2 Submit — `POST .../expenses/{expenseId}/submit`
Headers: `Idempotency-Key: 5b1f2c3e-9d0a-4e61-8c6f-7a2d4b9e0c11`, `X-XSRF-TOKEN`. Body: `{"expectedVersion": "AAAAAAAAB9A="}`.
Response `200`:
```json
{
  "expense": { "id": "0192c4a1-7b1e-7c3a-9a55-3f0b3d1c2e10", "status": "SUBMITTED", "version": "AAAAAAAAB9E=", "currentRevisionNo": 1 },
  "revisionNo": 1,
  "submittedAt": "2026-11-25T14:05:40.120Z",
  "assessments": {
    "policy": {
      "overall": "VIOLATION",
      "incomplete": false,
      "reasons": [],
      "policyVersion": { "id": "0192c4b0-0000-7000-8000-0000000000a1", "policyId": "0192c4b0-0000-7000-8000-0000000000a0", "effectiveFrom": "2026-01-01" },
      "ruleResults": [
        {
          "ruleId": "0192c4b0-0000-7000-8000-0000000000b1",
          "ruleSnapshot": { "category": "HOTEL", "country": null, "employeeRole": null, "orgUnitId": null },
          "limit": { "amount": "350.00", "currency": "CAD" },
          "expenseAmount": { "amount": "680.00", "currency": "CAD" },
          "outcome": "EXCEEDS_LIMIT",
          "excess": { "amount": "330.00", "currency": "CAD" }
        }
      ]
    },
    "duplicate": { "status": "NO_MATCH", "matchType": null, "matches": [] },
    "ml": { "id": "0192c4c2-0000-7000-8000-0000000000c1", "status": "PENDING", "score": null, "riskLevel": null, "threshold": null, "qualified": false, "qualifiers": [], "modelVersion": "iforest-2026.11.1", "attempts": [] }
  }
}
```
Replay with the same key (same tenant, user, operation, payload) returns the same body and `Idempotent-Replayed: true` (section 1.2). After ML completes, `GET .../assessments/ml` shows `SUCCEEDED` with score or `FAILED`/`UNAVAILABLE` with `errorCode`; `score` is `null` unless `SUCCEEDED` (never `0`).

### 4.3 Review decision — `POST .../expenses/{expenseId}/decisions`
Request:
```json
{
  "decision": "APPROVE",
  "revisionNo": 1,
  "expectedVersion": "AAAAAAAAB9E=",
  "evidenceToken": "sha256:3c9a1f0e7d52b8c4a6e1f9d03b7c2a58e4d1b6f09a3c7e25d8b4f1a60c9e7d32",
  "viewedExplanationId": "0192c4e0-0000-7000-8000-0000000000f1",
  "reason": "Approved by exception: client workshop pre-authorised by VP, see ticket 4471.",
  "acknowledgedSignals": ["POLICY_VIOLATION"],
  "assessmentRefs": {
    "policyAssessmentId": "0192c4b1-0000-7000-8000-0000000000d1",
    "duplicateAssessmentId": "0192c4b1-0000-7000-8000-0000000000d2",
    "mlAssessmentId": "0192c4c2-0000-7000-8000-0000000000c1"
  }
}
```
`decision`: `APPROVE|REJECT|REQUEST_CLARIFICATION`; `evidenceToken` is **required** (returned by `GET .../assessments`; mismatch -> `409 EVIDENCE_CHANGED`, nothing recorded); `viewedExplanationId` is optional and must identify an explanation of this revision; `reason` is mandatory (1-2000 chars, not blank; blank -> `422 VALIDATION_FAILED`) for every decision; `acknowledgedSignals` is required **only** for `decision=APPROVE` (not for `REJECT`/`REQUEST_CLARIFICATION`) and must then include **every** applicable value of `POLICY_VIOLATION`, `POSSIBLE_DUPLICATE`, `ELEVATED_ML_RISK`, `ASSESSMENT_INCOMPLETE`, `ASSESSMENT_UNAVAILABLE` (ML `PENDING/FAILED/UNAVAILABLE` or policy `NOT_EVALUATED`/`incomplete` map to the last two); `assessmentRefs` is optional (server resolves and stores the actual referenced ids for the revision; if supplied they must match the current ones). Response `201`:
```json
{
  "id": "0192c4d0-0000-7000-8000-0000000000e1",
  "expenseId": "0192c4a1-7b1e-7c3a-9a55-3f0b3d1c2e10",
  "revisionNo": 1,
  "decision": "APPROVE",
  "reason": "Approved by exception: client workshop pre-authorised by VP, see ticket 4471.",
  "acknowledgedSignals": ["POLICY_VIOLATION"],
  "decidedBy": { "membershipId": "0192c49f-2222-7000-8000-000000000002", "displayName": "R. Reviewer" },
  "decidedAt": "2026-11-25T14:12:03.004Z",
  "policyAssessmentId": "0192c4b1-0000-7000-8000-0000000000d1",
  "duplicateAssessmentId": "0192c4b1-0000-7000-8000-0000000000d2",
  "mlAssessmentId": "0192c4c2-0000-7000-8000-0000000000c1",
  "observedEvidence": {
    "evidenceToken": "sha256:3c9a1f0e7d52b8c4a6e1f9d03b7c2a58e4d1b6f09a3c7e25d8b4f1a60c9e7d32",
    "assessments": [
      { "assessmentId": "0192c4b1-0000-7000-8000-0000000000d1", "type": "POLICY", "status": "VIOLATION", "riskLevel": null },
      { "assessmentId": "0192c4b1-0000-7000-8000-0000000000d2", "type": "DUPLICATE", "status": "NO_MATCH", "riskLevel": null },
      { "assessmentId": "0192c4c2-0000-7000-8000-0000000000c1", "type": "ML", "status": "SUCCEEDED", "riskLevel": "LOW" }
    ],
    "viewedExplanationId": "0192c4e0-0000-7000-8000-0000000000f1"
  },
  "expense": { "status": "APPROVED", "version": "AAAAAAAAB9I=" }
}
```
Missing acknowledgement:
```json
{ "type": "https://spendguard.example/problems/acknowledgement-required", "title": "Acknowledgement required", "status": 422,
  "code": "ACKNOWLEDGEMENT_REQUIRED", "correlationId": "…", "timestamp": "…", "instance": "…",
  "requiredAcknowledgements": ["POLICY_VIOLATION", "ASSESSMENT_UNAVAILABLE"],
  "missingAcknowledgements": ["ASSESSMENT_UNAVAILABLE"] }
```
A losing concurrent decision returns `409 STALE_VERSION` (or `INVALID_STATE_TRANSITION` if the winner already finalized and the loser re-read the new version). If ML evidence for the revision changed after the reviewer loaded the bundle (retry, reassessment or ML completion), the response is `409 EVIDENCE_CHANGED` with `currentEvidenceToken`; the reviewer re-reads and decides again. `observedEvidence` echoes the immutable `review_decision.observed_evidence_json` ([07](07-Expense-Lifecycle-and-Review-Workflow.md), [04](04-Data-Model.md)).

### 4.4 Explanation (D3, D4) - `POST .../revisions/1/explanations` response (also the item shape of the GET endpoints)
```json
{
  "id": "0192c4e0-0000-7000-8000-0000000000f1",
  "expenseId": "0192c4a1-7b1e-7c3a-9a55-3f0b3d1c2e10",
  "revisionNo": 1,
  "status": "GENERATED",
  "current": true,
  "stale": false,
  "staleReason": null,
  "reasons": [],
  "aiGenerated": true,
  "label": "AI-generated, advisory",
  "evidenceSnapshotHash": "sha256:8f14e45fceea167a5a36dedd4bea2543...",
  "promptVersion": "expl-v2",
  "templateVersion": "fact-templates-v1",
  "provider": "claude",
  "modelId": "claude-sonnet-5-5",
  "createdAt": "2026-11-25T14:08:22.730Z",
  "summary": "The hotel expense is above the applicable limit, and the machine-learning assessment is not available.",
  "findings": [
    { "type": "POLICY_LIMIT_EXCEEDED", "priority": "HIGH", "evidenceRefs": ["POL-1"],
      "fact": "HOTEL expense of CAD 680.00 exceeds the CAD 350.00 limit of rule 'Travel / HOTEL' by CAD 330.00.",
      "note": "Check whether an exception applies." },
    { "type": "NO_DUPLICATE_FOUND", "priority": "LOW", "evidenceRefs": ["DUP-0"],
      "fact": "The duplicate check found no matching submitted expense.", "note": null },
    { "type": "ML_NOT_AVAILABLE", "priority": "MEDIUM", "evidenceRefs": ["ML-0"],
      "fact": "The ML risk assessment is not available (status UNAVAILABLE, reason NO_ACTIVE_MODEL).", "note": null }
  ],
  "recommendedChecks": [
    { "code": "CHECK_POLICY_APPLICABILITY", "refs": ["POL-0", "POL-1"], "note": null,
      "text": "Check whether the policy rule applies to this expense." },
    { "code": "VERIFY_RECEIPT", "refs": ["FACT-amount"], "note": "Reference was supplied by the employee.",
      "text": "Compare the receipt with the stated amount and date." }
  ],
  "limitations": [
    { "code": "ADVISORY_ONLY", "text": "…fixed server-rendered wording…" },
    { "code": "EVIDENCE_INCOMPLETE", "text": "…fixed server-rendered wording…" }
  ],
  "validationReport": { "passed": true, "checks": [ { "id": "G1", "passed": true, "detail": "…" }, { "id": "G2", "passed": true, "detail": "…" } ] },
  "rawOutput": null,
  "deterministicSummaryUrl": "/api/v1/tenants/{tenantId}/expenses/0192c4a1-7b1e-7c3a-9a55-3f0b3d1c2e10/revisions/1/evidence-summary"
}
```
Field rules (names fixed here; 09 and 11 use them verbatim):
- `fact` is **rendered deterministically by the server** from the stored snapshot and `templateVersion` (09 section 4.4.2) and is the authoritative sentence; it is never model text and is not stored. `summary` and the `note` fields are the only model-authored free text (bounded, no digits, currency codes or dates, screened by the gate, labelled AI-generated, displayed after the facts). `text` of checks and limitations is fixed server wording.
- `findings[].type` and `recommendedChecks[].code` come from the closed catalogues of 09 sections 4.4.1 and 4.4.3 (no approve, reject or pay value exists); `limitations[].code` from 09 section 4.4.4. `priority` is `HIGH`, `MEDIUM` or `LOW` (09 section 4.3). `evidenceRefs` / `refs` are snapshot evidence ids (`POL-0`, `POL-n`, `DUP-0`, `DUP-m`, `ML-0`, `ML-1`, `ML-m`, `FACT-*`, `REV-1`, pattern `^(POL|DUP|ML|FACT|REV)-[A-Za-z0-9]+$`, 09 section 3.2). Findings are ordered by priority then evidence order.
- `current`, `stale`, `staleReason` are derived (3.8, D4); there is no `isCurrent`. `aiGenerated` is always `true`; for the `fake` provider `label` is `"Test provider (template output)"`.
- `WITHHELD`/`UNAVAILABLE`: `summary`, `findings`, `recommendedChecks`, `limitations` are `null`; `reasons` lists the codes of 3.8; `deterministicSummaryUrl` remains the content to show. A `WITHHELD` body carries e.g. `"reasons": ["FINDING_EVIDENCE_MISMATCH"]`, `"validationReport": {"passed": false, "checks": [{"id": "G3", "passed": false, "detail": "A finding contradicts the cited evidence outcome."}, ...]}`, and `"rawOutput"` is `null` except for AUDITOR (then the stored raw model output object, for diagnosis only, never rendered as content).
- Evidence-summary items (`EvidenceSummary`) use the same `fact` sentences and `evidenceRef` ids.


### 4.5 Monitoring (D16) - `GET .../monitoring/summary?from=2026-11-01&to=2026-11-25&modelVersion=iforest-2026.11.1`
Field names follow [08 section 7](08-ML-Pipeline-and-Inference.md) (definitions owned there). `from`/`to` are half-open `[from,to)`; counts and rates use the names below; every rate is an object `{value, status, numerator, denominator}` so a zero denominator is `null` + `UNAVAILABLE`, never `0`.
```json
{
  "period": { "from": "2026-11-01", "to": "2026-11-25" },
  "modelVersion": "iforest-2026.11.1",
  "cohort": {
    "definition": "ml_assessment rows with status SUCCEEDED and completedAt in [from,to) for this model version, including superseded rows",
    "completedAtFrom": "2026-11-01T00:00:00.000Z",
    "completedAtTo": "2026-11-25T00:00:00.000Z",
    "includesSuperseded": true,
    "size": 398
  },
  "inference": {
    "attemptsTotal": 412, "attemptsSucceeded": 398, "attemptsFailed": 14,
    "errorBreakdown": { "TIMEOUT": 9, "MODEL_LOAD_FAILED": 5 },
    "successRate": { "value": 0.966, "status": "OK", "numerator": 398, "denominator": 412 },
    "assessmentsByStatus": { "PENDING": 2, "SUCCEEDED": 398, "FAILED": 3, "UNAVAILABLE": 4 },
    "latencyMs": { "p50": 41, "p95": 118, "p99": null, "max": 640, "sampleSize": 398 },
    "serviceLatencyMs": { "p50": 7, "p95": 22, "max": 90, "sampleSize": 398 }
  },
  "riskDistribution": {
    "basis": "SUCCEEDED_ONLY", "threshold": 0.62,
    "levels": { "LOW": 371, "ELEVATED": 27 },
    "elevatedRate": { "value": 0.0678, "status": "OK", "numerator": 27, "denominator": 398 },
    "qualifiedShare": { "value": 0.05, "status": "OK", "numerator": 20, "denominator": 398 },
    "scoreHistogram": [ { "from": 0.0, "to": 0.1, "count": 88 }, { "from": 0.1, "to": 0.2, "count": 143 } ]
  },
  "feedbackAsOf": "2026-11-25T14:30:00.000Z",
  "feedback": {
    "coverage": { "value": 0.0779, "status": "OK", "numerator": 31, "denominator": 398, "label": "cohort assessments with at least one ML feedback record" },
    "usefulness": {
      "LOW":      { "useful": 20, "notUseful": 1, "usefulRate": { "value": 0.9524, "status": "OK", "numerator": 20, "denominator": 21, "denominatorLabel": "useful+notUseful" } },
      "ELEVATED": { "useful": 7, "notUseful": 3, "usefulRate": { "value": 0.7, "status": "OK", "numerator": 7, "denominator": 10, "denominatorLabel": "useful+notUseful" } }
    },
    "inconclusive": 2,
    "disclaimer": "Reviewer feedback is not verified fraud ground truth, usefulness is not model accuracy"
  },
  "drift": {
    "metric": "PSI", "status": "STABLE", "score": 0.08, "currentN": 398, "minimumCurrentN": 200,
    "reference": { "split": "validation", "n": 3600 },
    "features": [ { "name": "amount_robust_z_peer", "psi": 0.05, "status": "STABLE" } ],
    "caveat": "Reference is pooled synthetic validation data; PSI is an indication, not an alarm."
  }
}
```
Rules (definitions owned by [08 section 7](08-ML-Pipeline-and-Inference.md)):
- **Cohort** is half-open `[from,to)` on `completedAt`, per model version, including superseded rows; risk distribution, `qualifiedShare`, feedback and drift all use it, whereas `assessmentsByStatus` counts active rows by `createdAt`. `attemptsFailed = attemptsTotal - attemptsSucceeded`; failed or unavailable attempts are excluded from score and latency distributions; policy violations never count as ML outcomes (AC-10.5). `p99` is `null` until `sampleSize >= 100`.
- **Coverage is not usefulness.** `feedback.coverage` = distinct cohort assessments with at least one ML feedback record / cohort size. `usefulRate` per risk level = `useful / (useful + notUseful)` over feedback on cohort assessments of that level; `inconclusive` is reported separately and excluded from the denominator.
- **Zero denominator** (empty cohort, or `useful + notUseful = 0`, or `attemptsTotal = 0`): `{"value": null, "status": "UNAVAILABLE", "numerator": 0, "denominator": 0}` (never `0`); `latencyMs`/`serviceLatencyMs` become `{"status": "UNAVAILABLE"}` when no succeeded attempt exists.
- **`feedbackAsOf`**: only feedback created at or before it is counted; default = request time, always echoed, so the same request with the same `feedbackAsOf` reproduces the same numbers (AC-10.4). Feedback is immutable and unique per (assessment, reviewer), so one reviewer contributes at most one record per assessment.
- **Drift** compares the cohort's `score` and key features with the stored training-validation reference distribution of the model (`metadata.referenceDistribution`), not with a time window. `drift.status` is `STABLE` (PSI < 0.10), `MODERATE_SHIFT` (0.10 to 0.25), `SIGNIFICANT_SHIFT` (> 0.25) or `INSUFFICIENT_DATA` (current n < 200 or reference missing or `n_ref < 1000`; then `score` is `null`, never 0). `GET .../monitoring/drift` returns the same `drift` object with all features and bin detail.
- The `disclaimer` text is fixed and present in every feedback payload.


### 4.6 Other shapes (abridged)
- `MeResponse`: `{ "user": {"id","email","displayName","isPlatformAdmin"}, "memberships": [ {"tenantId","slug","displayName","tenantStatus","membershipId","roles":["REVIEWER"]} ] }`.
- `Invitation`: `{ "membershipId","status":"INVITED","email","expiresAt","invitation": {"token","expiresAt"} }` (token only in the create/reissue response).
- `WorkflowHistory` (`GET {t}/expenses/{id}/history`, D12 read model 1, owner [07 section 10](07-Expense-Lifecycle-and-Review-Workflow.md)): `{ "items": [ {"occurredAt","kind":"REVISION_SUBMITTED|STATUS_CHANGED|DECISION|CLARIFICATION_MESSAGE","revisionNo","fromStatus?","toStatus?","decision?":"APPROVE|REJECT|REQUEST_CLARIFICATION","reason?","message?" (clarification question, or the employee's `clarificationResponse`),"actor":{"displayName"},"assessmentSummary?":{"policy":{"overall","incomplete"},"duplicate":{"status"},"ml":{"status","riskLevel"}}} ], "nextCursor" }`. `assessmentSummary` is present for REVIEWER (`HISTORY_READ`) only and never for the owner EMPLOYEE; no entry ever contains duplicate matches, scores, features or explanation content, or emails.
- `AuditEvent`: (`action` values are exactly the names of [07 section 9.2](07-Expense-Lifecycle-and-Review-Workflow.md), e.g. `INVITATION_ISSUED`, `ML_REASSESS_REQUESTED`, `EXPENSE_APPROVED`) `{ "id","occurredAt","actorType":"USER|SYSTEM","actorId","tenantId","resourceType","resourceId","action","expenseId","revisionNo","outcome":"SUCCESS|DENIED|CONFLICT|FAILURE","before","after","correlationId" }`.
- `ModelVersion`: `{ "id","version","sha256","threshold","featureSchemaVersion","status":"REGISTERED|ACTIVE|RETIRED","metadata":{...},"createdAt","activatedAt" }`.

---

## 5. Internal contract: Core API to ML Inference Service

Not exposed through the gateway; FastAPI `ml-service` on the private network, port **8000** (R14; default `http://ml-service:8000`). Authentication: `Authorization: Bearer <ML_SERVICE_TOKEN>` (R14; `401/403 UNAUTHORIZED` otherwise). Headers: `X-Correlation-Id` (propagated, echoed), `Content-Type: application/json`. Per-attempt timeout is configured in Core API (see [08](08-ML-Pipeline-and-Inference.md)); the service is **tenant-blind** (no tenant id, employee id, names or free text) and keeps no request data. Pydantic models forbid extra fields; body limit 1 MB. Feature computation uses `spendguard_features` (same code as training). **Field names in 5.1 are owned by [08 section 3.4 / 5.3](08-ML-Pipeline-and-Inference.md) and mirrored here verbatim.**

### 5.1 `POST /v1/score`
Request (evidence bundle, schema id `evidence-v1`; `requestId` is excluded from `evidenceHash`):
```json
{
  "requestId": "6f0c1d52-8a3e-4c0b-9a77-1e5d2b7f9c10",
  "modelVersion": "iforest-2026.11.1",
  "expectedSha256": "9b74c9897bac770ffc029102a200c5de...",
  "bundle": {
    "schema": "evidence-v1",
    "featureSchema": "fs-v1",
    "asOf": "2026-11-25T14:05:40Z",
    "expense": {
      "transactionDate": "2026-11-20", "category": "HOTEL",
      "merchantNormalized": "fairmont royal york",
      "amount": "680.00", "currency": "CAD", "country": "CA"
    },
    "employeeHistory": {
      "windowDays": 180, "cap": 300, "truncated": false,
      "rows": [ { "transactionDate": "2026-10-02", "submittedAt": "2026-10-03T09:00:00Z",
                  "category": "HOTEL", "merchantNormalized": "marriott downtown",
                  "amount": "210.00", "currency": "CAD" } ]
    },
    "peerSample": {
      "category": "HOTEL", "currency": "CAD", "windowDays": 365, "cap": 500, "truncated": false,
      "amounts": ["198.00", "231.50"]
    },
    "tenantMerchantStats": { "windowDays": 180, "merchantCount": 3, "totalCount": 1288 }
  }
}
```
- `asOf` = `revision.submitted_at` for initial scoring and reassessment (R4). `employeeHistory`: same tenant and same employee, latest submitted revision per other expense, `submittedAt < asOf`; `peerSample`: same tenant/category/currency, amounts only. Contains no labels, decisions or future data (AC-07.4, ADR-012). Selection and caps: 08 section 3.4. The bundle carries no tenant or employee identifiers, so no pseudonym keys are needed.
- Service-side invariants violated -> `422 INVALID_BUNDLE`.

Response `200`:
```json
{
  "requestId": "6f0c1d52-8a3e-4c0b-9a77-1e5d2b7f9c10",
  "modelVersion": "iforest-2026.11.1",
  "featureSchema": "fs-v1",
  "score": 0.9312,
  "threshold": 0.8800,
  "riskLevel": "ELEVATED",
  "scoreSemantics": "NORMALIZED_RANK",
  "qualified": false,
  "qualifiers": [],
  "features": { "log_amount": 6.5206, "amount_robust_z_peer": 4.12 },
  "signals": [
    { "group": "AMOUNT_VS_PEERS", "contribution": 0.31, "direction": "RAISES_RISK",
      "observations": { "amount": "680.00", "currency": "CAD", "peerMedian": "212.40", "peerCount": 500, "peerPercentile": 0.992 },
      "inference": "Amount is high relative to this tenant's historical HOTEL expenses in CAD." }
  ],
  "evidenceHash": "d41d8cd98f00b204e9800998ecf8427e...",
  "serviceLatencyMs": 7
}
```
- `scoreSemantics` is `NORMALIZED_RANK` or `CLASSIFIER_SCORE_UNCALIBRATED`; the score is never a probability. `signals[].observations` are directly computed facts, `signals[].inference` is the statistical interpretation (FR-08).
- `qualifiers` is a subset of `LOW_PEER_HISTORY`, `LOW_EMPLOYEE_HISTORY`, `LOW_EMPLOYEE_CATEGORY_HISTORY`, `LOW_TENANT_MERCHANT_STATS`, `UNSEEN_CATEGORY`; `qualified=true` still yields `SUCCEEDED` (R3, AC-08.3). Cases that cannot be scored return an error, never score 0.
- `evidenceHash` = SHA-256 over canonical JSON of `bundle`; Core stores it as `ml_assessment.evidence_hash`, with `features_json` and `qualifiers_json`.
- Core API verifies `modelVersion` equals the requested one and `threshold` equals the registry threshold; mismatch -> attempt recorded `FAILED` (`MODEL_METADATA_MISMATCH`) and the result discarded. Core's `MlAssessment` DTO (3.6) exposes `score`, `threshold`, `riskLevel`, `qualified`, `qualifiers`, `signals`, `modelVersion` from this response.

Errors (`application/problem+json` with `code`; mapping to assessment status per R3):
| HTTP | Code | Meaning | Core API handling |
|---|---|---|---|
| 422 | `INVALID_BUNDLE` | Schema/invariant violation | `FAILED`, no retry |
| 422 | `INSUFFICIENT_HISTORY` | Fewer than `MIN_PEER` peer rows | `UNAVAILABLE` (`errorCode=INSUFFICIENT_HISTORY`) |
| 404 | `MODEL_NOT_FOUND` | Version not in store | `UNAVAILABLE` |
| 409 | `MODEL_HASH_MISMATCH` | File hash differs from `expectedSha256`/metadata | `UNAVAILABLE` |
| 409 | `MODEL_INCOMPATIBLE` | Feature schema/library mismatch, unreadable metadata | `UNAVAILABLE` |
| 503 | `MODEL_LOAD_FAILED` | Unpickling/IO error, load timeout | `UNAVAILABLE` |
| 503 | `OVERLOADED` | Concurrency limit | retry with backoff |
| 500 | `INTERNAL_ERROR` | Unexpected | `FAILED` after retries |
| 401/403 | `UNAUTHORIZED` | Bad internal token | `UNAVAILABLE`, alert |
Timeouts/connection errors are recorded by Core as `TIMEOUT`/`CONNECTION_ERROR` -> `UNAVAILABLE` after the retry budget. Retry policy: 07/08 (max 5 attempts for transient errors; no retry for 404/409/422).

### 5.2 `POST /v1/models/{version}/verify` (bearer)
Body `{"expectedSha256": "9b74c9897b..."}`. Loads the artifact, verifies hash and compatibility, runs a smoke score on a built-in fixture bundle. `200 {"status": "OK", "metadata": {...summary}}` or the errors above (`MODEL_NOT_FOUND`, `MODEL_HASH_MISMATCH`, `MODEL_INCOMPATIBLE`, `MODEL_LOAD_FAILED`). Called by Core on `POST /platform/models/{id}/activate`; failure -> `409 MODEL_VERIFICATION_FAILED` and nothing changes.

### 5.3 `GET /v1/models` (bearer) and health
`GET /v1/models` lists versions present in the store and which are loaded (no secrets, no artifact paths): `{"models":[{"version","sha256","featureSchemaVersion","threshold","loaded","verified","problem"?}]}`. `GET /healthz` = liveness (process up); `GET /readyz` = readiness (artifact store mount readable; does not require a model, so ML absence never gates the Core API). Neither is routed by the gateway.

---

## 6. Versioning and OpenAPI

### 6.1 Versioning strategy
- **URI major version** (`/api/v1`). The SPA is served by the same release (same origin, deployed together), so breaking changes are rare; a second major (`/api/v2`) is introduced only for incompatible changes and served side by side for one release with `Deprecation` and `Sunset` headers on v1.
- **Non-breaking (allowed in v1):** new endpoints, new optional request fields, new response properties, new enum values only where documented as "open" (clients must tolerate unknown values in response enums: statuses are treated as closed in the contract but UI shows unknown values as "Unknown"). Removing/renaming fields, changing semantics, tightening validation or making optional fields required are breaking.
- Internal ML contract is versioned by path (`/v1/score`) and `bundle.schema`/`bundle.featureSchema`; the Core API refuses models whose feature schema it does not support.
- Error `code` values are part of the contract: codes are added, never repurposed.

### 6.2 OpenAPI generation (springdoc)
- **Code-first with springdoc-openapi (2.x)**: controllers and command/response DTO records are the source; Bean Validation annotations flow into the schema; `@Operation`/`@ApiResponse` are used only for permission code (custom extension `x-permission`), idempotency header, and problem responses. Reusable components: `ProblemDetail`, `ValidationProblem`, `Money`, `Page*`, parameters `Idempotency-Key`, `X-Correlation-Id`.
- `GroupedOpenApi` per module (`auth`, `platform`, `tenant-admin`, `policy`, `expense`, `assessment`, `review`, `explanation`, `audit`, `monitoring`) plus the merged document at `/v3/api-docs`.
- **Committed artifact:** the Gradle `springdoc-openapi-gradle-plugin` writes `doc/openapi/openapi.yaml` during the build; CI fails if the committed file differs from the generated one (contract drift) and runs `openapi-diff` against the main branch to flag breaking changes.
- **Consumers:** the SPA's RTK Query types are generated from the spec (`openapi-typescript`), the security test generator in 05 (SEC-AUTH-01, SEC-AUTHZ-01) iterates the spec using `x-permission`, and contract tests (Schemathesis/REST Assured) run against it in CI.
- Swagger UI available only in the `local`/`dev` profile (`springdoc.swagger-ui.enabled=false` otherwise); never routed by the gateway in production.
- The ML service uses FastAPI's generated OpenAPI; its spec is committed as `doc/openapi/ml-service.yaml` with the same drift check.

---

## 7. Open points / assumptions

| ID | Assumption / gap | Decision |
|---|---|---|
| B1 | Doc 01 lists decisions endpoint path only as `.../expenses/{id}/decisions` | Adopted exactly; other paths are defined here and are binding for 11/13 |
| B2 | `rowversion` is 8 bytes; JSON numbers lose precision above 2^53 | Resolved by R1: `version` is an opaque string (base64 of rowversion); no numeric semantics |
| B3 | Idempotency storage | Separate `idempotency_record` table; contract in 1.2 (D6); written in the same transaction as the command; detail in 03/04 |
| B4 | Drafts and revisions: doc 01 has `current_revision_no` but not how editing a clarification works | A draft revision (`state: DRAFT`, `submitted_at` NULL) is created on first edit after `NEEDS_CLARIFICATION`; it becomes `state: FROZEN` on submit (revision phases per [07](07-Expense-Lifecycle-and-Review-Workflow.md) §3) |
| B5 | Review queue contents | Own expenses excluded; default status `SUBMITTED`; clarification-pending items are listed by `status=NEEDS_CLARIFICATION` |
| B6 | Explanation generation returns 201 even when `WITHHELD`/`UNAVAILABLE` | Intentional: provider outcome is domain state (AC-09.6); no idempotency key (D6) |
| B7 | Tenant `defaultCurrency`/`timeZone` immutable | Changing them would alter effective-date interpretation of historical assessments (see 05 A10) |
| B8 | Pagination style | Offset for business lists, cursor for audit/attempt logs; revisit if lists exceed ~100k rows |
| B9 | `ML retry` path uses the ml assessment id; `reassessments` supersedes the active assessment | Paths in 3.6 are binding; 08 must use them (R18, D14) |
| B10 | Receipt upload is not an endpoint (reference only, `receiptRef`) | Optional per requirements; could be added as `/receipts` later |
| B11 | Platform-admin creation (`POST /platform/admins`) has no tenant membership to carry an invitation | **Decided (owner):** one-time credential-setup token redeemed at `/auth/credential-reset/redeem`; no tenant membership; acceptable because platform admins are globally trusted. Closed |
| B12 | `POLICY_VERSION_OVERLAP` vs `POLICY_EFFECTIVE_DATE_NOT_AFTER_LATEST` | **Decided:** both kept; `POLICY_VERSION_OVERLAP` is the outcome of the concurrent-publish race on the unique `(policy_id, effective_from)` constraint; the sequential case is `..._NOT_AFTER_LATEST`. Closed |
| B13 | Names and status of `FEEDBACK_ALREADY_RECORDED` (409) and `INVITATION_INVALID` (422) | Chosen here (D17 and D5 give no name); 07/13 use verbatim |
| B14 | `/auth/activate` and tenant `credential-reset` | Removed (D5); replaced by `/auth/invitations/redeem` and `/auth/credential-reset/redeem` |
| B15 | Explanation DTO naming | **Decided here (4.4):** `fact`, `priority` HIGH/MEDIUM/LOW, `evidenceRefs`, `note`, checks `{code, refs, note, text}`, `limitations[{code,text}]`, `current`/`stale`/`staleReason`, `reasons[]`, `validationReport`, `rawOutput` (AUDITOR only). 09 and 11 align to these names |
| B16 | WITHHELD raw output and explanation access | **Decided (owner):** raw output visible to AUDITOR only (`EXPLANATION_RAW_READ`); TENANT_ADMIN has no financial access; `EXPLANATION_READ` REVIEWER and AUDITOR; request REVIEWER only, never own expense; no `regenerate` flag (new evidence yields a new hash and a new row) |

---

## Change log 1.0-rc1

| Decision | Sections changed |
|---|---|
| D1 | 1.3, 2 (EVIDENCE_CHANGED body), 2.1, 3.6 (`evidenceToken` in bundle), 3.7 (decision request), 4.3 (`evidenceToken`, `viewedExplanationId`, `observedEvidence`) |
| D3 / SG-003 | 3.8, 4.4 (structured findings with server-rendered `fact`, `recommendedChecks`, `summary`) |
| D4 | 3.8, 4.4 (`current`/`stale`, no `isCurrent`) |
| D5 | 2.1 (`INVITATION_INVALID`), 3.1 (redeem, credential-reset redeem), 3.2 (initial admin, platform reset), 3.3 (`/invitations` issue/reissue/revoke, tenant credential-reset removed), 4.6, B11, B14 |
| D6 | 1.2 (rewritten, `Idempotent-Replayed`), 3.8 (no key on explanations), 4.2, B3, B6 |
| D9 | 2 (ack code list), 2.1 |
| D10 | 3.8 (evidence summary), 2.1 |
| D11 | 3.6 (action matrix), 2.1 |
| D12 | 3.5 (`/history`), 3.9 (journey AUDITOR only, admin audit), 4.6 |
| D13 | 3.5 (DELETE expense removed) |
| D14 | 3.6, 2.1 (`ML_ASSESSMENT_IN_PROGRESS`, `ML_ASSESSMENT_NOT_RETRYABLE`, `NO_ACTIVE_MODEL`) |
| D15 | 3.8 (explanation request), 2.1 |
| D16 | 3.10, 4.5 |
| D17 | 3.7, 2.1 (`FEEDBACK_ALREADY_RECORDED`) |
| D18 | 1.3, 2.1 (policy publish codes, blank reason), 3.2 (`timeZone` immutable), 3.4, B12 |
| Consistency pass | 1.2 (scope clarification), 2 (`missingAcknowledgements`), 2.1 (`EXPLANATION_RATE_LIMITED`, `EXPLANATION_BUDGET_EXCEEDED`, `POLICY_VERSION_OVERLAP` meaning, `REVISION_NOT_CURRENT`), 3.2 (platform-admin DTO), 3.3 and 3.6 and 3.7 (audit action names from 07), 3.5/4.6 (history content per role), 3.6 (`retryable`, `generation`), 3.8 and 4.4 (explanation DTO rewritten to 09: `fact`, HIGH/MEDIUM/LOW, checks, limitations, 09 reason codes, `staleReason`, `rawOutput`, no `regenerate`, no `includeSuperseded`), 3.10 and 4.5 (08 section 7 names, drift vs stored reference), B11, B12, B15, B16 |
| All | Status/version bumped to 1.0-rc1; error catalogue gained a semantic-owner column |

**1.0:** C1/C2/C3 baseline corrections. C1: `BOOTSTRAP_BUSY` (503) added to the error catalogue and the bootstrap endpoint; C2: timings owned by 03 16.1.
