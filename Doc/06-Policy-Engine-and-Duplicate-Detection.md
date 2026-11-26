# SpendGuard AI — Policy Engine and Duplicate Detection

**Status:** 1.0 (Design Baseline) · **Version:** 1.0 · **Date:** 2026-11-25
**Binding decisions:** [01 §12](01-Architecture-Overview.md) (D1-D18). This document owns policy and duplicate semantics and the **publish validation rules** (section 8); wire codes and HTTP statuses are owned by [10](10-API-Specification.md).
**Parent:** [01-Architecture-Overview.md](01-Architecture-Overview.md) (canonical) · **Requirements:** FR-03, FR-05, AC-03.x, AC-05.x ([SpendGuard_AI_Requirements.md](SpendGuard_AI_Requirements.md))
**Related:** [04 Data Model](04-Data-Model.md) (tables/indexes), [03 Backend](03-Backend-Component-Design.md) (modules/transactions), [07 Workflow](07-Expense-Lifecycle-and-Review-Workflow.md), [10 API](10-API-Specification.md) (error codes), [13 Testing](13-Testing-Strategy-and-Traceability.md)

Both engines are **pure, deterministic, synchronous** components executed inside the submit transaction (ADR-007). They produce two independent, immutable assessments per frozen revision. Neither uses ML output; neither approves or rejects anything.

---

## 1. Components and flow

```mermaid
flowchart LR
    subgraph expense["expense module"]
        SUB[SubmissionService]
    end
    subgraph policy["policy module"]
        PVR[PolicyVersionResolver]
        PE[PolicyEvaluator<br/>pure function]
        RM[RuleMatcher]
        LE[LimitEvaluator]
        RD[ResultDeriver]
    end
    subgraph assessment["assessment module"]
        CTX[EvaluationContextFactory]
        ORG[OrgUnitHierarchy<br/>ancestor chain]
        DD[DuplicateDetector]
        MN[MerchantNormalizer]
        SW[AssessmentWriter]
    end
    DB[("SQL Server")]

    SUB --> CTX
    CTX --> ORG
    CTX --> MN
    SUB --> PVR
    PVR -->|policy versions + rules| DB
    SUB --> PE
    PE --> RM --> LE --> RD
    SUB --> DD
    DD --> MN
    DD -->|applock + match query| DB
    PE --> SW
    DD --> SW
    SW -->|"policy_assessment*, duplicate_assessment*"| DB
```

```mermaid
flowchart TD
    A[Submit revision N<br/>inside one transaction] --> B[Validate + freeze revision<br/>normalize merchant, snapshot unit/role]
    B --> C[Build EvaluationContext<br/>tx date, category, country, role,<br/>org-unit ancestor chain, amount, currency]
    C --> D[Resolve policy versions<br/>greatest effective_from <= tx date per policy]
    D --> E[PolicyEvaluator<br/>applicability, limits, derivation]
    C --> F[Acquire applock on match key<br/>then query exact matches]
    E --> G[Persist policy_assessment<br/>+ versions + rule results]
    F --> H[Persist duplicate_assessment<br/>+ matches]
    G --> I[ML task to outbox, status SUBMITTED, audit]
    H --> I
    I --> J[Commit]
```

The two assessments are independent: AC-05.4 (duplicate with compliant policy and violation without duplicate) holds because neither reads the other's output.

---

## 2. Evaluation context (inputs)

`EvaluationContext` is built once per frozen revision and is the *only* input to the policy evaluator besides the loaded policy versions:

| Field | Source | Notes |
|---|---|---|
| `tenantId` | revision | |
| `transactionDate` | `expense_revision.transaction_date` | tenant-local calendar date |
| `category` | `category_code` | upper-case |
| `country` | `country` | ISO alpha-2 upper-case |
| `employeeRole` | snapshot `employee_role_code` | grade at submission time |
| `orgUnitChain` | ancestors of the owner's `org_unit_id` | ordered `[unit, parent, ..., root]`; empty if the owner has no unit |
| `amount` | `amount` | `BigDecimal`, scale = currency minor units |
| `currency` | `currency` | upper-case ISO-4217 |

The context is serialized into `policy_assessment.context_json` (§7). Because the chain, role and unit are snapshotted, later org-tree edits or membership changes cannot alter a historical result.

---

## 3. Policy version selection

**Rule (ADR-008, FR-03):** every policy of the tenant contributes *at most one* version: the `PUBLISHED` version with the **greatest `effective_from` that is <= the transaction date**. Drafts never participate.

```text
function resolveVersions(tenantId, txDate):           # txDate: LocalDate
    result = []
    for each policy p of tenant:                       # ordered by p.id for determinism
        candidates = [v in p.versions where v.status == PUBLISHED and v.effective_from <= txDate]
        if candidates is empty: continue               # policy not yet in force for this date
        v = candidates.maxBy(effective_from)           # unique: UX_policy_version_effective
        result.add(v)
    return result                                      # may be empty
```

