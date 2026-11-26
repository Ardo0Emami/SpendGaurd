# SpendGuard AI — Frontend Design

**Status:** 1.0 (Design Baseline) · **Version:** 1.0 · **Date:** 2026-11-25
**Refines:** [01-Architecture-Overview.md](01-Architecture-Overview.md) (ADR-017). API contracts: [10-API-Specification.md](10-API-Specification.md). Security model: [05-Security-and-Tenancy.md](05-Security-and-Tenancy.md). Tests: [13-Testing-Strategy-and-Traceability.md](13-Testing-Strategy-and-Traceability.md). Binding decisions: [01 section 12](01-Architecture-Overview.md) (D1-D18). Ownership: wire names are [10](10-API-Specification.md), workflow semantics (acknowledgements, decision protocol, history, audit) are [07](07-Expense-Lifecycle-and-Review-Workflow.md), permissions are [05](05-Security-and-Tenancy.md), the LLM output contract and fact templates are [09](09-LLM-Explanation-Design.md); this document only presents them.

The SPA is a **presentation and workflow client**. It contains no business rules beyond UX validation; the server is the only authority for authorization, state transitions, money arithmetic, policy evaluation and AI validation. Every guard in this document is a usability aid (AC-12.4: unauthorized actions must be prevented by the application even if the UI is bypassed).

---

## 1. Stack

| Concern | Choice |
|---|---|
| Language / build | TypeScript (strict), Vite, Node 22 LTS |
| UI | React 18, MUI (accessible primitives, theming) |
| State | Redux Toolkit (slices for UI/session state) + RTK Query (all server state) |
| Routing | React Router v6 (data router, lazy-loaded route modules) |
| Forms | React Hook Form + Zod (`@hookform/resolvers/zod`) |
| Tests | Vitest, React Testing Library, MSW, `vitest-axe` / `@axe-core/playwright` |
| Lint | ESLint (`jsx-a11y`, `@typescript-eslint`), Prettier |

No client-side money library: amounts are **strings** end to end (section 9). No Moment/Date libraries that do timezone guessing; dates are ISO strings and tenant-local dates are displayed as received.

---

## 2. Folder structure (feature-sliced)

```
frontend/
├─ index.html
├─ vite.config.ts            # dev proxy /api -> http://localhost:8080 (gateway)
├─ src/
│  ├─ app/                   # composition root
│  │  ├─ store.ts            # configureStore, listener middleware
│  │  ├─ router.tsx          # route tree + guards
│  │  ├─ AppShell.tsx        # header, tenant switcher, nav, live regions
│  │  └─ theme.ts            # MUI theme (contrast-checked tokens)
│  ├─ shared/                # feature-agnostic
│  │  ├─ api/                # baseApi (RTK Query), baseQuery, problem+json parser, csrf, correlation id
│  │  ├─ ui/                 # StatusChip, SignalPanel, MoneyText, EmptyState, ErrorState, UnavailableState,
│  │  │                      # ConfirmDialog, FormField, LiveRegion, PageHeader, DataTable
│  │  ├─ lib/                # money.ts (string-only helpers), dates.ts, permissions.ts, ids.ts
│  │  └─ a11y/               # focus management hooks, useAnnounce
│  ├─ entities/              # shared domain types + small presentational pieces
│  │  ├─ expense/            # types, ExpenseStatusChip, ExpenseSummaryCard
│  │  ├─ assessment/         # PolicyAssessment, DuplicateAssessment, MlAssessment types + view-model mappers
│  │  ├─ tenant/             # types, TenantStatusChip
│  │  └─ user/               # SessionUser, Membership types
│  ├─ features/              # one folder per business capability (api slice + components + hooks)
│  │  ├─ auth/               # login, session bootstrap, logout, CSRF
│  │  ├─ tenants/            # platform admin: list/create/suspend/reactivate
│  │  ├─ model-versions/     # platform admin: registry, activation
│  │  ├─ org-units/
│  │  ├─ memberships/        # members, INVITED/ACTIVE/DEACTIVATED, invitation issue/reissue/revoke, roles, deactivate
│  │  ├─ invitations/        # public invitation landing page (NEW_ACCOUNT / EXISTING_ACCOUNT redemption)
│  │  ├─ categories/
│  │  ├─ policies/           # list, draft editor, publish, version timeline
│  │  ├─ expenses/           # employee list/filter, editor (no draft delete), submit, clarification response, workflow history
│  │  ├─ review/             # queue, detail panels, decision dialog, feedback
│  │  ├─ explanations/       # request/show AI explanation, deterministic summary
│  │  ├─ audit/              # expense journey (AUDITOR), audit log, administrative audit (TENANT_ADMIN)
│  │  └─ monitoring/         # model monitoring dashboard
│  ├─ pages/                 # thin route components composing features
│  ├─ test/                  # MSW handlers, fixtures, render helpers
│  └─ main.tsx
└─ e2e hooks: data-testid only where role/label queries are impossible
```

Dependency rule (enforced by ESLint `no-restricted-imports`): `app → pages → features → entities → shared`; features never import other features' internals, only their public `index.ts` or the shared RTK Query `baseApi` tags.

### 2.1 Component diagram

```mermaid
flowchart TB
    subgraph app["app"]
        Router["Router + RouteGuards"]
        Shell["AppShell<br/>(TenantSwitcher, Nav, LiveRegion)"]
        Store["Redux store"]
    end
    subgraph pages["pages (thin)"]
        P1[TenantsPage] --- P2[PolicyEditorPage] --- P3[ExpenseListPage] --- P4[ReviewQueuePage] --- P5[ReviewDetailPage] --- P6[AuditPage] --- P7[MonitoringPage]
    end
    subgraph features["features"]
        F1[auth] --- F2[tenants] --- F3[policies] --- F4[expenses] --- F5[review] --- F6[explanations] --- F7[audit] --- F8[monitoring] --- F9[memberships/org-units/categories] --- F10[model-versions]
    end
    subgraph shared["shared"]
        BQ["baseApi + baseQuery<br/>(cookie, CSRF, X-Correlation-Id,<br/>problem+json normalizer, tenant base)"]
        UI["shared/ui<br/>(SignalPanel, MoneyText, states)"]
        LIB["lib: money, dates, permissions"]
    end
    GW["Nginx gateway /api/*"]
    Router --> pages --> features --> BQ
    features --> UI
    Shell --> Store
    BQ -- "HTTPS same-origin" --> GW
```

---

## 3. Routing map and guards

Route guards read `session.user`, `session.activeTenantId` and the active membership's `roles` from the Redux session slice (loaded from `GET /api/v1/me` -> `MeResponse`, see [10](10-API-Specification.md)). **Guards only hide/redirect; the server returns 401/403/404 for anything not allowed**, and the SPA handles those responses identically whether or not a guard existed (section 6.4).

