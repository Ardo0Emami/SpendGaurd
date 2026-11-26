# Frontend wire assumptions (to be matched by the Core API)

Where Doc/10 was silent, the SPA assumes the following. The backend must implement these shapes (or the SPA is adjusted in the same change).

1. List endpoints return `{items, page?, size?, total?}`; the SPA also tolerates a bare array.
2. `GET {t}/employee-roles` → `{codes:[...]}`.
3. `ModelVersion` carries `rowVersion` (opaque) used as `expectedVersion` for activate/retire.
4. Membership row: `{id, status, email, displayName, roles, employeeRole, orgUnitId, version, invitationStatus: VALID|EXPIRED|REVOKED|LOCKED|null}`.
5. `ReviewQueueItem` / `ExpenseListItem` are flat, include `employee:{displayName}`; queue items include `policy`, `duplicate`, `ml` summaries. `Expense` includes `employee:{displayName}`.
6. Evidence summary: `{items:[{evidenceRef, fact}]}`; policy `overall` ∈ `COMPLIANT|VIOLATION|NOT_EVALUATED`; revision `state` ∈ `DRAFT|FROZEN`.
7. Policy detail: `{id, name, description, version, versions:[{id, versionNo, status, effectiveFrom, version, publishedAt, publishedBy, rules[]}]}`; draft save is full-replacement `PUT`.
8. Resubmit sends optional `clarificationResponse` in the submit body (Doc/07 §7).
9. Decision body: `acknowledgedSignals` only for APPROVE; `viewedExplanationId` only when the shown explanation is GENERATED, current and not stale. `Idempotency-Key` sent on submit, ML retry, ML reassess only.
10. Reassess body `{}` or `{modelVersionId}`.
11. Routes `/bootstrap` (token from fragment) and `/credential-reset`; platform admins listed via `GET /platform/admins`.
12. Journey/audit pages paginate with `limit`/`cursor`; `GET /api/v1/me` returns per-membership `tenant.timeZone` and `defaultCurrency`.

## Verified against the real Core API (Compose stack + Playwright, `e2e/`)

The assumptions above held except for the following, fixed on the SPA side (the backend already followed Doc/10 and the requirements):

- `description` is mandatory on submit (requirements section 4, `ExpenseValidator`); the form now marks it required and the strict (submit) schema enforces it. Drafts stay lenient.
- The monitoring `to` bound is exclusive (Doc/10 4.5); the default window ended today, so today's assessments were never shown. It now ends tomorrow.
- Accessibility defects found by axe on the live pages: the policy version timeline and the org-unit tree used list/tree roles without list items
  (axe `list`, `aria-required-children`, `listitem`), and the disabled acknowledgement legend of the decision dialog had a 2.7:1 contrast.
- List endpoints return `{items, page, size, totalItems, totalPages}` (the SPA already read `totalItems`); the server clamps `size` to 100.