```sql
-- served by IX_policy_version_resolve
SELECT pv.id, pv.policy_id, pv.version_no, pv.effective_from
FROM policy_version pv
WHERE pv.tenant_id = @tenant AND pv.status = 'PUBLISHED' AND pv.effective_from <= @txDate
  AND pv.effective_from = (SELECT MAX(x.effective_from) FROM policy_version x
                           WHERE x.tenant_id = pv.tenant_id AND x.policy_id = pv.policy_id
                             AND x.status = 'PUBLISHED' AND x.effective_from <= @txDate);
```

Semantics and decisions:

- **Date vs. time zone.** The transaction date is a *calendar date in the tenant's local calendar* (the employee enters the date on the receipt); `effective_from` is also a tenant-local calendar date. They are compared as plain dates; no instant conversion occurs, so DST and UTC offsets cannot shift a boundary. The tenant IANA zone (`tenant.time_zone`) is used for (a) "transaction date not in the future" = `txDate <= LocalDate.now(clock, zone)`, and (b) the publication-date checks in §8. The *submission* date never influences version selection (AC-03.4).
- **Boundary:** `effective_from` is inclusive. A version is in force on the day it becomes effective; the previous version applies through the preceding day.
- **No version in force for any policy** (no policies, only drafts, or all `effective_from` after the date) leads to `NO_APPLICABLE_POLICY`.
- The set of chosen `(policy_id, policy_version_id)` pairs is stored per assessment (`policy_assessment_policy_version`).

---

## 4. Rule applicability

A rule *applies* when **all** of its non-null dimensions match (AND); a null dimension matches anything (FR-03).

```text
function applies(rule, ctx):
    return (rule.category    is null or rule.category    == ctx.category)
       and (rule.country     is null or rule.country     == ctx.country)
       and (rule.employeeRole is null or rule.employeeRole == ctx.employeeRole)
       and (rule.orgUnit     is null or rule.orgUnit in ctx.orgUnitChain)   # unit itself or any ancestor
```

Currency is **not** an applicability dimension: a rule whose scope matches is applicable regardless of currency, and the currency question is answered during limit evaluation (so a mismatch is *recorded*, not silently skipped; AC-03.7).

All strings compare exactly (codes are stored upper-case and validated).

### 4.1 Decision: organizational-unit scope includes descendants

A rule scoped to unit `U` applies to expenses whose owner belongs to `U` **or any descendant of `U`** (`orgUnit in ctx.orgUnitChain`).

Justification:
- Org units are a tree (`org_unit.parent_id`); the natural administrative statement is "Engineering has a lower meal limit", which must cover `Engineering / Platform` and units added later. Exact-unit matching would force copying the rule to every sub-unit and silently leave new sub-units uncovered, i.e. false compliance by omission.
- It stays deterministic: the ancestor chain is computed at submission and stored in the snapshot.
- Trade-off accepted: a rule cannot be *relaxed* for a child unit, because the parent's limit still applies and the strictest applicable limit decides (any exceeded limit is a violation, FR-03). Per-unit exceptions would need "most-specific-wins" semantics, which the requirements do not define and which conflict with "evaluate all applicable rules"; out of MVP scope.
- An owner with no org unit has an empty chain and therefore matches no unit-scoped rule.

---

## 5. Limit evaluation

```text
function evaluateLimit(rule, ctx):
    if rule.limitCurrency != ctx.currency:
        return Result(outcome = CURRENCY_MISMATCH, excess = null)     # never convert (AC-03.7)
    cmp = ctx.amount.compareTo(rule.limitAmount)                       # BigDecimal exact, scale-insensitive
    if cmp > 0:
        return Result(outcome = EXCEEDS_LIMIT, excess = ctx.amount - rule.limitAmount)
    return Result(outcome = WITHIN_LIMIT, excess = null)               # cmp <= 0: equality is allowed
```

- **Strictly greater is a violation**; `amount == limit` is `WITHIN_LIMIT` (AC-03.2).
- Arithmetic is exact `BigDecimal`; no floating point anywhere. `excess` is exact (`680.00 - 350.00 = 330.00`; `350.01 - 350.00 = 0.01`).
- **Precision validation** (input side, AC-04.2/AC-03.6): amount scale must be <= `currency.minor_units` (CAD: 2 decimals; JPY: 0); limit scale likewise for its currency. `350.001` CAD is rejected at submission rather than rounded.
- **No FX, ever:** a rule can only be evaluated in its configured limit currency. A limit in CAD never evaluates a USD expense.
- Limits are per single expense (per revision). Cumulative limits (per day/month) are out of scope.

---

## 6. Overall result derivation

Let, over all applicable rules `A` (union across the chosen policy versions): `W` = count of `WITHIN_LIMIT`, `E` = count of `EXCEEDS_LIMIT`, `M` = count of `CURRENCY_MISMATCH`.