| Path | Roles (UI hint) | Screen |
|---|---|---|
| `/login` | public | Login |
| `/invitations/accept` | public (token in the URL **fragment**) | Invitation landing page (section 7.7) |
| `/` | any | Redirect to role home (below) |
| `/platform/tenants` | `platformAdmin` | Tenant list, create, suspend/reactivate |
| `/platform/tenants/:tenantId` | `platformAdmin` | Tenant detail + lifecycle history (metadata only) |
| `/platform/model-versions` | `platformAdmin` | Model registry and activation |
| `/t/:tenantId/admin/org-units` | `TENANT_ADMIN` | Org unit tree |
| `/t/:tenantId/admin/members` | `TENANT_ADMIN` | Memberships, invitations (INVITED status, reissue, revoke) and roles |
| `/t/:tenantId/admin/audit-events` | `TENANT_ADMIN` | Administrative audit events only (D12) |
| `/t/:tenantId/admin/categories` | `TENANT_ADMIN` | Expense categories |
| `/t/:tenantId/admin/policies` | `TENANT_ADMIN`, `AUDITOR` (read-only) | Policy list |
| `/t/:tenantId/admin/policies/:policyId` | `TENANT_ADMIN`, `AUDITOR` (read-only) | Draft editor, version timeline |
| `/t/:tenantId/expenses` | `EMPLOYEE` | My expenses (list/filter) |
| `/t/:tenantId/expenses/new` | `EMPLOYEE` | Expense editor (new) |
| `/t/:tenantId/expenses/:expenseId` | `EMPLOYEE` (owner) | Expense view / edit / clarification response / workflow history (no duplicate, ML or AI content, D10) |
| `/t/:tenantId/review` | `REVIEWER` | Review queue |
| `/t/:tenantId/review/:expenseId` | `REVIEWER` | Review detail, including the reviewer workflow history tab |
| `/t/:tenantId/audit/expenses/:expenseId` | `AUDITOR` | Expense journey (full audit) |
| `/t/:tenantId/audit/events` | `AUDITOR` | Tenant audit log |
| `/t/:tenantId/monitoring` | `REVIEWER`, `TENANT_ADMIN` | Model monitoring (tenant scoped) |
| `/platform/monitoring` | `platformAdmin` | Cross-tenant operational view (counts/latency only, no financial details) |
| `/403`, `/404`, `*` | any | Generic not-found / forbidden pages (identical copy for "does not exist" and "not yours") |

Role homes: platform admin → `/platform/tenants`; tenant admin → `/t/:id/admin/members`; employee → `/t/:id/expenses`; reviewer → `/t/:id/review`; auditor → `/t/:id/audit/events`. The public `/invitations/accept` page is outside the guarded tree. A user with several roles gets a nav containing the union; the default home is the first in the order above.

```mermaid
flowchart LR
    L[/login/] --> S{Session loaded?}
    S -- no/401 --> L
    S -- yes --> PA{platformAdmin?}
    PA -- "no tenant selected" --> TS[Tenant picker]
    PA --> PT[/platform/tenants/]
    TS --> TH["/t/:tenantId/… (role home)"]
    TH --> G{Route guard: role in active membership?}
    G -- yes --> Page
    G -- no --> F403["/403 (UX only)"]
    Page -- "API 403/404" --> EH[Error boundary + problem+json handler]
```

A platform admin has **no tenant routes unless the same user also has an ACTIVE membership in that tenant** (requirements section 3); the tenant switcher lists only memberships returned by the server.

---

## 4. Tenant switcher and tenant-scoped API base

- `GET /api/v1/me` returns `MeResponse`: `user {id, email, displayName, isPlatformAdmin}` and `memberships[] {tenantId, slug, displayName, tenantStatus, membershipId, roles[]}`. `GET /api/v1/tenants/{tenantId}/me` adds `{tenant, membership, roles[], permissions[]}` (permissions for UI gating only).
- `session.activeTenantId` is derived from the **URL** (`/t/:tenantId/...`) — the URL is the single source of truth; the switcher navigates to `/t/{other}/…` (role home). Last used tenant is remembered in `localStorage` (convenience only, wrapped in try/catch) to choose a default at login.
- `tenantBaseQuery` wraps `fetchBaseQuery`: endpoints declare a **relative tenant path** and the wrapper prefixes `/api/v1/tenants/${tenantId}` using the tenantId argument carried in each query arg (`{tenantId, ...}`); platform endpoints use `/api/v1/platform/...`. There is no global mutable "current tenant" header; a stale tab cannot silently send tenant B's request with tenant A's cache because tenantId is part of every cache key.
- On tenant switch the store resets the RTK Query cache for tenant-scoped tags (`api.util.resetApiState()` is acceptable because the cache is cheap) and closes dialogs.
- Suspended tenant: server returns 403 with problem code `TENANT_SUSPENDED` (see [10](10-API-Specification.md)); the shell shows a blocking "Tenant suspended" state with the switcher still usable; platform-admin tenant management continues to work.
- Membership deactivated or role removed mid-session: next request returns 403/404; the global handler refreshes `/me`, recomputes guards and shows a toast ("Your access changed").

---

## 5. Session and CSRF handling

Per ADR-004 (server-side session, HttpOnly + Secure + SameSite=Strict cookie, CSRF token):

1. The SPA never reads or stores the session cookie (HttpOnly). No token is kept in `localStorage`.
2. The SPA primes CSRF with `GET /api/v1/auth/csrf` (204 + readable `XSRF-TOKEN` cookie) before login and after any `CSRF_TOKEN_INVALID`; `POST /api/v1/auth/login` sets the `SG_SESSION` cookie and returns `MeResponse`. The CSRF token is read from the `XSRF-TOKEN` cookie per request and never persisted.
3. `baseQuery.prepareHeaders` adds `X-XSRF-TOKEN` on non-safe methods, `X-Correlation-Id` (a UUID per user action, generated client-side; shown in the error details so users can quote it), and `Accept: application/json, application/problem+json`. `credentials: 'same-origin'`.
4. On page reload the app calls `GET /api/v1/me`; 401 → redirect to `/login?next=…` (path only, validated as a same-origin relative path to avoid open-redirect).
5. Any 401 from a protected call clears session state and redirects to login, preserving unsaved form drafts in memory only for the expense editor (the server draft is the durable copy).
6. A 403 with `CSRF_TOKEN_INVALID` triggers one automatic `GET /api/v1/auth/csrf` + `/me` refresh and retry of the **safe-to-retry** call only (never auto-retry decisions or submissions without the original `Idempotency-Key`).
7. Logout: `POST /api/v1/auth/logout`, then `resetApiState()` and navigation to `/login`.
8. Idle expiry: the server's session TTL is authoritative; the client does not keep its own timer beyond a visible "Session expired, sign in again" message on 401.
9. Output encoding: React escapes by default; the SPA never uses `dangerouslySetInnerHTML`. AI explanation text and expense descriptions/merchant names are rendered as plain text (they are untrusted; AC-09.7, NFR-01). ESLint rule `react/no-danger` is an error.

---

## 6. RTK Query design

### 6.1 One base API, injected endpoints per feature

`shared/api/baseApi.ts` defines `createApi({ baseQuery: tenantBaseQuery, tagTypes: [...], endpoints: () => ({}) })`; each feature calls `baseApi.injectEndpoints`. All responses are normalised to DTO types matching [10](10-API-Specification.md); no client-side transformation of monetary strings.

### 6.1a Request timeouts (C2)

`tenantBaseQuery` applies a default request timeout of **30 s** (`AbortController`) to every endpoint; the explanation request alone uses **90 s**, longer than the gateway's 75 s, so the client receives the gateway's `504` (shown as the generic unavailable message with Retry) instead of aborting first. Values are owned by [03 section 16.1](03-Backend-Component-Design.md); no other endpoint has a server deadline above 10 s.

### 6.2 Tags

| Tag type | Id granularity | Provided by | Invalidated by |
|---|---|---|---|
| `Tenant` | `LIST`, `{id}` | list/get tenants | create / suspend / reactivate |
| `ModelVersion` | `LIST`, `{id}` | registry list | activate, register |
| `OrgUnit` | `LIST`, `{id}` | org unit tree | create/update/delete org unit; membership org change |
| `Member` | `LIST`, `{id}` | memberships (incl. `INVITED`) | invite, reissue, revoke, role change, deactivate |
| `Category` | `LIST` | categories | category create/update |
| `Policy` | `LIST`, `{policyId}` | policy list/get | create policy, create draft, edit draft, delete draft |
| `PolicyVersion` | `{policyId}:{n}` , `LIST:{policyId}` | version timeline | edit draft, publish |
| `Expense` | `LIST`, `{expenseId}` | my-expenses list, expense get | save draft, submit, decision, clarification resubmit |
| `Revision` | `{expenseId}` (history list) | revision history | submit, resubmit |
| `Assessment` | `{expenseId}:{revNo}` | policy/duplicate/ML panel data | submit (new revision), ML retry, reassess |
| `ReviewQueue` | `LIST` | queue list | submit, decision, any `Expense` change |
| `Explanation` | `{expenseId}:{revNo}` | explanation get (carries the derived current/stale fields, D4) | request explanation, new revision, ML retry/reassess completion |
| `History` | `{expenseId}` | workflow history (employee and reviewer variants) | submit, decision, clarification resubmit |
| `Feedback` | `{expenseId}:{revNo}` | feedback get | submit feedback |
| `Audit` | `LIST`, `{expenseId}` | audit log, journey | any mutation that writes audit (invalidate `Audit` broadly; cheap) |
| `Monitoring` | `{filterHash}` | monitoring queries | feedback submit, ML retry (optional) |
| `Session` | `ME` | `/me` | login/logout, membership change events |