```text
function derive(versionsChosen, A):
    if versionsChosen is empty:   return (NOT_EVALUATED, incomplete=true, reasons=[NO_APPLICABLE_POLICY])
    if A is empty:                return (NOT_EVALUATED, incomplete=true, reasons=[NO_MATCHING_RULE])
    E, M, W = counts(A)
    if E > 0:                     return (VIOLATION, incomplete = (M > 0), reasons = (M > 0 ? [CURRENCY_MISMATCH] : []))
    if M > 0:                     return (NOT_EVALUATED, incomplete=true, reasons=[CURRENCY_MISMATCH])   # no known violation, some limits unevaluable
    return                         (COMPLIANT, incomplete=false, reasons=[])                              # W > 0, E = 0, M = 0
```

Exhaustive table (every combination of the inputs; `-` means count 0, `+` means >= 1):

| Version(s) in force | Applicable rules | W | E | M | Overall | incomplete | reasons |
|---|---|---|---|---|---|---|---|
| none | n/a | - | - | - | `NOT_EVALUATED` | true | `NO_APPLICABLE_POLICY` |
| yes | none | - | - | - | `NOT_EVALUATED` | true | `NO_MATCHING_RULE` |
| yes | yes | + | - | - | `COMPLIANT` | false | none |
| yes | yes | - | - | + | `NOT_EVALUATED` | true | `CURRENCY_MISMATCH` |
| yes | yes | + | - | + | `NOT_EVALUATED` | true | `CURRENCY_MISMATCH` |
| yes | yes | - | + | - | `VIOLATION` | false | none |
| yes | yes | + | + | - | `VIOLATION` | false | none |
| yes | yes | - | + | + | `VIOLATION` | true | `CURRENCY_MISMATCH` |
| yes | yes | + | + | + | `VIOLATION` | true | `CURRENCY_MISMATCH` |

Properties (all enforced by tests and by `CK_policy_assessment_flags` / `CK_policy_assessment_ne_reason`):
1. `COMPLIANT` is only reachable when at least one rule was positively evaluated within its limit and *nothing* was unevaluable; compliance is never the default.
2. A known violation always wins and is never downgraded by missing evidence; incompleteness is disclosed via `incomplete = true` and the reason.
3. `NOT_EVALUATED` always carries a reason; `NO_APPLICABLE_POLICY` and `NO_MATCHING_RULE` are mutually exclusive with each other and with `CURRENCY_MISMATCH` (a mismatch needs an applicable rule).
4. All rule results (within, exceeded, mismatched) are persisted, so "all detected violations are visible" (AC-03.3). The overall status is derived from, never a substitute for, the per-rule rows.
5. Policy outcome is independent of the duplicate flag and of any ML result (AC-05.4).

Downstream use (07): `VIOLATION`, `NOT_EVALUATED`, or `incomplete = true` each require acknowledgement to approve (AC-06.4: "known violation ... or incomplete assessment"). `NOT_EVALUATED` is shown as "not evaluated" with its reason, never as compliant or as a pass (AC-03.7, AC-12.3).

---

## 7. Assessment snapshot

Persisted per revision, append-only (tables in 04 §3.4). Together they answer AC-03.5 ("exact policy version, matched rules, values and outcomes") without reading any live policy table.

| Stored | Where | Content |
|---|---|---|
| Context | `policy_assessment.context_json` | `engineVersion`, `transactionDate`, `tenantTimeZone`, `category`, `country`, `employeeRole`, `orgUnitChain` (ids), `amount` (fixed-scale string), `currency` |
| Versions | `policy_assessment_policy_version` | `(policy_id, policy_version_id)` for every chosen version (plus `versionNo`, `effectiveFrom` echoed in `context_json.versions` for self-containment) |
| Per applicable rule | `policy_assessment_rule_result` | `rule_id`, `policy_version_id`, `outcome`, `evaluated_amount`, `limit_amount`, `limit_currency`, `expense_currency`, `excess_amount`, and `rule_snapshot_json` (complete rule definition: dimensions, limit, currency, sort order) |
| Overall | `policy_assessment` | `overall_result`, `incomplete`, `reasons_json`, `input_hash`, `result_hash`, `engine_version`, `evaluated_at` |

Example `context_json` (CAD 680 hotel):

```json
{
  "engineVersion": "1",
  "transactionDate": "2026-11-20",
  "tenantTimeZone": "America/Toronto",
  "category": "HOTEL",
  "country": "CA",
  "employeeRole": "STAFF",
  "orgUnitChain": ["0192...-unit-sales-east", "0192...-unit-sales"],
  "amount": "680.0000",
  "currency": "CAD",
  "versions": [
    { "policyId": "0192...-p-travel", "policyVersionId": "0192...-pv-2", "versionNo": 2, "effectiveFrom": "2026-01-01" }
  ]
}
```