Rules: mutations list the **specific** ids they affect plus relevant `LIST` tags. The decision mutation invalidates `Expense:{id}`, `ReviewQueue:LIST`, `Audit:{id}`, `Assessment:{id}:{rev}`. Stale-conflict (409) responses invalidate `Expense:{id}` so the UI refetches the authoritative `version`; `409 EVIDENCE_CHANGED` additionally invalidates `Assessment:{id}:{rev}` and `Explanation:{id}:{rev}` (section 7.4.2).

### 6.3 Optimistic updates

None for financial state (submit, decision, publish). Only cosmetic toggles. The UI shows pending state and then server truth.

### 6.4 Polling for ML PENDING status

ML scoring is asynchronous (ADR-007). The ML assessment query for a revision is configured with `pollingInterval` driven by status:

```
const { data } = useGetMlAssessmentQuery(args, {
  pollingInterval: data?.status === 'PENDING' ? 2000 : 0,
  skipPollingIfUnfocused: true,
});
```

- Backoff: 2 s for the first 10 polls, then 5 s, then 15 s; stop after 5 minutes with message "Still processing. Refresh to check again" (a **Refresh** button re-polls). Never presents PENDING as low risk.
- Terminal statuses `SUCCEEDED`, `FAILED`, `UNAVAILABLE` stop polling.
- The review queue and employee list refresh via tag invalidation and a 30 s `pollingInterval` while the tab is focused (no websockets in MVP).
- Status changes are announced via an `aria-live="polite"` region ("ML risk assessment completed: elevated"), section 12.
- The panel polls `GET {t}/expenses/{expenseId}/revisions/{revisionNo}/assessments/ml?includeAttempts=true` (the `isActive` row is shown, superseded rows are history). There is exactly **one active ML assessment per revision** (D14).
- **Retry and reassess buttons follow the D14 state matrix** (semantics in [07](07-Expense-Lifecycle-and-Review-Workflow.md), ML codes in [08](08-ML-Pipeline-and-Inference.md)). Both are shown to REVIEWER only and never on the reviewer's own expense; the server decides, the UI mirrors:

| Active assessment | Retry | Reassess |
|---|---|---|
| `PENDING` | disabled ("Scoring in progress", server `409 ML_ASSESSMENT_IN_PROGRESS`) | disabled (same) |
| `SUCCEEDED` | not offered (server `409 ML_ASSESSMENT_NOT_RETRYABLE`) | enabled |
| `FAILED`, or retryable `UNAVAILABLE` | enabled (retries the same row with the pinned model) | enabled |
| `UNAVAILABLE` + `INSUFFICIENT_HISTORY` | not offered (`409`) | enabled |
| `UNAVAILABLE` + `NO_ACTIVE_MODEL` | enabled (pins the current ACTIVE model; `409 NO_ACTIVE_MODEL` shown as "No model is active" when none) | enabled when a model is ACTIVE or a verified `REGISTERED` version is selected |

  Retry uses `POST .../assessments/ml/{mlAssessmentId}/retry` and reassess `POST .../assessments/ml/reassessments` (`{modelVersionId?}`: default ACTIVE, or an explicit verified `REGISTERED` version chosen in a selector), both with the `Idempotency-Key` of 10 (D6). Reassess is allowed on any frozen revision regardless of expense status and never changes a decision; the dialog says so. After either action the panel shows PENDING and resumes polling; a completed change alters the evidence token and the derived explanation currentness (section 7.4.1). Previous attempts remain in an "Attempts" disclosure.

---

## 7. Screen inventory

Common to all screens: `PageHeader` with title, breadcrumb, `LiveRegion`; four mandatory states per data region (loading skeleton with `aria-busy`, empty with next-step action, error with problem+json message + correlation id + Retry, unavailable where an optional dependency is involved).

### 7.1 Platform administrator

| Screen | Purpose | Key components |
|---|---|---|
| Tenants (`TenantsPage`) | Provision tenants, see status, suspend/reactivate (AC-01.1, AC-12.1) | `TenantTable` (slug, name, status chip, currency, time zone), `CreateTenantDialog` (RHF+Zod: slug pattern, currency ISO-4217 select, IANA zone select; server error `409 DUPLICATE_RESOURCE` mapped to the slug field), `LifecycleConfirmDialog` (states consequence: users lose access immediately; data retained) |
| Tenant detail | Lifecycle metadata and history only; **no financial data** | `TenantMeta`, `LifecycleTimeline` |
| Model versions | `GET/POST /platform/models`, `POST /platform/models/{id}/activate` and `/retire` (`expectedVersion`; `409 MODEL_NOT_ACTIVATABLE`/`MODEL_VERIFICATION_FAILED`). View registered models (version, sha256 short, threshold, status), activate exactly one (AC-08.6) | `ModelVersionTable`, `ActivateModelDialog` (warns: affects new inference only), `ModelMetadataDrawer` (dataset id, metrics labelled SYNTHETIC) |
| Platform monitoring | Cross-tenant operational counts (no financial detail; AC-10.4), `GET /platform/ops/overview` | `OpsSummaryCards` |

### 7.2 Tenant administrator

| Screen | Purpose | Key components |
|---|---|---|
| Org units | Create/rename/move units (AC-02.1) | `OrgUnitTree`, `OrgUnitForm` |
| Members | Invite a member, assign roles, set unit and `employeeRole`, deactivate, manage invitations (D5; AC-02.1, 02.5, 02.6) | `MemberTable` (status chip `INVITED` / `ACTIVE` / `DEACTIVATED`, text + icon), `InviteDialog`, `InvitationTokenPanel`, `ReissueInvitationDialog`, `RevokeInvitationDialog`, `RoleCheckboxGroup` (only roles the admin may grant; server enforces), `DeactivateDialog` |
| Categories | Maintain expense category codes | `CategoryList`, `CategoryForm` |
| Policy list | Policies with current/future effective versions | `PolicyTable`, `CreatePolicyDialog` |
| Policy editor | Draft creation, rule editing, publish, version timeline (AC-03.1, 03.6, 03.8, 12.1) | see below |


**Invitation handling (D5).** Inviting creates a membership in status `INVITED`; it never creates or links an account. The response always contains a one-time token of identical shape (whether or not an account exists for the email), so the UI cannot and does not show whether the email is already registered. `InvitationTokenPanel` shows the token **once** in a copyable field with the text "Hand this token to the invited person yourself. It is valid for 72 hours and cannot be shown again." It is never stored in Redux persistence, `localStorage`, logs or URLs sent to the server. Row actions on an `INVITED` member: **Reissue** (confirm dialog: "The previous token stops working"; shows the new token once) and **Revoke** (confirm dialog; membership is deactivated and the token invalidated). Deactivating a member also invalidates any outstanding token. After repeated failed redemptions the server locks the invitation; the row then shows "Locked - reissue to continue". **There is no credential reset action for tenant admins** (removed in D5); the UI renders none. Platform-admin credential reset (all sessions and tokens of the user are invalidated) is outside the tenant screens.

**Policy editor** (`PolicyEditorPage`):
- Left: `VersionTimeline` (vertical list: version n, status `DRAFT`/`PUBLISHED` with icon + text, effective_from in tenant TZ, published by/at). Published versions open read-only with a lock icon and "Immutable". "New draft from this version" copies rules.
- Center: `RuleTable` for the selected draft — columns category, country, employee role, org unit, limit amount, limit currency; blank dimension shown as "Any" (text, not empty). `RuleDialog` (RHF + Zod: amount decimal string with up to currency minor units, positive; currency from supported list; country ISO α-2).
- Right/top: `EffectiveDatePicker` (date only, helper text "Applies to transaction date, tenant time zone `America/Toronto`"), `PublishButton`.
- `PublishDialog`: summary of rules, effective date, warning when a later version exists; server rejects ambiguous interval (`POLICY_VERSION_OVERLAP`) and invalid rules (`VALIDATION_FAILED` with per-field `errors[]`) — shown inline with field focus.
- Zod mirrors server validation for early feedback; the server remains authoritative.
- Dirty-state guard when navigating away with unsaved draft edits.

### 7.3 Employee

| Screen | Purpose | Key components |
|---|---|---|
| My expenses | List, filter by status/category/date range (AC-04.6) | `ExpenseFilterBar` (status multi-select, category select, date range with labeled inputs), `ExpenseTable` (date, merchant, `MoneyText`, `ExpenseStatusChip`, last updated), pagination via server `page`/`size` |
| Expense editor | Create/edit draft (AC-04.1) | `ExpenseForm` (transaction date, category, merchant, amount, currency, country, description, receipt reference), "Save draft", "Submit". **No "Delete draft" action exists in the MVP (D13)**; an unwanted draft is simply left unsubmitted |
| Submit | Submit valid revision with idempotency (AC-04.2/04.3; `SUBMIT` keys per [10](10-API-Specification.md) section 1.2) | `SubmitConfirmDialog`; generates `Idempotency-Key` once per dialog open and reuses on retry (on `409 IDEMPOTENCY_IN_PROGRESS` waits and re-reads); shows server field errors; success shows `SUBMITTED` plus "Risk assessment pending" without implying outcome |
| Expense view | Status, current revision, clarification request, assessments summary visible to employee as permitted by API | `StatusTimeline`, `ClarificationBanner` |
| Clarification response | Edit returned expense and resubmit (AC-06.5) | `ClarificationThread` (reviewer message + original values read-only), `ExpenseForm` pre-filled with previous revision, "Resubmit as revision N+1" |
| Workflow history | Revisions, status transitions, decisions with reasons and clarification messages of the employee's own expense (D12) | `WorkflowHistoryTimeline` fed by `GET {t}/expenses/{expenseId}/history` (read-only; changed fields highlighted with text "changed"). The employee variant contains **no** duplicate, ML, evidence-summary or explanation content and the UI never requests those endpoints for employees (D10) |

Edit controls are rendered only for `DRAFT` and `NEEDS_CLARIFICATION`; for other states the form is read-only. The server rejects direct edits regardless (AC-04.4/04.5).

### 7.4 Financial reviewer

| Screen | Purpose | Key components |
|---|---|---|
| Review queue | Find pending expenses (AC-06.1, 12.2) | `QueueFilterBar` (status default `SUBMITTED`, category, date range, amount range, employee name search, "has violation", "possible duplicate", "ML elevated", "ML pending/failed"), `QueueTable` with compact signal columns (`SignalBadge` x3: Policy, Duplicate, ML). Excludes expenses the reviewer owns from the actionable list (UX; server blocks self-decision). Sorted by submitted time; optional sort by risk where ML status is SUCCEEDED (unavailable sorts last, labelled). |
| Review detail | Full evidence and decision (AC-06.1, 12.3) | See 7.4.1 |
| Decision dialog | Record approve/reject/request clarification (AC-06.4) | See 7.4.2 |
| Feedback | Per-signal usefulness separate from the decision (AC-06.7) | `FeedbackPanel` (three signal rows x Useful / Not useful / Inconclusive radio group + optional note), shows "Recorded against ML model `iforest-2026.11.1`" |

#### 7.4.1 Review detail — layout

Distinct panels, each with its own heading, icon, status text, and independent loading/error/unavailable state. **Each panel loads separately** so one failing dependency cannot blank the others.

```
+--------------------------------------------------------------------------------------------+
| < Back to queue     Expense E-10482 · Revision 2 of 2 (current)       [Status: SUBMITTED]  |
| Acme Corp (tenant)  ·  Submitted 2026-11-20 14:03 by Jordan Lee (STAFF, Unit: Sales)       |
+--------------------------------------+-----------------------------------------------------+
| TRANSACTION                          | DECISION                                            |
| Date      2026-11-18                 | [ Record decision ]  (opens dialog)                 |
| Merchant  Grand Hotel Toronto        | Reviewer feedback: [ Give feedback ]                |
| Category  HOTEL      Country CA      | (opaque `version` kept for conflict check, not shown)|
| Amount    CAD 680.00                 +-----------------------------------------------------+
| Description (untrusted text):        |                                                     |
|  "Conference stay, 2 nights"         |                                                     |
| Receipt ref  R-2291                  |                                                     |
+--------------------------------------+-----------------------------------------------------+
| [x] POLICY  (authoritative rule result)                                                    |
|  (X) VIOLATION - Exceeds limit                                                             |
|  Policy "Travel" v3, effective 2026-01-01 · Rule: HOTEL / CA / any role · limit CAD 350.00 |
|  Amount CAD 680.00  Limit CAD 350.00  Excess CAD 330.00                                    |
|  [Incomplete evaluation: none]            [View all rule results ▾]                        |
+--------------------------------------------------------------------------------------------+
| [x] DUPLICATE  (advisory)                                                                  |
|  (i) NO MATCH  - no matching submitted expense found (employee, merchant, category,        |
|      date, currency, amount)                                                               |
|  -- or --  (!) POSSIBLE DUPLICATE (exact baseline) -> E-10377 (Rev 1, SUBMITTED) [Open]    |
+--------------------------------------------------------------------------------------------+
| [x] ML RISK  (statistical, advisory, model iforest-2026.11.1, SYNTHETIC-trained)           |
|  (!) ELEVATED  score 0.81 (threshold 0.72, normalized score, NOT a probability)            |
|  Observed: amount 680.00 vs. employee median 190.00 (direct observation)                  |
|  Inferred: amount z-score 4.2 within category (statistical inference)                      |
|  Assessed 2026-11-20 14:03:09 · [Attempts (1)]                                             |
|  -- or --  (…) PENDING  Scoring in progress…  (aria-live)                                  |
|  -- or --  (-) UNAVAILABLE  Scoring failed (ML_TIMEOUT). No risk score available. [Retry]  |
+--------------------------------------------------------------------------------------------+
| [x] EVIDENCE SUMMARY  (deterministic, always shown)                                        |
|  1. Policy: HOTEL expense of CAD 680.00 exceeds the CAD 350.00 limit of rule 'Travel /     |
|     HOTEL' by CAD 330.00.   2. Duplicate: no match.   3. ML: ELEVATED (score 0.81, ...).   |
+--------------------------------------------------------------------------------------------+
| [AI] AI EXPLANATION  - AI-generated, advisory. Not a decision. Not authoritative.          |
|  Status: GENERATED · prompt expl-v2 · provider claude / model-id · 14:05 · [CURRENT]       |
|  Summary (AI-generated): narrative, no figures                                             |
|  Finding [HIGH] Policy limit exceeded   [POL-1]                                            |
|     Fact: HOTEL expense of CAD 680.00 exceeds the CAD 350.00 limit of rule '...' by        |
|           CAD 330.00.                      (rendered by the system, not by AI)             |
|     AI note: (optional short comment)                                                      |
|  Recommended checks (from the authorized list): Verify receipt · Verify merchant           |
|  Limitations: Advisory only · Not a fraud determination                                    |
|  -- or --  [ Generate explanation ]                                                        |
|  -- or --  (-) WITHHELD  Output failed automatic checks; deterministic summary above.      |
|  -- or --  (-) UNAVAILABLE  Provider not configured / timed out.   [Retry]                 |
|  -- or --  (i) OUT OF DATE  evidence changed or a newer revision exists   [Regenerate]     |
+--------------------------------------------------------------------------------------------+
| REVISION HISTORY       Rev 1 (superseded) 2026-11-19  · Rev 2 (current)                    |
|  Select a revision to view its frozen policy version, assessments, explanation and          |
|  decision. Clarification request by R. Singh 2026-11-19: "Please attach itinerary."        |
+--------------------------------------------------------------------------------------------+
```