Example rule result row (shown as JSON): `{"ruleId":"...","outcome":"EXCEEDS_LIMIT","evaluatedAmount":"680.0000","limitAmount":"350.0000","limitCurrency":"CAD","excessAmount":"330.0000"}`.

Draft edits and later publications cannot change these rows: `policy_version`/`policy_rule` are immutable once published, and the assessment copies everything it needs, so even a hypothetical row loss in the policy tables would not change the stored evidence.

---

## 8. Publication validation

Publishing converts the single open draft of a policy to `PUBLISHED`. Validation is performed by the application in the publish transaction, after taking `sp_getapplock('policy-publish:' + policy_id)` (serializes two administrators publishing the same policy); `TR_policy_version_guard` and `UX_policy_version_effective` are the final safety net (04 §3.3).

Policy-version timeline rules (design decision):
- The effective date must be **strictly after the latest published `effective_from` of the same policy** (append-only timeline; no gaps or interleaving possible).
- For a policy's **second and later** versions the date must also be **>= tenant-local today** (no retroactive changes, so an expense already assessed under version X can never "belong" to a retroactively inserted version). The **first** version of a policy may be dated in the past so a tenant can start with historical expenses; earlier assessments cannot exist under that policy.
- Because versions form a chain by `effective_from`, intervals `[effective_from, next_effective_from)` can never overlap; the only possible ambiguity (same date twice) is rejected by the unique index.

**Ownership (D18).** This section is the semantic owner of the publish validation rules below (conditions, timeline rules, tenant-time-zone semantics). [10](10-API-Specification.md) owns the wire contract: it defines each code and its HTTP status and links back here. The codes `POLICY_EFFECTIVE_DATE_NOT_AFTER_LATEST`, `POLICY_EFFECTIVE_DATE_IN_PAST`, `POLICY_DRAFT_EXISTS` and `POLICY_VERSION_NOT_DRAFT` are named here verbatim and added to 10. "Tenant-local today" uses the tenant time zone, which is **immutable** after tenant creation (D18), so the rule cannot change meaning retroactively.

Validation conditions (stable `code` values in the RFC 9457 `problem+json` with field pointers for the UI; the HTTP column is indicative, 10 is authoritative):

| Code | Condition | HTTP (indicative) |
|---|---|---|
| `POLICY_VERSION_NOT_DRAFT` | publish/edit a version that is not `DRAFT` | 409 |
| `POLICY_DRAFT_EXISTS` | creating a second open draft for a policy | 409 |
| `POLICY_NAME_DUPLICATE` | policy name already used in the tenant | 409 |
| `POLICY_EFFECTIVE_DATE_REQUIRED` | missing `effectiveFrom` on publish | 422 |
| `POLICY_EFFECTIVE_DATE_MALFORMED` | not a valid ISO-8601 calendar date (e.g. `2026-02-30`, `31/12/2026`) | 422 |
| `POLICY_EFFECTIVE_DATE_CONFLICT` | another published version of the policy already has this `effectiveFrom` | 409 |
| `POLICY_EFFECTIVE_DATE_NOT_AFTER_LATEST` | not strictly after the latest published date | 422 |
| `POLICY_EFFECTIVE_DATE_IN_PAST` | non-first version dated before tenant-local today | 422 |
| `POLICY_VERSION_HAS_NO_RULES` | publishing a draft without rules | 422 |
| `RULE_LIMIT_INVALID` | `limitAmount` missing, <= 0, not decimal, or more than 4 fraction digits | 422 |
| `RULE_LIMIT_SCALE_EXCEEDS_CURRENCY` | fraction digits exceed the currency's minor units (e.g. JPY 10.5) | 422 |
| `RULE_CURRENCY_UNSUPPORTED` | currency absent from `currency` or `is_supported = 0` | 422 |
| `RULE_CATEGORY_UNKNOWN` / `RULE_COUNTRY_UNKNOWN` / `RULE_EMPLOYEE_ROLE_UNKNOWN` / `RULE_ORG_UNIT_UNKNOWN` | dimension value not defined in this tenant (or org unit inactive) | 422 |
| `RULE_DUPLICATE_DEFINITION` | identical dimensions and currency already in this version (`UQ_policy_rule_definition`) | 409 |

All errors are collected and returned together (not first-failure-only) so an administrator can fix a draft in one pass (AC-03.6). Draft creation, edits and publication are authorized (`TENANT_ADMIN`) and audited (AC-03.8); validation failures are audited as `FAILURE` events.

---

## 9. Determinism guarantees (AC-05.5)