Notes:
- Icons: `X`/error-circle for violation, `!`/warning-triangle for possible duplicate and elevated risk, `i`/info for no-match/low, `…`/hourglass for pending, `-`/dash-circle for unavailable, `sparkle` + "AI" text for generated content. Every state also has a text label.
- A revision selector (tabs) lets the reviewer view superseded revisions read-only with their frozen evidence; decision controls only exist on the current revision of a `SUBMITTED` expense.
- Self-owned expense: the Decision area shows "You cannot decide your own expense" (disabled with explanation); server still enforces.
- Panels follow D10 visibility: employees never receive duplicate, ML, evidence-summary or explanation panels. "Generate explanation" (REVIEWER only, never on an own expense; D18) calls `POST {t}/expenses/{expenseId}/revisions/{revisionNo}/explanations` **without** an `Idempotency-Key` (D6): the button is disabled while a request is in flight and the UI never auto-retries it; the server may still answer 200 with a cached identical explanation, or 201 with a `GENERATED`, `WITHHELD` or `UNAVAILABLE` resource. A normal 403/404 after the request (access revoked during generation, D15) is handled by the global access-changed handler and the panel shows nothing generated.
- The panels read from separate queries: `getPolicyAssessment`, `getDuplicateAssessment`, `getMlAssessment` (polled), `getEvidenceSummary`, `getExplanation`, `getRevisions`, `getWorkflowHistory`, and `getAssessmentBundle` (`GET .../assessments`, which carries the `evidenceToken`, D1).
- **AI explanation panel (D3, D4; contract in [09](09-LLM-Explanation-Design.md)).** Each finding is rendered in this order: (1) a priority marker and the finding-type label from the closed catalogue (icon + text); (2) the **deterministic fact sentence** rendered by the server (`fact` field proposed, see Open points) shown as plain text in the normal "system" style, visibly different from AI text; (3) the optional AI `note`, prefixed with the label "AI note"; (4) focusable evidence-ref chips that scroll to the matching evidence row. The `summary` carries the label "AI-generated summary". `recommendedChecks` are shown as sentences from the authorized check catalogue (never buttons that act, no pre-filled decision reasons); `limitations` as sentences. The panel always shows provider, model id, prompt version and generated time; the "AI-generated, advisory" banner is persistent. The UI never concatenates AI text into a sentence that states a fact and never shows a number that did not come from the server.
- **Current vs stale (D4).** The UI has no `is_current` concept. It displays `current`, `stale` and `staleReason` (`REVISION_SUPERSEDED` | `EVIDENCE_CHANGED`) returned by the API for each explanation (names owned by [10 section 4.4](10-API-Specification.md)). Current: badge "Current". Not current because the evidence changed: banner "Evidence changed since this explanation was generated" with **Regenerate**. Not current because a newer revision exists: shown read-only under that revision's history with "Superseded revision", no Regenerate. The decision dialog records the explanation id only if the explanation shown is current (section 7.4.2).

#### 7.4.2 Decision dialog

```
+------------------------------------------------------------------+
| Record decision  ·  Expense E-10482 Rev 2 · CAD 680.00           |
+------------------------------------------------------------------+
| Decision *    (o) Approve   ( ) Reject   ( ) Request clarification|
|                                                                  |
| Signals requiring acknowledgement before approval                |
|  [ ] I acknowledge a policy VIOLATION (excess CAD 330.00)        |
|  [ ] I acknowledge a POSSIBLE DUPLICATE of E-10377               |
|  [ ] I acknowledge ELEVATED ML risk (0.81 >= 0.72, advisory)     |
|  [ ] I acknowledge an INCOMPLETE assessment (currency mismatch)  |
|  [ ] I acknowledge an UNAVAILABLE assessment: ML scoring FAILED  |
|  (rows appear only for signals present; none checked by default) |
|                                                                  |
| Reason / rationale *  (required for every decision)              |
| +--------------------------------------------------------------+ |
| |                                                              | |
| +--------------------------------------------------------------+ |
| Reason is required. 0/2000                                       |
|                                                                  |
| This decision is final for Approve/Reject and is audited.        |
|              [ Cancel ]                 [ Confirm approval ]     |
+------------------------------------------------------------------+
```

Behaviour:
- **Evidence token (D1).** When the dialog opens (and on every refetch of `GET .../assessments`) the SPA keeps the `evidenceToken` of the bundle the reviewer is looking at, plus the `viewedExplanationId` of the explanation panel if one is displayed (the current explanation only; omitted otherwise). The token is opaque; the SPA never computes or inspects it.
- **Acknowledgement rows** are derived from the loaded `AssessmentBundle` and use the ack codes of [10](10-API-Specification.md) (D9; required acknowledgements are computed by the server under the revision lock, rules in [07](07-Expense-Lifecycle-and-Review-Workflow.md)): `POLICY_VIOLATION` (policy `VIOLATION`), `ASSESSMENT_INCOMPLETE` (policy `incomplete`, e.g. currency mismatch, or policy `NOT_EVALUATED`), `POSSIBLE_DUPLICATE`, `ELEVATED_ML_RISK` (ML `SUCCEEDED` with `riskLevel` `ELEVATED`), `ASSESSMENT_UNAVAILABLE` (ML `PENDING`/`FAILED`/`UNAVAILABLE`). `acknowledgedSignals[]` must contain each required code; acknowledgements are required **only for APPROVE** (reject and clarification require just a reason; every decision requires one). On `422 ACKNOWLEDGEMENT_REQUIRED` the dialog adopts `requiredAcknowledgements[]`. Exactly one decision exists per revision.
- Confirm is disabled until the reason is non-blank (trimmed; a blank reason is `422 VALIDATION_FAILED`, shown inline) and all required boxes are checked; the disabled button has an adjacent text explanation (`aria-describedby`).
- `POST {t}/expenses/{expenseId}/decisions` payload: `{decision, revisionNo, expectedVersion, reason, acknowledgedSignals, evidenceToken, viewedExplanationId?}` (`decision` = `APPROVE|REJECT|REQUEST_CLARIFICATION`; `expectedVersion` is the opaque string from the expense). No `Idempotency-Key` on this endpoint.
- **`409 EVIDENCE_CHANGED`** (the evidence of the revision changed since the reviewer loaded it, e.g. an ML retry or reassessment completed): no decision was recorded. The dialog stays open, keeps the typed reason, **clears all acknowledgement checkboxes**, refetches assessments (new `evidenceToken`) and the explanation state, shows the banner "Evidence changed while you were deciding. Review the updated evidence and confirm again" with the changed signals listed (text + icon), and re-asks the acknowledgements that the refreshed bundle requires. The reviewer must tick them again before Confirm re-enables. If the previously viewed explanation is no longer current it is dropped from the next request.
- Other responses: 201 closes the dialog, focus returns to the status banner; 409 `STALE_VERSION` / `REVISION_NOT_CURRENT` / `INVALID_STATE_TRANSITION` shows "Someone else changed this expense", refetches and keeps the reason; 403 `SELF_REVIEW_FORBIDDEN` maps to an inline message.
- When ML or LLM are unavailable the dialog still works (AC-06.6) with the `ASSESSMENT_UNAVAILABLE` acknowledgement.

### 7.5 Reviewer history, auditor and tenant admin (three read models, D12)

| Read model | Who | Screen and endpoint |
|---|---|---|
| **Workflow history** | EMPLOYEE (own expenses), REVIEWER | `WorkflowHistoryTimeline` from `GET {t}/expenses/{expenseId}/history`: revisions, status transitions, decisions with reasons, clarification messages. The reviewer variant additionally shows assessment summaries per revision; the employee variant never contains duplicate, ML or explanation content. Shown in the employee expense view and as a tab of the review detail. |
| **Expense journey** (full audit) | AUDITOR only | `JourneyTimeline` at `/t/:tenantId/audit/expenses/:expenseId` from `GET {t}/expenses/{expenseId}/audit-events` (`AUDIT_READ_ALL`). |
| **Administrative audit events** | TENANT_ADMIN | `AdminAuditTable` at `/t/:tenantId/admin/audit-events` (administrative events only: memberships, invitations, roles, policies, categories). It has no expense journey and shows no expense content. |

The auditor journey is the read-only reconstruction screen; the other two are not substitutes for it and are not linked from it.

| Screen | Purpose | Key components |
|---|---|---|
| Expense journey (AUDITOR) | Reconstruct submission to final decision (AC-11.1, 11.4) | `JourneyTimeline` (ordered events: revision submitted, policy assessed with version, duplicate assessed, ML attempts and outcome with model version, explanation requested/generated/withheld/unavailable with prompt version, clarification, decision with actor, reason and observed evidence, feedback), revision filter, superseded revisions marked "Superseded"; read-only everywhere (no action buttons rendered) |
| Audit log (AUDITOR) | Search tenant audit events (AC-11.2) | `AuditFilterBar` (date range, actor, action, resource type, outcome) with cursor pagination (`limit`/`cursor`) on `GET {t}/audit-events`, `AuditTable`, `AuditEventDrawer` (before/after redacted JSON, correlation id). Failed operations show an explicit outcome `FAILURE` label |
| Administrative audit (TENANT_ADMIN) | Review administrative changes | Same components as the audit log, restricted server-side to administrative events; the UI hides expense-related filters |
| Policy read-only (AUDITOR) | View policy versions used | reuses the policy editor in read-only mode (no edit controls) |

### 7.6 Monitoring dashboard

Available to reviewers, tenant admins (tenant scoped) and platform admin (ops only).

| Region | Content (AC-10.1..10.5) |
|---|---|
| Filter bar | Date range, model version (default: all); data from `GET {t}/monitoring/summary`, `/monitoring/drift`, `/monitoring/inference-attempts` |
| Inference summary | Attempted / Succeeded / Failed / Unavailable counts (separate, never merged into success), p50/p95 latency |
| Risk distribution | Histogram of scores (SUCCEEDED only; caption "Failed or pending assessments are excluded") plus risk-level counts; text table alternative below chart |
| Feedback (D16, definitions owned by [08](08-ML-Pipeline-and-Inference.md)) | Two separately labelled measures per model version, both with their **denominators printed**: **Feedback coverage** = assessments with at least one ML feedback divided by cohort size ("12 of 40 assessments, 30%"); cohort = `SUCCEEDED` assessments completed in the period, including superseded rows of that version. **Usefulness rate per risk level** = USEFUL divided by (USEFUL + NOT_USEFUL) feedback records ("USEFUL 5 of 8 rated, 63%"), with INCONCLUSIVE counted and shown separately and not in the rate. The filter bar shows the echoed `feedbackAsOf` ("Feedback recorded up to ..."). **A zero denominator is rendered as "Unavailable" with the reason ("no assessments in the period" / "no rated feedback"), never as 0%**; the API returns `null` with `status: UNAVAILABLE`. Coverage and usefulness are never merged or shown under a single "quality" or "accuracy" label |
| Drift | Indicator value (e.g. PSI) with reference window, current window, sample sizes; "Insufficient reference data" state when below documented minimum |
| Notes (disclaimer) | Fixed text shown on the page: "Reviewer feedback is not fraud ground truth and these figures are not model accuracy. Policy violations are not counted as ML true positives." |

Charts use MUI X Charts or Recharts with pattern fills, labelled axes and a data table fallback (no color-only encoding).

### 7.7 Invitation landing page (public, D5)

Route `/invitations/accept`, outside the authenticated route tree. The token is carried in the **URL fragment** (`#token=...`), which browsers never send to the server or in `Referer`.

1. On load the SPA reads the fragment into component memory, immediately removes it with `history.replaceState` (no token in history entries, analytics or logs) and sets `Referrer-Policy: no-referrer` / `Cache-Control: no-store` for the page. The token is sent only in a POST body, never in a URL or query string, and never persisted (no localStorage, no Redux persistence).
2. The page offers the two redemption modes (the server decides which one applies; names owned by [10](10-API-Specification.md), proposed `mode: NEW_ACCOUNT | EXISTING_ACCOUNT`):
   * **NEW_ACCOUNT**: unauthenticated; the invited person chooses a password (Zod rules mirror the server policy, `type="password"`, `autocomplete="new-password"`) and submits. Possible only if no account has the invited email.
   * **EXISTING_ACCOUNT**: the person must **sign in first** as the account with the invited email; the page then shows "Add the workspace *Name* with role(s) ... to your account" and a required, unticked consent checkbox ("I agree to join this workspace with this account"). The password is never touched; the server rotates the session id, so the SPA reloads `/me` afterwards.
3. Any failure (invalid, expired, revoked, already used, locked, wrong account) shows **one generic message**: "This invitation link is not valid. Ask your administrator for a new one." with no hint which condition applied and no account-existence information. Network and CSRF errors use the normal handlers.
4. Success navigates to the tenant role home.

---

## 8. Signal visual language

The three signals and the AI text must never be visually conflated or collapsed into one "risk" badge.

| Signal | Authority | Icon (shape) | Label text | Color token (+ always icon + text) | Container style |
|---|---|---|---|---|---|
| Policy | Authoritative, deterministic | Gavel/ruler + status glyph: `X` circle violation, `✓` circle within limit, `?` not evaluated | `Violation` / `Within limits` / `Not evaluated (no applicable policy / no matching rule / currency mismatch)` | error / success / neutral-warning | Solid left border, heading "Policy" |
| Duplicate | Advisory, deterministic | Two overlapping squares + `!` or `i` | `Possible duplicate (exact baseline)` / `No match` | warning / neutral | Dashed left border, heading "Duplicate check" |
| ML risk | Advisory, statistical | Gauge/chart icon + `!` | `Elevated risk` / `Low risk` / `Scoring pending` / `Unavailable` | warning (elevated), info (low), neutral (pending), grey (unavailable) | Dotted left border, heading "ML risk assessment", caption "model `x`, synthetic-trained, not a probability" |
| AI explanation | Generated, non-authoritative; **fact sentences inside it are server-rendered** | Sparkle + "AI" chip | `AI-generated, advisory` banner; `AI note` / `AI-generated summary` labels on AI text, while the fact sentence of a finding carries no AI label | purple-neutral tint distinct from the three signals | Boxed with persistent label; never above the deterministic evidence summary |

Rules:
1. Status is conveyed by **shape (icon) + text + color**; color alone is never a carrier (AC-12.5). Border styles differ per signal so printed/grayscale rendering still distinguishes them.
2. **Unavailable is not zero and not low.** ML `PENDING`/`FAILED`/`UNAVAILABLE` render a dash-circle icon with text; there is no numeric score, no gauge fill, no "0.00", no "Low". Queue and tables show "—" with the text "Unavailable" (visually hidden text plus visible tooltip alternative).
3. Scores are shown with their threshold and the caption "normalized score, not a probability" (FR-08) unless calibration metadata says otherwise.
4. Evidence sentences distinguish **observed** (direct observation) from **inferred** (statistical) with these two literal labels.
5. AI content: summary and notes are always labelled AI-generated; the deterministic fact sentence of each finding is visually distinct from them. Always shows provider/model-id, prompt version and timestamp, evidence reference chips that deep-link/scroll to the corresponding panel row; `WITHHELD` shows no generated text at all (only the validation failure category, not the rejected content). Currentness is shown from the API-derived fields (D4), never computed in the SPA.
6. Policy `NOT_EVALUATED` is displayed as a distinct neutral-warning state ("Not evaluated"), never as "Compliant"; incomplete evaluation with a known violation shows `Violation` plus an "Incomplete evaluation: currency mismatch on rule R-4" notice.
7. Contrast: all tokens verified ≥ 4.5:1 for text and ≥ 3:1 for icons/borders in light and dark themes (checked by an automated token test in CI).