1. **Pure function.** `PolicyEvaluator.evaluate(context, versions)` takes only the context and the loaded version/rule snapshots; it uses no clock, randomness, locale, DB access or ML data. Time zones are applied before the call (context building).
2. **Total ordering.** Policies sorted by `policy_id`; rules by `(policy_version_id, sort_order, rule_id)`; persisted result rows and the canonical JSON use that order. Overall result does not depend on order anyway (it is a function of counts).
3. **Exact arithmetic** (`BigDecimal`, `compareTo`), fixed-scale serialization (`amount` as string, scale 4), `Locale.ROOT` for any string operation.
4. **Hashes.** `input_hash` = SHA-256 of the canonical JSON of the context plus the sorted `(ruleId, ruleSnapshot)` list; `result_hash` = SHA-256 of canonical JSON of `(overall, incomplete, reasons, per-rule outcomes and excess)`. Re-evaluating identical input must reproduce both hashes; a property test (`Evaluate(Snapshot(x)) == x`) and a "replay from stored snapshot" test assert this.
5. **Replay does not need live tables.** A verification routine rebuilds the evaluator input from `context_json` + `rule_snapshot_json` and compares `result_hash`; it works after policies have been superseded.
6. **Immutability.** Assessments are append-only (`DENY UPDATE/DELETE`); one per revision (`UQ_policy_assessment_revision`); a new policy version or a changed draft only affects revisions submitted afterwards.
7. **`engine_version`** is stored; any semantic change to the evaluator increments it, so old results stay interpretable.

---

## 10. Worked examples (policy engine)

Assume tenant `acme-demo` (CAD, `America/Toronto`), policy **Travel & Expenses** with version 1 (effective 2026-01-01): R1 hotel limit CAD 350 (any country/role/unit), R2 meals limit CAD 80. Employee role `STAFF`, country `CA`, unit `Sales/East`. "Today" is 2026-11-25.

| # | Scenario (requirements §7) | Context | Applicable rules and outcomes | Overall |
|---|---|---|---|---|
| 1 | Ordinary | HOTEL, CAD 120, 2026-11-20 | R1: 120 vs 350 -> `WITHIN_LIMIT` | `COMPLIANT`, incomplete=false |
| 2a | Boundary equal | HOTEL, CAD 350.00 | R1: `350.00.compareTo(350.00) = 0` -> `WITHIN_LIMIT` | `COMPLIANT` (AC-03.2) |
| 2b | Boundary over | HOTEL, CAD 350.01 | R1: 350.01 > 350.00 -> `EXCEEDS_LIMIT`, excess `0.01` | `VIOLATION`, incomplete=false |
| 3 | Violation | HOTEL, CAD 680 | R1: `EXCEEDS_LIMIT`, excess `330.00` | `VIOLATION`; an LLM explanation must say CAD 680, limit CAD 350, excess CAD 330 (AC-09.2); approval needs acknowledgement |
| 4 | Versioning | v2 of the policy: hotel CAD 400, `effective_from = 2026-12-01`, published 2026-11-25 (future date) | see below | |
| 5a | Missing policy | Tenant without any published version, or only a version with `effective_from = 2026-12-01` and tx date 2026-11-20 | no version in force | `NOT_EVALUATED`, incomplete, `NO_APPLICABLE_POLICY` |
| 5b | Missing rule | AIRFARE CAD 500 (v1 only has HOTEL and MEALS rules) | versions chosen, `A` empty | `NOT_EVALUATED`, incomplete, `NO_MATCHING_RULE` |
| 6a | Currency mismatch | HOTEL, USD 300 | R1 applicable, `CAD != USD` -> `CURRENCY_MISMATCH`, no conversion | `NOT_EVALUATED`, incomplete, `CURRENCY_MISMATCH` |
| 6b | Mismatch + known violation | Policy also has R3 hotel limit USD 250; expense HOTEL USD 300 | R1 `CURRENCY_MISMATCH`, R3 `EXCEEDS_LIMIT` excess 50 | `VIOLATION`, **incomplete=true**, reasons `[CURRENCY_MISMATCH]` |

**Scenario 4, versioning in detail** (v1 hotel CAD 350 effective 2026-01-01; v2 hotel CAD 400 effective 2026-12-01):

| Expense | Selected version | Rule outcome | Overall |
|---|---|---|---|
| HOTEL CAD 380, tx 2026-11-30 | v1 (greatest `effective_from` <= 11-30 is 01-01) | 380 > 350 -> exceeds by 30.00 | `VIOLATION` |
| HOTEL CAD 380, tx 2026-12-01 (boundary day, inclusive) | v2 | 380 <= 400 -> within | `COMPLIANT` |
| HOTEL CAD 400.00, tx 2026-12-01 | v2 | equal -> within | `COMPLIANT` |
| HOTEL CAD 400.01, tx 2026-12-01 | v2 | exceeds by 0.01 | `VIOLATION` |
| Revision submitted 2026-12-05 with tx 2026-11-30 (late submission) | v1 (transaction date governs, not submission date) | 380 exceeds 350 | `VIOLATION` |

Publishing v2 on 2026-11-25 leaves the stored assessment of the 2026-11-30 expense (assessed earlier against v1, if it was already submitted) untouched: its `policy_assessment_policy_version` row points at v1 and its snapshot is a copy. (Real expenses with tx date 2026-12-01 can only be submitted from that day on, because future dates are rejected; seeded fixtures use the simulated clock, 04 §8.)