---

## 9. State matrix (loading, empty, error, unavailable)

| Region | Loading | Empty | Error | Unavailable |
|---|---|---|---|---|
| Lists (expenses, queue, members, audit) | Skeleton rows, `aria-busy=true` | Message + primary action ("No expenses match these filters" + "Clear filters"; "You have no expenses yet" + "New expense") | `ErrorState` with problem title/detail, correlation id, Retry | n/a |
| Policy panel | Skeleton | n/a (always exists post-submit, else `NOT_EVALUATED`) | Retry | Assessment failure status with reason (AC-05.1): "Assessment failed: reason" |
| Duplicate panel | Skeleton | "No match" is a **result**, not empty state | Retry | Assessment failure status |
| ML panel | `PENDING` state with live status | n/a | Retry fetch | `FAILED`/`UNAVAILABLE` with error code and Retry (authorized) |
| AI explanation | "Generating…" (aria-live), cancel not supported | "No explanation requested yet" + button | Request failure message | `UNAVAILABLE` (provider disabled/timeout/rate limit; `ACCESS_REVOKED_DURING_GENERATION` surfaces as the normal 403/404) / `WITHHELD`; deterministic summary remains; out-of-date (derived) shows Regenerate |
| Monitoring metrics | Skeleton cards | "No inference in this period" | Retry | "Unavailable" with reason for any zero denominator (coverage, usefulness) / "Insufficient reference data" |
| Forms | Disabled submit with spinner and `aria-busy` | n/a | Field errors + summary | n/a |

---

## 10. Money, dates and numbers

- All monetary values arrive as **decimal strings** (e.g. `"350.00"`) with an ISO-4217 `currency` code. The SPA never converts to `number` for arithmetic, comparison or rounding. Server-computed values (excess `"330.00"`, limits) are displayed verbatim.
- `MoneyText` renders `"{currency} {amount}"` using the string as given; optional grouping uses string manipulation of the integer part only (`1234.50` → `1,234.50`), with locale-independent decimal point in MVP. Minor-unit digit count from a static currency table in `shared/lib/money.ts` (CAD 2, USD 2, EUR 2, JPY 0, …) used only for **input validation**.
- Form input is validated by Zod regex `^\d{1,15}(\.\d{1,N})?$` where N = currency minor units (re-evaluated when the currency changes), `> 0` via string comparison (`/[1-9]/` present), never `parseFloat`. An `<input type="text" inputMode="decimal">` is used (not `type="number"`, which coerces to float and loses precision).
- Comparisons (e.g. amount range filter) are sent as strings; sorting by amount is server-side.
- Dates: `transactionDate` is a date-only string in tenant-local calendar; timestamps are UTC ISO strings rendered with `Intl.DateTimeFormat` using the **tenant time zone** from the session, with the zone abbreviation shown on audit/timeline screens. Future-date check is only a UX hint; the server decides.
- A lint rule (`no-restricted-syntax`) forbids `parseFloat`, `Number(` and `toFixed` in files matching `*money*`, `*amount*`, and feature components under `expenses|policies|review`, with a Vitest unit test for `money.ts`.

---

## 11. Error handling (problem+json)

All API errors are `application/problem+json` with a stable `code` (catalogue in [10](10-API-Specification.md)). `baseQuery` normalises them into `ApiError {status, code, title, detail, correlationId, errors?: {field, code, message}[]}`.

| HTTP | Typical `code` | UI behaviour |
|---|---|---|
| 400/422 | `MALFORMED_REQUEST`, `VALIDATION_FAILED` (field codes `INVALID_SCALE`, `DATE_IN_FUTURE`, `INVALID_RULE`, ...), `ACKNOWLEDGEMENT_REQUIRED`, `IDEMPOTENCY_KEY_REUSED` (blank decision reason is `VALIDATION_FAILED`) | Map `errors[].field` to RHF fields via `setError`; focus the first invalid field; show error summary at top with links |
| 401 | `AUTHENTICATION_REQUIRED`, `SESSION_EXPIRED` | Clear session, redirect to login with `next` |
| 403 | `ACCESS_DENIED`, `TENANT_SUSPENDED`, `SELF_REVIEW_FORBIDDEN`, `CSRF_TOKEN_INVALID` | Dedicated messages; `TENANT_SUSPENDED` blocking state; CSRF handled per section 5 |
| 404 | `RESOURCE_NOT_FOUND` | Generic "not found or you do not have access" page (identical for cross-tenant, AC-01.2) |
| 409 | `STALE_VERSION`, `REVISION_NOT_CURRENT`, `INVALID_STATE_TRANSITION`, `IDEMPOTENCY_IN_PROGRESS`, `ML_ASSESSMENT_NOT_RETRYABLE`, `ML_ASSESSMENT_IN_PROGRESS`, `NO_ACTIVE_MODEL`, `POLICY_VERSION_OVERLAP` | Refetch affected tags; explain what changed; keep user's input |
| 409 | `EVIDENCE_CHANGED` | Decision dialog flow of section 7.4.2: refresh evidence, clear and re-ask acknowledgements, keep the reason |
| 4xx | invitation redemption failures (one generic code, name owned by [10](10-API-Specification.md)) | Single generic message of section 7.7; never reveal the cause |
| 429 | `RATE_LIMITED`, `EXPLANATION_RATE_LIMITED`, `EXPLANATION_BUDGET_EXCEEDED` | Message with retry-after where given; LLM panel keeps the deterministic summary |
| 5xx/network | `INTERNAL_ERROR`, `SERVICE_UNAVAILABLE` | `ErrorState` with correlation id and Retry; financial actions never auto-retried without idempotency key |

Unknown codes fall back to the problem `title` + `detail`. Server `detail` is rendered as text. A top-level React error boundary per route shows a recovery card (Reload, Go home) and logs nothing sensitive (no payload/body) to the console. Correlation id is displayed in a copyable "Details" disclosure.

---

## 12. Accessibility (WCAG 2.1 AA, AC-12.5)

- **Semantics:** MUI components + native elements; landmarks (`header`, `nav`, `main`), one `h1` per page, ordered headings; panels use `section` with `aria-labelledby`. Tables use real `<table>` with `scope`, captions and sortable headers as `button`s with `aria-sort`.
- **Keyboard:** All flows operable without a mouse; visible focus ring (≥ 3:1) never removed; skip-to-content link; no keyboard traps; dialogs trap focus properly (MUI Modal) and restore focus to the invoking control; `Esc` closes non-destructive dialogs.
- **Forms:** every input has a visible `<label>`; required marked in text ("required"), not only `*`; hints via `aria-describedby`; errors via `aria-invalid` + `aria-describedby` + an error summary (`role="alert"` only on submit failure) that receives focus; autocomplete tokens where relevant.
- **Focus management:** on route change focus moves to the `h1` (`tabIndex=-1`); after a decision succeeds focus moves to the status banner; after a validation failure focus goes to the first invalid field.
- **Async status:** a single `LiveRegion` (`aria-live="polite"`, `aria-atomic="true"`) announces ML status transitions, explanation generation results and background refresh outcomes; error states use `role="alert"`. Polling updates announce only on **status change**, not every poll.
- **Not color alone:** section 8; charts have patterns/labels and a data-table alternative.
- **Contrast and resizing:** AA contrast in light and dark; reflow at 320 px width; text resize to 200 % without loss; respects `prefers-reduced-motion` (skeleton shimmer disabled).
- **Language:** `lang="en"`; i18n not in MVP.
- **Automated checks:** `vitest-axe` on every page-level component test (zero violations at "serious/critical"), `@axe-core/playwright` on the key e2e screens (login, expense editor, review detail, decision dialog, policy editor); manual keyboard walkthrough recorded as a checklist in `doc/evidence/a11y-manual.md` for AC-12.5.