**Overlapping applicable rules (AC-03.3).** Add R4: hotel, country `CA`, role `STAFF`, CAD 300; R5: hotel, unit `Sales` (matches `Sales/East` by descent), CAD 330. Expense HOTEL CAD 320, CA, STAFF, unit `Sales/East`: R1 within (320 <= 350), R4 exceeds by 20.00, R5 within (320 <= 330) -> `VIOLATION`; all three rows stored and visible. An employee in unit `Finance` is not affected by R5; an employee with role `MANAGER` is not affected by R4; an expense in `DE` is not affected by R4.

**Combined with duplicates (AC-05.4).** The CAD 120 hotel expense (COMPLIANT) submitted twice by the same employee (§12 example) yields `COMPLIANT` + `POSSIBLE_DUPLICATE`; a unique CAD 680 hotel expense yields `VIOLATION` + `NO_MATCH`.

---

## 11. Duplicate detection

### 11.1 Scope

Each frozen revision receives exactly one `duplicate_assessment` (`NO_MATCH` / `POSSIBLE_DUPLICATE`) with zero or more `duplicate_match` rows. Duplicates are **advisory**: nothing is rejected or blocked automatically (requirements §7).

### 11.2 Merchant normalization (`MerchantNormalizer`, `normalization_version = 1`)

```text
function normalize(merchant):                       # merchant: String as entered
    s = Normalizer.normalize(merchant, NFKC)         # compatibility composition: full-width, ligatures, NBSP to space, composed accents
    s = s.toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT)   # case-fold approximation (e.g. "STRASSE" == "Straße" == "strasse")
    s = Normalizer.normalize(s, NFKC)                # re-compose any sequences produced by case mapping
    s = s.replaceAll("[\\p{White_Space}\\p{Cc}\\p{Cf}]+", " ")   # collapse all whitespace/control/format chars to one space
    s = s.strip()                                    # trim ends
    if s is empty or s.length > 400: reject (MERCHANT_INVALID)   # NFKC can expand some characters
    return s
```

- Matches FR-05 ("trimming, case-folding and collapsing whitespace") and adds Unicode NFKC so visually identical merchant strings compare equal; punctuation and word order are **not** altered (documented limitation; handled by optional fuzzy matching, §11.7).
- Implemented once in the backend (JDK only, no ICU dependency); the result is stored in `expense_revision.merchant_normalized` (compared with a BIN2 collation, 04 §1). The ML service receives the stored value and never re-normalizes it.
- Test vectors: `"  Hilton   Toronto "` -> `hilton toronto`; `"HILTON TORONTO"` -> `hilton toronto`; `"ＨＩＬＴＯＮ Toronto"` -> `hilton toronto`; `"Straße Café"` (composed) and `"Strasse Café"` (decomposed) -> `strasse café` in both cases; `"   "` -> rejected.

### 11.3 Match key (exact baseline, FR-05)

Two submitted records are possible duplicates when all of the following are equal, **within the same tenant**:

| Component | Comparison |
|---|---|
| `tenant_id` | equal (always in the predicate; identical records in another tenant never match, AC-05.3) |
| employee (`employee_membership_id`) | equal |
| `merchant_normalized` | equal (binary) |
| `category_code` | equal |
| `transaction_date` | equal |
| `currency` | equal |
| `amount` | equal (`DECIMAL`, exact) |

`match_key_hash = SHA-256(tenantId | employeeMembershipId | merchantNormalized | category | txDate | currency | amount@scale4)` is stored on the assessment and is the lock resource (§11.6).

### 11.4 Exclusions and candidate selection (decisions)

1. **Same expense and its own revisions are excluded:** candidates must satisfy `e2.id <> e.id` (all revisions of `e` are therefore excluded, AC-05.2). `CK_duplicate_match_other` also enforces this at the table.
2. **Drafts are ignored:** only *frozen* revisions (`submitted_at IS NOT NULL`) are considered; an expense that has never been submitted has none.
3. **Which revision of another expense counts:** the **latest frozen (submitted) revision** of each other expense (`expense.last_submitted_revision_no`), regardless of that expense's current status, as long as it has one. Included statuses: `SUBMITTED`, `NEEDS_CLARIFICATION`, `APPROVED`, `REJECTED`. Rationale: the latest submitted values are the expense's current claim (earlier revisions were superseded and corrected); `REJECTED` and `APPROVED` expenses must be matchable, since re-claiming a rejected or already approved expense is precisely the case worth flagging; an expense returned for clarification whose employee is editing a new draft still has its last submitted revision as evidence. Matching only the latest revision also avoids reporting the same other expense several times.
4. Same-employee scope is part of the key (FR-05), so cross-employee coincidences (two colleagues at one dinner) are never flagged by the baseline.
5. The match is evaluated at submission time against *committed* data; the assessment is not re-written later when subsequent submissions arrive (append-only). Only the later submission carries the flag ("second is flagged", requirements §7). Reviewers can still see "matched by a later submission" via `IX_duplicate_match_matched`.
6. Maximum 20 `duplicate_match` rows are stored, newest first; `match_count` holds the real total.

### 11.5 Query and index

```sql
SELECT TOP (21) e2.id AS matched_expense_id, r2.id AS matched_revision_id, r2.revision_no, r2.submitted_at
FROM expense_revision AS r2 WITH (INDEX (IX_expense_revision_match))
JOIN expense AS e2
  ON e2.tenant_id = r2.tenant_id AND e2.id = r2.expense_id
 AND r2.revision_no = e2.last_submitted_revision_no            -- latest frozen revision of the other expense
WHERE r2.tenant_id = @tenantId
  AND r2.employee_membership_id = @employeeId
  AND r2.transaction_date = @txDate
  AND r2.currency = @currency
  AND r2.amount = @amount
  AND r2.category_code = @category
  AND r2.merchant_normalized = @merchantNormalized COLLATE Latin1_General_100_BIN2
  AND r2.submitted_at IS NOT NULL                              -- matches filtered index predicate
  AND r2.expense_id <> @expenseId                              -- excludes current expense and all its revisions
ORDER BY r2.submitted_at DESC;
```

Index (04 §3.4): `IX_expense_revision_match (tenant_id, employee_membership_id, transaction_date, currency, amount, category_code) INCLUDE (merchant_normalized, expense_id, revision_no, id, submitted_at) WHERE submitted_at IS NOT NULL`. All equality predicates are index keys or covered columns, so the lookup is a seek touching only rows for one employee-day; the join to `expense` is a PK seek. Statements use the same literal `submitted_at IS NOT NULL` so the filtered index is eligible.

```text
function detect(ctx, expenseId):
    key = matchKey(ctx)                                        # §11.3
    acquireApplock(hash(key))                                  # §11.6, transaction-scoped
    rows = runQuery(key, expenseId)                            # §11.5
    status = rows.isEmpty ? NO_MATCH : POSSIBLE_DUPLICATE
    store duplicate_assessment(status, match_count = rows.total, normalization_version, match_key_hash)
    store duplicate_match(EXACT_BASELINE) for first 20 rows
    if config.fuzzy.enabled: add fuzzy matches (§11.7)
```

### 11.6 Concurrency: two simultaneous identical submissions

Problem: expenses A and B (same key) are submitted concurrently in different transactions. With `READ_COMMITTED_SNAPSHOT`, neither sees the other's uncommitted frozen revision, so both would report `NO_MATCH`.

Solution: a **transaction-scoped application lock on the match key** serializes duplicate checks for identical keys:

```sql
EXEC @rc = sp_getapplock @Resource = 'dup:' + @matchKeyHash, @LockMode = 'Exclusive',
                         @LockOwner = 'Transaction', @LockTimeout = 10000;
-- @rc < 0 -> abort submission with retryable 503 DUPLICATE_CHECK_BUSY (nothing is persisted)
```

The applock call must be issued inside an already-open transaction: mssql-jdbc does not start an implicit transaction on `EXEC`, and `sp_getapplock` then returns -999 (the shared `Applock` helper opens the transaction first).

The lock is taken *before* the match query and released automatically at commit/rollback. Whichever transaction obtains the lock second runs its query only after the first has committed, so it sees the first record and is flagged. Because each query is a new statement under RCSI, it reads data committed up to its start, which is after the lock grant. Exactly one of the two (the later committer) is flagged; the first is not retroactively changed. Properties: no deadlock between duplicate locks (one lock per transaction, acquired once), no impact on different keys (resource per hash), no table-level serialization. Rejected alternatives: `SERIALIZABLE` range locks (deadlock-prone, blocks unrelated inserts) and a unique constraint on the key (duplicates must be allowed, only flagged). A concurrency integration test (two threads, same key, barrier) asserts exactly one `POSSIBLE_DUPLICATE`; a retry of the *same* revision is handled earlier by idempotency and the frozen-revision rule (AC-04.3, 04 §3.5), not by this lock.

```mermaid
sequenceDiagram
    participant T1 as Tx 1 (expense A)
    participant L as applock dup:KEY
    participant T2 as Tx 2 (expense B)
    participant DB as SQL Server
    T1->>L: acquire (granted)
    T2->>L: acquire (waits)
    T1->>DB: match query (no committed match)
    T1->>DB: insert NO_MATCH, commit
    T1-->>L: release at commit
    L-->>T2: granted
    T2->>DB: match query (sees A committed)
    T2->>DB: insert POSSIBLE_DUPLICATE (matches A), commit
```

### 11.7 Optional fuzzy matching (disabled by default)