---

## 13. Testing (details and traceability in [13](13-Testing-Strategy-and-Traceability.md))

| Level | Tooling | Focus |
|---|---|---|
| Unit | Vitest | `money.ts`, Zod schemas (boundary amounts `350.00`, `350.01`, scale per currency, JPY `0` digits), problem+json normaliser, permissions helper, view-model mappers (assessment → badge/state) |
| Component | Vitest + RTL + `user-event` | SignalPanel states (including ML `PENDING`/`FAILED` never rendering a score or "Low"), DecisionDialog acknowledgement logic and `EVIDENCE_CHANGED` re-ask, AI panel (fact sentence rendered distinct from AI note, derived current/stale display), retry/reassess button matrix (D14), invitation page (fragment read and cleared, NEW_ACCOUNT and EXISTING_ACCOUNT, generic failure), monitoring zero-denominator UNAVAILABLE, ExpenseForm validation, filter bars |
| Integration | RTL + MSW | Page-level flows against MSW handlers that replay real problem+json shapes (shared contract fixtures also used by backend contract tests); polling behaviour with fake timers (PENDING → SUCCEEDED), 409 conflict handling, 401 redirect, tenant switch resets cache, CSRF header presence |
| Accessibility | `vitest-axe`, Playwright axe | zero serious/critical violations; focus restoration assertions |
| Contract | OpenAPI typings (`openapi-typescript`) generated from [10](10-API-Specification.md) spec in CI | compile-time check that DTO usage matches the API |
| E2E | Playwright (in `e2e/`) | demo scenarios against the compose stack ([13](13-Testing-Strategy-and-Traceability.md)) |

MSW handlers live in `src/test/handlers/` and are the only HTTP double in the SPA; no `fetch` mocking ad hoc. Test IDs: prefer role/label queries; `data-testid` only for repeated structural regions (`signal-policy`, `signal-duplicate`, `signal-ml`, `signal-ai`, `evidence-summary`).

---

## 14. Build and delivery

- `npm run dev` (Vite proxy to gateway/core-api), `npm run build` (static bundle served by Nginx image, see [12](12-Deployment-DevOps-Observability.md)), `npm run lint`, `npm run typecheck`, `npm test`.
- Environment: no secrets in the SPA bundle (AC-09.9). Only `VITE_APP_VERSION`; API base is same-origin `/api`.
- Security headers (CSP `default-src 'self'`, `frame-ancestors 'none'`, `X-Content-Type-Options`) set at Nginx; the SPA needs no inline scripts (CSP-compatible; MUI/emotion configured with a CSP nonce or static extraction as needed).
- Code splitting per route group (admin, review, audit, monitoring) to keep the initial bundle small.

---

## 15. Open points / assumptions

1. Names that exist in [10](10-API-Specification.md) are used verbatim. [10](10-API-Specification.md) was still being edited when this revision was made; the following names come from [01 section 12](01-Architecture-Overview.md) or are **proposed here** and must be confirmed in the consistency pass: `evidenceToken` (response of `GET .../assessments`, request field of the decision), `viewedExplanationId` (decision request), `409 EVIDENCE_CHANGED`, `GET {t}/expenses/{expenseId}/history` (D12), ack codes `POLICY_VIOLATION`, `ASSESSMENT_INCOMPLETE`, `POSSIBLE_DUPLICATE`, `ELEVATED_ML_RISK`, `ASSESSMENT_UNAVAILABLE` (D9), `ML_ASSESSMENT_IN_PROGRESS`, `NO_ACTIVE_MODEL`, `ML_ASSESSMENT_NOT_RETRYABLE` (D14), `feedbackAsOf` and `status: UNAVAILABLE` in monitoring (D16), `ACCESS_REVOKED_DURING_GENERATION` (D15).
2. **Names follow [10](10-API-Specification.md):** explanation DTO of 4.4 (`current`/`stale`/`staleReason`, `fact`, priority `HIGH|MEDIUM|LOW`, `recommendedChecks[] {code, refs, note, text}`, `limitations[] {code, text}`), invitation endpoints and DTOs (issue, reissue, revoke, redeem with `mode` `NEW_ACCOUNT` | `EXISTING_ACCOUNT`, one generic failure `422 INVITATION_INVALID`), the tenant-admin administrative audit endpoint, and the explanation POST without `Idempotency-Key`; any remaining difference is resolved in favour of 10.
3. Real-time updates use polling, not SSE/WebSocket (no broker in the architecture).
4. The `AUDITOR` read-only policy view and `REVIEWER` monitoring access follow the requirements; the final permission matrix is owned by [05](05-Security-and-Tenancy.md). Employee exclusion from evidence summary, duplicate, ML and explanation content (D10) is assumed there.
5. Expense `country` is a required field in the editor because policy rules use it (ISO-3166 alpha-2 per the canonical vocabulary).
6. Charting library (MUI X Charts vs Recharts) is a build-time choice; the accessibility requirements (patterns, data table fallback) are binding either way.
7. Production invitation delivery (token to the email owner rather than handed over by the admin, D5) is out of MVP scope; the UI text "Hand this token to the invited person yourself" reflects the documented limitation.

---

## Change log 1.0-rc1

| ID | Change | Sections |
|---|---|---|
| D1 / SG-001 | Decision dialog sends `evidenceToken` and `viewedExplanationId`; `409 EVIDENCE_CHANGED` refreshes evidence, clears and re-asks acknowledgements | 6.2, 7.4.1, 7.4.2, 11 |
| SG-003 / D3 | Explanation panel shows server-rendered fact sentence per finding, AI note and summary labelled AI-generated, checks from the authorized catalogue | 7.4.1, 8, 9 |
| SG-004 / D4 | No `is_current`; current/stale shown from derived API fields | 6.2, 7.4.1, 8 |
| SG-005 / D5 | Invitation landing page (fragment token, NEW_ACCOUNT / EXISTING_ACCOUNT with consent, generic failure); members screen with INVITED status, reissue, revoke; no tenant-admin credential reset | 2, 3, 7.2, 7.7, 11 |
| SG-006 / D6 | Explanation request without idempotency key, no auto-retry | 7.4.1 |
| SG-009 / D9 | Acknowledgement codes aligned (`ASSESSMENT_INCOMPLETE` vs `ASSESSMENT_UNAVAILABLE`) | 7.4.2 |
| SG-010, SG-012 / D10, D12 | Employee and reviewer workflow history view, auditor journey, tenant-admin administrative audit; employees receive no evidence panels | 3, 7.3, 7.4.1, 7.5 |
| SG-013 / D13 | No draft deletion | 7.3 |
| SG-014 / D14 | Retry and reassess buttons enabled per state matrix | 6.4 |
| SG-015 / D15 | Access revoked during generation surfaces as normal 403/404 | 7.4.1, 9 |
| SG-016 / D16 | Monitoring: coverage and usefulness labelled with denominators, UNAVAILABLE for zero denominators, disclaimer | 7.6, 9 |
| SG-018 / D18 | Explanation request REVIEWER only; blank reason `VALIDATION_FAILED`; `REVISION_NOT_CURRENT` | 7.4.1, 7.4.2, 11 |
| Version | Status and version set to 1.0-rc1 (candidate baseline) | header |
| Consistency pass | 7.4.1, 9, 11 (open point 2): explanation DTO names taken from 10 section 4.4, 429 explanation codes added |

**1.0:** C1/C2/C3 baseline corrections. C2: 6.1a request timeouts (default 30 s, explanation 90 s).