`duplicate.fuzzy.enabled=false`. When enabled it only adds rows with `match_type = 'FUZZY'` and `similarity_score` (0..1); it never changes or replaces the exact baseline, and the UI labels it "similar" versus "exact". Proposed rule: same tenant, same employee, same category, currency and amount, `transaction_date` within +/- 3 days, normalized-merchant similarity (Jaro-Winkler) >= 0.92, expenses already matched exactly excluded, same exclusions as §11.4. Candidates come from the same index (leading columns tenant, employee, `transaction_date` range). The assessment status is `POSSIBLE_DUPLICATE` if any match of any type exists; acceptance of the MVP does not depend on it.

---

## 12. Worked examples (duplicate detection)

Tenant `acme-demo`, employee Alice, category HOTEL, currency CAD.

| # | Setup | Result |
|---|---|---|
| D1 | Expense E1 submitted: `"Hilton Toronto"`, 2026-11-20, CAD 120.00, normalized `hilton toronto`. Later Alice submits E2: `"  HILTON   toronto "`, same date/amount | E2: `POSSIBLE_DUPLICATE`, match -> E1 (rev 1), `EXACT_BASELINE`; capitalization and spacing ignored (AC-05.3). E1 keeps `NO_MATCH` |
| D2 | Alice edits E2 after clarification and resubmits (revision 2) with identical values | E2 rev 2 again matches E1 only; E2's own revision 1 is never a match (same expense excluded) |
| D3 | E3 same values but one day later, or CAD 120.01, or different category | `NO_MATCH` |
| D4 | Bob (another employee, same tenant) has the same merchant/date/amount | `NO_MATCH` for the baseline (employee is part of the key) |
| D5 | Tenant `globex-demo` has an identical record | `NO_MATCH`; `tenant_id` is in every predicate (AC-05.3, tenant isolation scenario) |
| D6 | E1 was `REJECTED`; Alice re-claims the same cost as E4 | E4 `POSSIBLE_DUPLICATE` (match against rejected E1); no automatic rejection of E4 |
| D7 | E5 exists only as an unsubmitted draft with the same values | ignored (no frozen revision) |
| D8 | E1 was corrected in revision 2 to CAD 130; E6 submits CAD 120 | E6 compares only with E1's latest frozen revision (130): `NO_MATCH`. E6 with CAD 130 matches E1 rev 2 |
| D9 | E2 matches E1 and its policy result is `COMPLIANT` | assessments coexist; reviewer sees both signals (AC-05.4) |

---

## 13. Testing hooks (see [13](13-Testing-Strategy-and-Traceability.md))

- Table-driven unit tests for §6 (every row), §5 boundaries (350 / 350.01 / 0.01 granularity, JPY scale), §3 boundary dates (day before/on/after `effective_from`), §4 dimension matrix including unit descendants and unit-less owners.
- Property tests: determinism and replay (`result_hash` stable), order-independence of rule lists, currency mismatch never converts.
- Normalizer vector tests (§11.2) and a 100-pair differential test against the SQL BIN2 comparison.
- Integration (Testcontainers SQL Server): filtered-index eligibility (query plan uses `IX_expense_revision_match`), concurrent identical submissions, cross-tenant isolation, publication validation errors, constraint violations (`UX_policy_version_effective`, `UQ_policy_rule_definition`).

---

## 14. Open points / assumptions

1. **Country is mandatory on submission** so country-scoped rules can always be decided (see 04 §11); absent a value a country-scoped rule would otherwise be undecidable.
2. **Case folding** uses `toUpperCase(ROOT).toLowerCase(ROOT)` plus NFKC rather than full Unicode case folding (ICU4J would be the upgrade if needed; bump `normalization_version`).
3. **`incomplete` on `COMPLIANT`** is always false by construction; `NOT_EVALUATED` is always incomplete. The acknowledgement rules in [07 §6](07-Expense-Lifecycle-and-Review-Workflow.md) map `VIOLATION` to `POLICY_VIOLATION` and `NOT_EVALUATED` or `incomplete` to `ASSESSMENT_INCOMPLETE` (codes owned by [10](10-API-Specification.md)); each requires acknowledgement on approval.
4. Per-expense limits only; cumulative/period limits and FX conversion are out of scope (requirements §8).


---

## Change log 1.0-rc1

| ID | Sections changed |
|---|---|
| D18 (SG-018) | 8 (06 is semantic owner of publish validation; wire codes POLICY_EFFECTIVE_DATE_NOT_AFTER_LATEST, POLICY_EFFECTIVE_DATE_IN_PAST, POLICY_DRAFT_EXISTS, POLICY_VERSION_NOT_DRAFT referenced to 10; tenant time zone immutable) |
| D9 (SG-009) | 14 item 3 (ack code names POLICY_VIOLATION, ASSESSMENT_INCOMPLETE) |
| Consistency pass (stage 2A) | Names aligned to 10/05 registry; single-owner links checked |
