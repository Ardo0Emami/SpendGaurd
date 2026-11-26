# SpendGuard AI — ML Pipeline, Inference and Monitoring Design

**Status:** 1.0-rc1 (candidate baseline) · **Version:** 1.0-rc1 · **Date:** 2026-11-25
**Binding decisions:** [01 §12](01-Architecture-Overview.md) (D1-D18). This document owns ML semantics: features, ML-service codes, the status mapping and monitoring metric definitions. Claim/reaper/timings: [03](03-Backend-Component-Design.md). Tables and locking hints: [04](04-Data-Model.md). Wire codes: [10](10-API-Specification.md). Workflow semantics: [07](07-Expense-Lifecycle-and-Review-Workflow.md).
**Parent:** [01-Architecture-Overview.md](01-Architecture-Overview.md) (canonical; ADR-007, ADR-012, ADR-013, ADR-014, ADR-020 apply)
**Related:** [03 Backend](03-Backend-Component-Design.md) · [04 Data Model](04-Data-Model.md) · [05 Security](05-Security-and-Tenancy.md) · [06 Policy](06-Policy-Engine-and-Duplicate-Detection.md) · [07 Workflow](07-Expense-Lifecycle-and-Review-Workflow.md) · [10 API](10-API-Specification.md) · [12 Deployment](12-Deployment-DevOps-Observability.md) · [13 Testing](13-Testing-Strategy-and-Traceability.md)
**Requirements covered:** FR-07, FR-08, FR-10 (AC-07.1–07.8, AC-08.1–08.8, AC-10.1–10.6), AC-N03 (ML latency).

> **Everything in this document is synthetic.** Datasets, scores, thresholds and reports describe simulated anomalies, not confirmed fraud (AC-07.8). A score is a ranked risk indicator, **not a probability** unless a model's metadata explicitly says it is calibrated (none are in v1).

---

## 1. Overview

```mermaid
flowchart LR
    subgraph Offline["Offline (ml/ , developer machine or CI)"]
        GEN["datagen<br/>generate"] --> DS[("dataset dir<br/>expenses + labels + manifest")]
        GEN --> SEED[("seed fixtures<br/>tenants, users, policies, expenses")]
        DS --> FE["spendguard_features<br/>bundle builder + features"]
        FE --> TR["training<br/>baseline / IForest / HGB"]
        TR --> SEL["selection + threshold<br/>(validation only)"]
        SEL --> TEST["frozen test evaluation"]
        TEST --> REP[("report.md / report.json<br/>run_manifest.json")]
        SEL --> ART[("models/&lt;version&gt;/<br/>model.joblib + metadata.json")]
    end
    ART --> STORE[("Model Artifact Store")]
    ART -- "register (REGISTERED)" --> REG[("model_version table")]
    PADM([Platform admin]) -- "activate" --> REG
    STORE --> SVC["ML Inference Service<br/>FastAPI + spendguard_features"]
    CORE["Core API<br/>outbox worker + evidence bundle"] -- "POST /v1/score" --> SVC
    REG --> CORE
    CORE --> MON["monitoring module<br/>metrics, PSI, feedback"]
```

Three invariants drive the design:

1. **One feature library** (`ml/spendguard_features`) is imported by the training pipeline and the inference service. There is no second implementation of feature maths (ADR-012). The Java side only *selects rows* (the evidence bundle); a golden-file test proves its selection equals the Python reference selector (section 3.6).
2. **Point-in-time everywhere.** Features for a record use only records that were *submitted before it* (section 3.2). Training builds the same bundles the Core API would have built at that moment.
3. **Honest evaluation.** Test data is touched once, after the model and threshold are frozen (section 4.6).

---

## 2. Synthetic dataset generator (`ml/datagen`)

### 2.1 Command and versioning

```
python -m datagen generate --generator-version sg-synth-1 --seed 20261125 --rows 24000 \
       --out data/synthetic/sg-synth-1-s20261125 --seed-fixtures
python -m datagen verify  data/synthetic/sg-synth-1-s20261125     # recompute content hash, check manifest
```

* `generator_version` is a constant in code (`sg-synth-1`); any change that alters output for a fixed seed **must** bump it (a CI test pins the content hash of `--seed 1 --rows 2000` per generator version, so accidental drift is caught).
* All randomness comes from **one** `numpy.random.Generator(PCG64(seed))`, spawned into named child streams with `SeedSequence.spawn` (`tenants`, `employees`, `merchants`, `normal`, `anomaly_extreme`, `anomaly_burst`, `anomaly_rare_merchant`, `anomaly_repeat`, `ids`). Adding a stream never perturbs existing ones. No use of global `np.random`, `random`, wall-clock or dict-ordering-dependent iteration (always iterate sorted keys).
* AC-07.2: same version + params + seed gives identical content hash; a different seed gives an independent dataset (test: two seeds produce different hashes and per-type counts within sampling tolerance).

### 2.2 World model

| Element | Specification (defaults; all overridable, all recorded in manifest) |
|---|---|
| Period | 24 months: 2024-11-01 … 2026-10-31 (transaction dates). No anomalies injected in the first 45 days per tenant (burn-in, so history exists). |
| Tenants (4) | `maple-corp` CAD, America/Toronto, country CA, 120 employees, 6 org units, weight 0.35 · `nordlicht-gmbh` EUR, Europe/Berlin, DE, 90 emp, 5 units, 0.25 · `lakeside-llc` USD, America/Chicago, US, 100 emp, 5 units, 0.25 · `thames-partners` GBP, Europe/London, GB, 60 emp, 4 units, 0.15. (Requirement: >=3 tenants, different currencies incl. CAD.) |
| Employees | Pseudonymous (`E-<8 hex>` from `ids` stream), org unit, grade `employee_role` ∈ {STAFF 70 %, MANAGER 22 %, EXECUTIVE 8 %}. Persistent personal spend factor `f_e ~ LogNormal(0, 0.15)`; monthly activity rate `λ_e ~ Gamma(4, ·)` scaled so total rows = `--rows`. |
| Categories (6) | The seeded categories of [01 §6](01-Architecture-Overview.md): HOTEL, MEALS, AIRFARE, GROUND_TRANSPORT, OFFICE_SUPPLIES, OTHER. |
| Merchants | Per tenant × category: 25 **head** merchants with Zipf popularity (s = 1.1) and 150 **tail** merchants sharing ~3 % of mass. Names drawn from the same synthetic vocabulary ("Aurora Hotel 07", "Birch Cafe 112") for head and tail so the *name* is never a marker. Each employee has 3–6 *favourite* merchants per category (popularity-weighted). |
| Amounts | `amount = round(median_cat × currency_scale × grade_mult × f_e × exp(σ_cat · Z), minor_unit)`, `Z ~ N(0,1)`, i.e. **lognormal per category × grade** (tenant currency scale). Parameters below. `currency_scale` is a *plausibility scaling*, **not an FX rate** (no FX in MVP). 12 % of MEALS and 20 % of GROUND_TRANSPORT amounts are rounded to whole units (psychological pricing). |
| Temporal | Weekday weights Mon–Fri 1.0, Sat 0.25, Sun 0.15; month seasonality for HOTEL/AIRFARE (peaks Mar–Jun, Sep–Oct, ×1.4); **trip clusters**: with p = 3 % per employee-week a *normal* cluster of 2–6 records (hotel + meals + transport) over 2–4 days (so legitimate bursts exist); `submitted_at = transaction_date + lag`, lag days ~ `LogNormal(0.2, 0.9)` capped 30, time-of-day uniform 08:00–20:00 tenant local, stored UTC. |
| Natural noise (normal rows) | 5 % of rows use a non-favourite popular merchant (ordinary novelty); 2.5 % draw a **tail** merchant; 1.2 % are *recurring identical* spend (same merchant + amount on different dates, e.g. fixed taxi fare); the natural lognormal tail is **kept** (rows above the 98.5th percentile are legitimately normal) — these are irreducible false positives and are reported in error analysis. |

Amount parameters (base units before `currency_scale`; scales CAD 1.00, USD 0.75, EUR 0.70, GBP 0.60; grade multipliers STAFF 1.00, MANAGER 1.15, EXECUTIVE 1.35):

| Category | share | median | σ |
|---|---|---|---|
| HOTEL | 0.12 | 210 | 0.45 |
| MEALS | 0.38 | 38 | 0.55 |
| AIRFARE | 0.07 | 520 | 0.55 |
| GROUND_TRANSPORT | 0.25 | 32 | 0.60 |
| OFFICE_SUPPLIES | 0.14 | 55 | 0.70 |
| OTHER | 0.04 | 70 | 0.90 |

Consequence: with a demo CAD policy of HOTEL 350, ≈ 13 % of STAFF and ≈ 32 % of EXECUTIVE normal hotel rows exceed the limit — so *policy-violating but statistically ordinary* records exist naturally (needed by AC-08.8).

### 2.3 Injected anomaly types, rates and labels

Overall target prevalence **4.0 %** of rows (≈ 960 of 24 000). Labels mean "simulated anomaly", never fraud.

| `anomaly_type` | Rate (of all rows) | Injection | Plausibility / overlap with normal data |
|---|---|---|---|
| `EXTREME_AMOUNT` | 1.6 % | Choose a base record (tenant, employee, category) then `amount = Q(u) × m`, `Q` = quantile function of that **category × grade × tenant** lognormal, `u ~ U(0.990, 0.9995)`, `m ~ U(1.0, 1.5)`. | Amount stays within a plausible range for that category (≤ ~1.5× the 99.95th percentile); natural tail rows above the 98.5th percentile exist as normals. |
| `FREQUENCY_BURST` | 1.0 % | Pick an employee-day; add `k ~ U{4..8}` records over 1–3 days with ordinary amounts/merchants for that employee. Records from the 3rd onward in the burst are labelled anomalous (the first two look like a normal day). | Normal trip clusters (2–6 records) produce legitimate bursts. |
| `RARE_MERCHANT` | 1.0 % | Merchant from the tenant×category **tail pool**, not previously used by that employee; amount quantile `u ~ U(0.75, 0.97)`. | 2.5 % of normal rows use tail merchants too; rarity alone is ambiguous, rarity + upper-range amount is the signal. |
| `REPEAT_SUBMISSION` | 0.4 % | Copy of an existing earlier record: same employee, category, merchant, amount, currency; `transaction_date` same day (70 %) or ±1 day (30 %); `submitted_at` = original + `U(1 h, 10 d)`. Only the **copy** is labelled. | Recurring identical normal spend (1.2 %) produces same-amount repeats on different dates. |

Class-balance guarantees (asserted by the generator, which fails otherwise): each anomaly type has ≥ 30 positives in **each** of the train/validation/test time segments; overall prevalence within 3.5–4.5 %.

### 2.4 Anti-shortcut measures

* **No marker columns.** `expenses.*` contains only fields that exist in the product (section 2.5). Labels and `anomaly_type` live in a **separate** `labels.*` file keyed by `record_id`; generator-internal truth (burst ids, original-of-copy) is kept in `generator_truth.parquet`, excluded from training imports (a test asserts no column of `generator_truth` is a feature input).
* **Anomalies are drawn from plausible ranges** (table above); no fixed offsets, round-number tells, special merchant naming, special currencies, or special timestamps. Anomaly `submitted_at` lag, time-of-day, weekday and tenant/employee draw use the same distributions as normals (employees chosen proportional to activity).
* **Label not correlated with ids/order.** `record_id` = 128-bit random hex from the `ids` stream, assigned *after* shuffling; employee ids are random pseudonyms; anomalies are spread uniformly over time and employees (after burn-in).
* **Automated leakage tests (CI, `pytest ml/datagen`)**: (1) a gradient-boosting model trained on `{tenant, employee hash, org unit, row index, record_id hash bits, weekday, hour}` must have test PR-AUC within `prevalence ± 0.01`; (2) per-type KS test: amount-quantile distribution of `FREQUENCY_BURST`, `RARE_MERCHANT`(partly), `REPEAT_SUBMISSION` rows vs matching normals — documented expected differences only; (3) label-permutation test: trained model on permuted labels has PR-AUC ≈ prevalence; (4) report includes permutation feature importance, flagging any single feature that explains > 60 % of PR-AUC.
* Residual caveat (documented in the report): the generator is *our* model of normal behaviour; models can still learn its structure (e.g. lognormal tails). Results are not evidence of real-world fraud detection.

### 2.5 Output files

```
sg-synth-1-s20261125/
├─ expenses.parquet|csv      record_id, tenant_id, employee_id, org_unit_id, employee_role, category,
│                            merchant, merchant_normalized, amount (decimal string in csv), currency, country,
│                            transaction_date, submitted_at (UTC)      # sorted by (submitted_at, record_id)
├─ labels.parquet|csv        record_id, is_anomaly (0/1), anomaly_type (NONE|EXTREME_AMOUNT|FREQUENCY_BURST|RARE_MERCHANT|REPEAT_SUBMISSION)
├─ tenants.json, employees.csv, merchants.csv (pool + popularity; not a model input)
├─ generator_truth.parquet   internal only
├─ manifest.json
└─ seed/                     DB seed fixtures (2.6)
```

`manifest.json`: `datasetId` (`<generatorVersion>-s<seed>-<hash8>`), `generatorVersion`, `seed`, full `params`, `numpyVersion`, `files[]{name,sha256,rows,bytes}`, `contentSha256`, counts by tenant × currency × anomaly_type, planned time cut-points for the 70/15/15 split, `createdAt` (informational, **excluded** from hash), `synthetic: true`.

**Content hash** = SHA-256 over canonical CSV serialization of `expenses` then `labels` (columns in fixed order, `\n`, UTF-8, amounts as plain decimal strings with currency minor-unit scale, timestamps ISO-8601 UTC `Z`, rows sorted by `record_id` of the files' order). Parquet is a convenience copy; its bytes are not asserted reproducible across pyarrow versions, the canonical hash is.

### 2.6 DB seed fixtures (`seed/`)

Produced by the same run so the app, the benchmark (AC-N03, ≥ 1 000 seeded expenses) and ML evidence share one world:

| File | Content |
|---|---|
| `seed_tenants.json` | 4 tenants (slug, display name, status ACTIVE, default currency, time zone). |
| `seed_org_units.csv`, `seed_members.csv` | Org-unit tree; one membership per synthetic employee (`employee-<n>@<slug>.example.test`), plus per tenant: 1 TENANT_ADMIN, 2 REVIEWERS, 1 AUDITOR; one platform admin. **No passwords or hashes in files**; the seed loader sets credentials from env `SEED_DEMO_PASSWORD` (documented in [12](12-Deployment-DevOps-Observability.md)). |
| `seed_categories.json`, `seed_policies.json` | Category codes; per-tenant published policy v1 (e.g. Maple CAD: HOTEL 350, MEALS 80, AIRFARE 1500, GROUND_TRANSPORT 120, OFFICE_SUPPLIES 300) and a future-dated v2 (HOTEL 400) for the versioning scenario. Rule semantics in [06](06-Policy-Engine-and-Duplicate-Detection.md). |
| `seed_expenses.csv` | Dataset rows mapped to expense + revision 1 with original `submitted_at`. Loader imports history as `APPROVED` with a `SYSTEM` audit event `SEED_IMPORT` (no assessments; marked seeded) and the demo cohort (section 6.4) as `SUBMITTED`. |
| `demo_fixtures.json` | Produced later by the fixture-selection procedure (section 6.4), not by the generator. |

Seeding is idempotent per dataset id and refuses to run against a non-empty DB unless the documented reset command was used.

---

## 3. Feature library (`ml/spendguard_features`)

Package layout: `schema.py` (version constants, feature names/order), `bundle.py` (evidence bundle model + **reference selector** used by training), `features.py` (pure functions bundle → feature dict), `explain.py` (signal groups), `reference.py` (reference-distribution binning for drift), `__version__`. Pure Python/NumPy/pandas-free in the serving path (no I/O, no clock, no randomness).

Feature schema version: **`fs-v1`**. Any change to a definition, window, cap, constant or ordering creates `fs-v2`; artifacts declare the version they require and the service refuses mismatches (section 5.4).

### 3.1 Constants

| Name | Value | Meaning |
|---|---|---|
| `EMP_WINDOW_DAYS` / `EMP_CAP` | 180 / 300 | Employee history window by `submitted_at` age, max rows (most recent kept). |
| `PEER_WINDOW_DAYS` / `PEER_CAP` | 365 / 500 | Tenant × category × currency peer sample. |
| `MIN_PEER`, `SUFF_PEER` | 10 / 30 | Below `MIN_PEER` the assessment is not scored (UNAVAILABLE, `INSUFFICIENT_HISTORY`, non-retryable); below `SUFF_PEER` qualified. |
| `SUFF_EMP`, `SUFF_EMP_CAT` | 5 / 3 | Employee history sufficiency thresholds. |
| `TENANT_MERCHANT_WINDOW_DAYS`, `SUFF_TENANT_STATS` | 180, 200 | Tenant-wide merchant stats window and minimum total. |
| `MAD_FLOOR` | 0.05 | Floor for scaled MAD on log scale (avoids division blow-up). |
| `Z_CLIP` | ±10 | Clip of robust z. |

### 3.2 Point-in-time definition (binding)

For a record *r* scored at **`as_of = r.submitted_at`** (the submission time of the revision being scored, **not** the worker's wall clock), the **history set** is

```
H(r) = { h : h.tenant = r.tenant ∧ h.submitted_at < as_of ∧ h.transaction_date ≤ r.transaction_date
             ∧ h.expense_id ≠ r.expense_id }                      # excludes r and all its revisions
```

For an expense with several revisions, only the **latest revision submitted before `as_of`** of each other expense contributes (superseded revisions are not double counted). DRAFTs (never submitted) are excluded. Decisions made after `as_of` are never used (no outcome leakage); **labels are never in the bundle**, and anomalous records that already exist in history *are* included, as in production where they are unknown. Ties on `submitted_at` are broken by `(submitted_at, record_id)` ordering; strict `<` plus that order makes the set deterministic.

Using `as_of = submitted_at` (not the worker's wall clock) makes the **cutoff** deterministic, so delayed worker processing does not shift the time window. It does **not** guarantee an identical bundle across attempts: a history row with `submitted_at < as_of` may commit after an earlier attempt, so a retry of an unsuccessful attempt or a reassessment rebuilds the bundle with the same `as_of` and **may include late-committed history**. Raw historical evidence is therefore not guaranteed to be exactly reconstructible later (D8, option D). What is authoritative for a successful inference is the stored record, see 6.5.

### 3.3 Feature list (`fs-v1`, ordered)

Notation: *x* = current amount (float64 from decimal), *c* = category, *cur* = currency, *td* = transaction_date, *m* = `merchant_normalized`, *E* = employee history rows (≤ `EMP_WINDOW_DAYS` by `submitted_at`, max `EMP_CAP`), *P* = peer amounts (same tenant, category, currency), `n_*` = counts.

| # | Feature | Definition | Missing / degenerate behaviour |
|---|---|---|---|
| 1 | `log_amount` | `ln(x)` | `x ≤ 0` is invalid input (422). |
| 2 | `amount_robust_z_peer` | `(ln x − median(ln P)) / max(1.4826·MAD(ln P), MAD_FLOOR)`, clipped to ±`Z_CLIP` (median/MAD, robust to the anomalies already in history) | `n_P < SUFF_PEER`: still computed if `n_P ≥ MIN_PEER` and `peer_sufficient=0`; `n_P < MIN_PEER` ⇒ not scorable. |
| 3 | `amount_peer_percentile` | `(#{p ∈ P : p ≤ x} + 0.5·#{p = x}) / n_P` (mid-rank) | as above. |
| 4 | `peer_n_log` | `ln(1 + n_P)` | — |
| 5 | `emp_cat_amount_ratio` | `x / median(amounts in E with category c and currency cur)` clipped to [0.01, 100] | `n_emp_cat < SUFF_EMP_CAT` ⇒ value 1.0 and `emp_cat_sufficient=0`. |
| 6 | `emp_cnt_3d` | `#{h ∈ H_emp : td − 3d < h.td ≤ td}` (all categories/currencies; employee's own rows) | no history ⇒ 0 (a true observation: zero prior records). |
| 7 | `emp_cnt_7d` | same with 7 days | " |
| 8 | `emp_cnt_30d` | same with 30 days | " |
| 9 | `days_since_last_emp_record` | `min(90, td − max(h.td))` in days; 90 when `E` empty | `emp_history_sufficient=0` flags the empty/short case. |
| 10 | `merchant_new_for_employee` | 1 if no row in E has merchant `m` else 0 | empty E ⇒ 1 with `emp_history_sufficient=0`. |
| 11 | `emp_merchant_count` | `#{h ∈ E : h.m = m}` | 0 |
| 12 | `merchant_tenant_log_rarity` | `−ln((cnt_m + 1) / (cnt_total + 2))` from `tenantMerchantStats` (tenant-wide, `TENANT_MERCHANT_WINDOW_DAYS`) | `cnt_total = 0` ⇒ `ln 2` and `tenant_stats_sufficient=0`. |
| 13 | `same_amount_repeat_30d` | `#{h ∈ E : h.amount = x ∧ h.currency = cur ∧ td − 30d ≤ h.td ≤ td}` | 0 |
| 14 | `same_amount_merchant_repeat_30d` | as 13 and `h.m = m` | 0 |
| 15 | `day_of_week` | ISO weekday of `td` 0–6 (date only, no TZ conversion) | — |
| 16 | `is_weekend` | `day_of_week ≥ 5` | — |
| 17–22 | `cat_HOTEL … cat_OTHER` | one-hot over the model's `categories` list (6 seeded) | — |
| 23 | `cat_UNSEEN` | 1 if `c` ∉ model categories (all other one-hots 0) | qualifier `UNSEEN_CATEGORY`. |
| 24 | `peer_sufficient` | `n_P ≥ SUFF_PEER` | flag |
| 25 | `emp_history_sufficient` | `n_E ≥ SUFF_EMP` | flag |
| 26 | `emp_cat_sufficient` | `n_emp_cat ≥ SUFF_EMP_CAT` | flag |
| 27 | `tenant_stats_sufficient` | `cnt_total ≥ SUFF_TENANT_STATS` | flag |

`grade`/`employee_role`, merchant names, tenant, currency code and ids are **not** features (generator shapes amounts by grade; `emp_cat_amount_ratio` captures personal level). Flags let tree models condition on evidence quality; they also drive `qualifiers` in the response (3.5).

All features are computed in float64; the output order is fixed by `schema.FEATURE_NAMES`.

### 3.4 Evidence bundle (Core API → ML service)

Request body of `POST /v1/score` (full HTTP contract in [10](10-API-Specification.md); schema id `evidence-v1`). The bundle is **tenant-blind**: it contains no tenant id, employee id, names or emails; merchants appear only as normalized strings.

```json
{
  "requestId": "6f0c…",                       // idempotency/trace, excluded from evidenceHash
  "modelVersion": "iforest-2026.11.1",
  "expectedSha256": "9a1b…",                  // from model_version.sha256
  "bundle": {
    "schema": "evidence-v1",
    "featureSchema": "fs-v1",
    "asOf": "2026-10-14T15:03:22Z",           // = revision.submitted_at
    "expense": {
      "transactionDate": "2026-10-13", "category": "HOTEL",
      "merchantNormalized": "aurora hotel 07",
      "amount": "680.00", "currency": "CAD", "country": "CA"
    },
    "employeeHistory": {
      "windowDays": 180, "cap": 300, "truncated": false,
      "rows": [ { "transactionDate": "2026-09-30", "submittedAt": "2026-10-01T14:10:00Z",
                  "category": "MEALS", "merchantNormalized": "birch cafe 112",
                  "amount": "42.10", "currency": "CAD" } ]
    },
    "peerSample": {
      "category": "HOTEL", "currency": "CAD", "windowDays": 365, "cap": 500, "truncated": false,
      "amounts": ["198.00", "231.50", "…"]
    },
    "tenantMerchantStats": { "windowDays": 180, "merchantCount": 3, "totalCount": 1288 }
  }
}
```

| Part | Selection rule (Core API SQL, tenant-scoped, point-in-time per 3.2) | Cap & order |
|---|---|---|
| `employeeHistory.rows` | Same tenant and **same employee membership**, latest submitted revision per other expense, `submitted_at < asOf`, `submitted_at ≥ asOf − 180 d`, `transaction_date ≤ expense.transactionDate` | Most recent 300 by `(submitted_at, id)` desc, emitted ascending; `truncated=true` if more existed. |
| `peerSample.amounts` | Same tenant, same category, same currency, all employees (including the current employee), same point-in-time and `submitted_at ≥ asOf − 365 d` | Most recent 500, amounts only (order irrelevant to features). |
| `tenantMerchantStats` | Counts over same tenant, any category/currency, `submitted_at` in 180 d window: rows with this `merchantNormalized` and all rows | scalars |

Size bound ≈ 300 × ~150 B + 500 × ~10 B ≈ 50 KB; service body limit 1 MB. `evidenceHash` = SHA-256 of the canonical JSON (sorted keys, no whitespace, UTF-8) of `bundle`, stored on `ml_assessment` with `features_json`.

**Service-side bundle invariants** (defence against selection bugs, rejected `422 INVALID_BUNDLE`): every history row has `submittedAt < asOf` and `transactionDate ≤ expense.transactionDate`; caps respected; `peerSample.category/currency` equal the expense's; amounts positive and ≤ 1e12; currencies `[A-Z]{3}`; no duplicate rows by `(submittedAt, merchant, amount)` beyond cap sanity is *not* checked.

### 3.5 Behaviour for missing history, unseen categories, invalid input (AC-08.3)

| Situation | Result |
|---|---|
| `n_P < MIN_PEER (10)` (including unseen-by-tenant category, empty peer sample) | `422 INSUFFICIENT_HISTORY` ⇒ Core records `UNAVAILABLE`, `error_code=INSUFFICIENT_HISTORY` (non-retryable) — never a zero score. |
| `10 ≤ n_P < 30`, or employee history short, or tenant stats short | `200`, score computed, `qualified=true`, `qualifiers` ⊆ {`LOW_PEER_HISTORY`, `LOW_EMPLOYEE_HISTORY`, `LOW_EMPLOYEE_CATEGORY_HISTORY`, `LOW_TENANT_MERCHANT_STATS`}. Core persists qualifiers; UI shows "qualified assessment". |
| Category not in model's `categories` but `n_P ≥ MIN_PEER` | `200`, `cat_UNSEEN=1`, qualifier `UNSEEN_CATEGORY`, `qualified=true`. |
| Invalid/incomplete input (bad decimal, non-positive amount, missing field, invariant violation) | `422 INVALID_BUNDLE` ⇒ `FAILED` (a Core bug or data issue, retried only by explicit authorized retry). |
| Employee has no history | Features use the defaults in the table plus `emp_history_sufficient=0`; qualifier `LOW_EMPLOYEE_HISTORY`. |

### 3.6 Training reconstructs identical bundles

`bundle.py` exposes `select_bundle(records, idx)` — the **reference selector** implementing 3.2/3.4 literally (clear, O(n) per record). Training uses a vectorized, per-tenant incremental implementation (`BundleStream`) for speed; two tests bind everything together:

1. **Selector equivalence (Python):** for 500 random records of the dataset, `BundleStream` output equals `select_bundle` output exactly (rows, order, truncation flags, stats).
2. **Golden bundles (cross-language):** `ml/tests/golden/bundles/*.json` are produced by the reference selector from a fixture dataset; the backend integration test seeds the same fixture into SQL Server, builds bundles through the real Java repository queries, and asserts equality (canonical JSON hash). A selection bug in SQL (e.g. including the current revision, wrong window edge, cross-tenant row) fails the build. Edge fixtures: row with `submitted_at == asOf` (excluded), row with later `transaction_date` but earlier submission (excluded), another tenant's identical row (absent), prior revision of the same expense (absent), cap boundary at 300/500.
3. **Serving parity (AC-08.2):** features computed in training for 1 000 records equal (relative 1e-9) the `features` returned by the FastAPI service when called with the reconstructed bundles; scores equal within 1e-6 (section 5.7).

Feature computation cost is O(|E|+|P|) per record; training on 24 000 rows runs in minutes on a laptop.

---

## 4. Training and evaluation (`ml/training`)

### 4.1 Commands

```
python -m training run --dataset data/synthetic/sg-synth-1-s20261125 --seed 7 --out runs/2026-11-25-a
   # stages: features -> split -> fit candidates -> select + threshold (validation) -> FREEZE -> test -> report -> export
python -m training export --run runs/2026-11-25-a --model iforest|hgb|zbase --version iforest-2026.11.1 --out models/
python -m training register --model-dir models/iforest-2026.11.1 --api-url <core> --token-env SG_ADMIN_TOKEN
```

`make ml-reproduce` chains datagen → run → report and must produce the identical selection and metrics (determinism: fixed seeds, `n_jobs=1` where order matters, pinned `requirements.lock`).

### 4.2 Temporal split (70/15/15)

Records are ordered globally by `(submitted_at, record_id)`; **time cut-points** are the 70th and 85th percentile of `submitted_at`. Train = before cut 1, validation = [cut 1, cut 2), test = ≥ cut 2. Every record is featurized from the **entire** dataset history prior to its own `submitted_at` (as in production), so validation/test rows may use training-period rows as history but never future rows. Split sizes, prevalence and per-type positives for each segment are printed in the report; the run aborts if any anomaly type has < 30 positives in a segment. A *burn-in guard* excludes rows with `submitted_at` < tenant start + 45 days from **evaluation** (not from history) so cold-start artefacts do not dominate; a separate "cold-start" segment (peer or employee history insufficient) is evaluated and reported on its own.

### 4.3 Candidates (ADR-013)

| Candidate | Fit data | Score definition | Config |
|---|---|---|---|
| **Baseline `zbase`** | none (rule) | `min(|amount_robust_z_peer| / 10, 1)` — amount only vs tenant×category×currency peers | none |
| **Isolation Forest `iforest`** | train features, **no labels** | raw = `−score_samples`; normalized score = empirical CDF of raw scores of the *training* set (rank in [0,1], stored as sorted quantile table in the artifact) | `n_estimators=300`, `max_samples=256`, `contamination="auto"`, `random_state=seed`; features = numeric subset (flags + one-hots included; trees are scale-invariant). |
| **HistGradientBoostingClassifier `hgb`** | train features + labels | `predict_proba[:,1]` (**uncalibrated**; documented as score, Brier/reliability reported for information) | small grid ≤ 32 configs: `learning_rate ∈ {0.05,0.1}`, `max_leaf_nodes ∈ {15,31}`, `max_iter ∈ {150,300}`, `l2_regularization ∈ {0,1}`, `class_weight ∈ {None,"balanced"}`; `early_stopping=False` (internal random validation split would violate temporal ordering); `random_state=seed`. Best config by validation PR-AUC. |

Caveat recorded in the report: HGB uses synthetic labels that exist only because we generated the data; in a real deployment reviewer feedback is not ground truth (FR-10), so the unsupervised path is the realistic production analogue.

### 4.4 Threshold selection (validation only)

Criterion: **maximize F1 on validation subject to FPR ≤ 5 %**.

Let `F = {τ ∈ distinct validation scores : FPR_val(τ) ≤ 0.05}`; `τ* = argmax_{τ∈F} F1_val(τ)`, ties → largest τ (fewer flags). If `F` is empty or max F1 = 0, fall back to the lowest τ with FPR ≤ 5 % and mark the model `thresholdQuality: "WEAK"` in metadata.

Justification: ELEVATED is a *workload-bearing flag* shown to reviewers on every submission. With prevalence ≈ 4 %, FPR 5 % bounds extra review attention to ≈ 5 % of normal submissions (total ELEVATED rate ≲ 5 % × 0.96 + recall × 4 %, ≈ 8 % at recall 0.8), which a reviewer team can absorb; F1 then balances recall against precision under heavy imbalance, where accuracy and ROC-AUC are uninformative. The report prints the full operating-point table (FPR targets 1 %, 2 %, 5 %, 10 %, and max-F1 unconstrained) with precision/recall/flag-rate on validation so the trade-off is visible, and states how a different business tolerance would move τ. The same τ is applied unchanged to the test set.

### 4.5 Model selection rule

Primary metric: validation **PR-AUC** (`average_precision_score`; chosen over ROC-AUC because of imbalance). Among candidates whose validation PR-AUC is within **0.02** of the best, pick the **simplest** (`zbase` < `iforest` < `hgb`) — an unsupervised or rule model is preferred unless the supervised one gives a meaningful gain. Ties on both: lower validation FPR at τ*. The decision and its inputs are written to `selection.json` (with its SHA-256 recorded in `run_manifest.json`) **before** the test stage starts; the test stage reads `selection.json` and refuses to run if it is missing or modified. All three candidates are evaluated on the test set for the comparison table, but only the pre-selected model is "the result".

### 4.6 Metrics (AC-07.5, AC-07.6)

Computed on the **test** split (and, labelled, on validation) at τ* for each candidate:

* confusion matrix (TN, FP, FN, TP), precision, recall, F1, **FPR**, specificity, flag rate, **class prevalence**, support;
* **PR-AUC** and ROC-AUC (continuous scores exist for all candidates), plus the no-skill reference (= prevalence);
* 95 % bootstrap CIs (1 000 resamples, seeded) for F1 and PR-AUC;
* **Breakdown by `anomaly_type`**: recall at τ* (and median score) for each type; plus FPR by tenant, by category, and for the cold-start segment;
* **Error analysis**: (a) top-20 false negatives grouped by type with their feature values and the reason the model plausibly missed them (e.g. `RARE_MERCHANT` with near-median amount, `FREQUENCY_BURST` of 3rd record with ordinary 7-day count); (b) top-20 false positives characterized (natural lognormal tail, normal trip clusters, tail merchants, recurring identical spend) with counts per cause; (c) score ECDF overlap plot data; (d) permutation importance per feature group; (e) leakage-check results (2.4).
* Poor results are stated plainly; no minimum F1 is asserted. A baseline that wins is reported as such.

### 4.7 Report and run manifest

`runs/<run_id>/report.md` (human) and `report.json` (machine; same numbers, consumed by `register` to fill `metadata.json`) — report outline: 1 synthetic-data disclaimer; 2 dataset identity & class balance per split; 3 feature schema; 4 candidates & configs; 5 validation results, operating-point table, threshold decision; 6 selection decision; 7 test results (table, CIs, confusion matrices); 8 breakdowns; 9 error analysis; 10 limitations; 11 reproduction commands.

`run_manifest.json`: `runId`, `gitCommit`, `datasetId`, dataset `contentSha256` and per-file sha256, `split` (cut-point timestamps, counts per segment/type), `featureSchema`, `featureNames`, constants of 3.1, candidate configs (incl. grid and winner), `seed`, `python`, `platform`, `pipFreeze` (full `pip freeze` text), `selectionSha256`, artifact sha256s, durations. Rerunning with the same manifest inputs must reproduce `report.json` numerics exactly (tolerance 0 for counts, 1e-9 for floats).

---

## 5. Model artifact, registry and inference service

### 5.1 Artifact format (AC-07.7)

```
models/<modelVersion>/
├─ model.joblib       # {"kind":"iforest|hgb|zbase", "estimator":..., "normalizer": quantile table|None, "constants":{...}}
├─ metadata.json
└─ report.json        # copy of the evaluation report (informational)
```

`modelVersion` pattern `^(zbase|iforest|hgb)-\d{4}\.\d{1,2}\.\d{1,3}$` (validated everywhere; prevents path traversal).

`metadata.json` (JSON, UTF-8):

| Field | Content |
|---|---|
| `artifactFormat` | `sgm-1` |
| `modelVersion`, `modelType`, `createdAt`, `gitCommit` | identity |
| `synthetic` | `true` (always in MVP) |
| `featureSchemaVersion`, `featureNames[]` (ordered), `categories[]`, `constants` (3.1), `preprocessing` (defaults/imputations, clip bounds, score normalizer description) |
| `scoreSemantics` | `NORMALIZED_RANK` (iforest, zbase) or `CLASSIFIER_SCORE_UNCALIBRATED` (hgb); `isProbability: false` |
| `threshold`, `thresholdCriterion` (`MAX_F1_FPR_LE_0.05`), `thresholdQuality`, `riskLevels` (`score >= threshold → ELEVATED`, else `LOW`) |
| `metrics` | validation and test summaries (precision, recall, F1, FPR, PR-AUC, prevalence, confusion), per-type recall |
| `dataset` | `datasetId`, `contentSha256`, `generatorVersion`, `seed`; `runId`, `selectionSha256` |
| `libraries` | python, numpy, scikit-learn, joblib, spendguard_features versions |
| `referenceDistribution` | drift reference (section 7.4) |
| `modelSha256` | SHA-256 of `model.joblib` |

The registry's canonical integrity value is `model_version.sha256 = modelSha256`. The metadata is also copied verbatim into `model_version.metadata_json`. The artifact store is a read-only volume mounted into the ML service (`./models`; S3/MinIO optional per ADR-014, claimed only if demonstrated).

Security note: `joblib` is pickle-based — loading an artifact is code execution. Mitigations: the store is trusted and read-only for the service, files are loaded only after hash verification against the value supplied by the Core API (which got it from the registry written by a platform admin), versions are regex-validated, and the service never loads from request-supplied paths ([05](05-Security-and-Tenancy.md) covers supply-chain aspects).

### 5.2 Registration and activation

```mermaid
stateDiagram-v2
    [*] --> REGISTERED: register (CLI / admin API)<br/>metadata validated, sha256 stored
    REGISTERED --> ACTIVE: activate (platform admin)
    ACTIVE --> RETIRED: another version activated
    REGISTERED --> RETIRED: retire (platform admin)
    RETIRED --> ACTIVE: re-activate (platform admin)
```

* **Register** (`POST` platform model-versions endpoint, [10](10-API-Specification.md)): authorization = platform admin or ML-engineer service token with that scope; Core validates `metadata.json` against the `sgm-1` schema, `featureSchemaVersion ∈ supported` (Core's bundle builder knows `fs-v1` only), SHA-256 format, `threshold ∈ (0,1)`, unique `version`; stores row `REGISTERED`; audit `MODEL_REGISTERED`.
* **Activate** (UI/API, platform admin only): Core calls `POST /v1/models/{version}/verify` on the ML service (loads, hash-verifies, runs a smoke score on a built-in fixture bundle). Only on success, in **one transaction**: previous ACTIVE → `RETIRED`, target → `ACTIVE` (unique filtered index enforces exactly one ACTIVE, [04](04-Data-Model.md)), audit `MODEL_ACTIVATED` with from/to versions. Verification failure → `409 MODEL_VERIFICATION_FAILED`, nothing changes.
* **Effect scope (AC-08.6):** the version is pinned on `ml_assessment` when the PENDING row and outbox task are created. Activation changes only *new* assessments; existing rows keep model version, score, threshold. No bulk re-scoring ever occurs implicitly.

### 5.3 Inference service API (`ml/service`, FastAPI, Python 3.12)

Stateless; no DB access; reachable only on the internal network; mandatory `Authorization: Bearer <ML_SERVICE_TOKEN>` (R14; value in secret store, [05](05-Security-and-Tenancy.md)). All requests carry `X-Correlation-Id` (propagated from the Core API) and are logged with it.

| Endpoint | Purpose |
|---|---|
| `POST /v1/score` | Score one evidence bundle with a named model version. |
| `POST /v1/models/{version}/verify` | Load, verify hash/compatibility, smoke score. Body `{expectedSha256}`. `200 {status:"OK", metadata summary}` or error codes below. |
| `GET /v1/models` | Versions present in the store and which are currently loaded (no secrets). |
| `GET /healthz` | Liveness (process up). |
| `GET /readyz` | Readiness: store mount readable (does not require a model). |

`POST /v1/score` response (`200`):

```json
{
  "requestId": "6f0c…", "modelVersion": "iforest-2026.11.1", "featureSchema": "fs-v1",
  "score": 0.9312, "threshold": 0.8800, "riskLevel": "ELEVATED",
  "scoreSemantics": "NORMALIZED_RANK",
  "qualified": false, "qualifiers": [],
  "features": { "log_amount": 6.5206, "amount_robust_z_peer": 4.12, "...": 0.0 },
  "signals": [
    { "group": "AMOUNT_VS_PEERS", "contribution": 0.31, "direction": "RAISES_RISK",
      "observations": { "amount": "680.00", "currency": "CAD", "peerMedian": "212.40", "peerCount": 500, "peerPercentile": 0.992 },
      "inference": "Amount is high relative to this tenant's historical HOTEL expenses in CAD." }
  ],
  "evidenceHash": "d41d…", "serviceLatencyMs": 7
}
```

**Error model** (RFC 9457 `problem+json` with `code`). The table in 5.3.1 is the single authoritative mapping from service/transport outcomes to `ml_assessment` status; [03](03-Backend-Component-Design.md) and [10](10-API-Specification.md) link to it and do not restate it.

#### 5.3.1 Authoritative error and status mapping (D7)

| Source | HTTP | `code` / condition | Assessment status | Retryable by explicit authorized retry | Automatic worker retry |
|---|---|---|---|---|---|
| Service | 422 | `INVALID_BUNDLE` (schema/invariant violation) | `FAILED` | yes | no |
| Service | 422 | `INSUFFICIENT_HISTORY` (`n_P < MIN_PEER`) | `UNAVAILABLE` | **no** (non-retryable: history is fixed at `as_of`); reassess allowed | no |
| Service | 404 | `MODEL_NOT_FOUND` | `UNAVAILABLE` | yes | no |
| Service | 409 | `MODEL_HASH_MISMATCH` | `UNAVAILABLE` | yes | no |
| Service | 409 | `MODEL_INCOMPATIBLE` (schema, `featureNames`, sklearn/numpy major.minor, unreadable metadata) | `UNAVAILABLE` | yes | no |
| Service | 503 | `MODEL_LOAD_FAILED` | `UNAVAILABLE` | yes | no |
| Service | 503 | `OVERLOADED` | stays `PENDING` until attempts are exhausted, then `UNAVAILABLE` | yes | yes (backoff) |
| Service | 500 | `INTERNAL_ERROR` | stays `PENDING`, `FAILED` after max attempts | yes | yes (backoff) |
| Service | 401/403 | `UNAUTHORIZED` (bad internal token, configuration error, alert) | `UNAVAILABLE` | yes | no |
| Transport | n/a | connect/read timeout, connection error | stays `PENDING`, `UNAVAILABLE` after max attempts | yes | yes (backoff) |
| Core | n/a | no ACTIVE model at submit or retry (`NO_ACTIVE_MODEL`) | `UNAVAILABLE` (null model) | yes, pins the current ACTIVE model, else `409 NO_ACTIVE_MODEL` | no |
| Core cross-check | n/a | `modelVersion` / `threshold` / `riskLevel` mismatch (`MODEL_MISMATCH`, 6.2 step 5) | `FAILED` | yes | no |

There is **no fallback model**: if the pinned model cannot score, the assessment is `UNAVAILABLE` or `FAILED` and the reviewer sees it as such (acknowledgement `ASSESSMENT_UNAVAILABLE`, [07 §6](07-Expense-Lifecycle-and-Review-Workflow.md)); no other version is substituted. Which assessment states permit retry or reassess is the matrix in 6.3 (semantics: [07 §12](07-Expense-Lifecycle-and-Review-Workflow.md)).

### 5.4 Model loading, verification and LRU

```mermaid
flowchart TD
    REQ["POST /v1/score<br/>modelVersion, expectedSha256"] --> V1{"version matches regex?<br/>body size / schema ok?"}
    V1 -- no --> E422["422 INVALID_BUNDLE"]
    V1 -- yes --> C{"in LRU cache<br/>with same sha256?"}
    C -- yes --> SC
    C -- no --> NC{"negative cache hit<br/>(failed load &lt; 30 s ago)?"}
    NC -- yes --> EREP["replay cached error code"]
    NC -- no --> L["single-flight load lock per version"]
    L --> F{"model.joblib + metadata.json exist?"}
    F -- no --> E404["404 MODEL_NOT_FOUND"]
    F -- yes --> H{"sha256(model.joblib) == expectedSha256<br/>== metadata.modelSha256?"}
    H -- no --> E409a["409 MODEL_HASH_MISMATCH"]
    H -- yes --> K{"feature schema supported,<br/>featureNames == library order,<br/>sklearn / numpy compatible?"}
    K -- no --> E409b["409 MODEL_INCOMPATIBLE"]
    K -- yes --> LD["joblib.load, build ScoringModel<br/>(failure -> 503 MODEL_LOAD_FAILED)"]
    LD --> PUT["insert in LRU (capacity 3)"]
    PUT --> SC["validate bundle invariants -> compute features ->"]
    SC --> MIN{"n_P >= MIN_PEER?"}
    MIN -- no --> E422b["422 INSUFFICIENT_HISTORY"]
    MIN -- yes --> SCORE["score, risk level, qualifiers, signals"]
    SCORE --> OK["200"]
```

* **LRU**: default capacity 3 versions (`MODEL_CACHE_SIZE`), keyed by `(version, sha256)`; eviction by least recently scored; load guarded by a per-version lock (single-flight) so concurrent first requests load once; load timeout 10 s. Hash is verified **at load only** (cached models are immutable in memory); `verify` endpoint forces re-load.
* Failures are never silently fallen back to another version: the response states the requested version's problem. Registry/Core, not the service, decides which version to request.
* Warm-up: on start the service may preload the version given by `PRELOAD_VERSION` (optional); readiness does not depend on it.

### 5.5 Input validation

Pydantic v2 strict models (`extra="forbid"`): decimals parsed from strings into `Decimal` (≤ 4 fractional digits, positive, ≤ 1e12), ISO dates/timestamps with `Z`, caps (`employeeHistory.rows ≤ 300`, `peerSample.amounts ≤ 500`), enums, plus the invariants of 3.4. Request body limit 1 MB, per-request compute budget: **service timeout 3 s** (soft, checked between stages); `MAX_CONCURRENCY=8` via semaphore (excess → 503 `OVERLOADED`). Core's client timeouts: connect 1 s, read 5 s.

### 5.6 Explanation signals (observation vs statistical inference)

For `iforest`/`hgb`, contributions are computed by **group ablation**: the 27 features are partitioned into groups — `AMOUNT_VS_PEERS` (1–4), `EMPLOYEE_AMOUNT_HISTORY` (5), `ACTIVITY_FREQUENCY` (6–9), `MERCHANT_NOVELTY` (10–12), `REPEATED_AMOUNT` (13–14), `TIMING` (15–16), `CATEGORY` (17–23, flags 24–27 stay fixed). For each group, replace its features by the **reference (training-median) values** stored in the artifact and measure `contribution = score − score_ablated` (deterministic, no sampling). Up to 3 groups with `contribution > 0.02` are returned, sorted descending; `direction` is `RAISES_RISK`; groups that reduce risk are not listed in v1. For `zbase`, only `AMOUNT_VS_PEERS`. This is a *model-attribution heuristic*, not causality; the docs and UI say so.

Each signal carries two separate parts, mirroring AC-08 ("distinguish direct observations from statistical inferences"):

* `observations` — values **computed directly from submitted data** (amount, currency, peer median/count/percentile, employee's 7d/30d counts, whether the merchant was previously seen by this employee, tenant merchant share, repeat count). These are facts and may be echoed by the LLM as evidence (`ML-n` ids in [09](09-LLM-Explanation-Design.md)).
* `inference` — a fixed, template-based statement (`code` + English text) saying the *model* associates this pattern with unusual behaviour. It is an inference from historical statistics, never a claim of wrongdoing.

Observation values are formatted from the evidence, not from model internals, and are part of what the Core API persists in `features_json` → `ml_assessment`.

### 5.7 Determinism and tolerance (AC-08.2)

* Pinned `numpy`/`scikit-learn`/`joblib` in `requirements.lock`; service container built from the same lock as training.
* **Documented tolerance:** same model version + identical bundle ⇒ identical features (relative error ≤ 1e-9) and `|score_a − score_b| ≤ 1e-6` across runs, processes and hosts using the same locked environment; `riskLevel` must be identical unless `|score − threshold| ≤ 1e-6` (boundary, documented). Contribution values tolerance 1e-6.
* Tests (13): parity test of 3.6(3); repeat-call stability (100 calls); LRU-reload stability (evict, reload, same score); training-time score for a record vs service score from reconstructed bundle; cross-platform (CI Linux vs developer Windows) golden scores in `ml/tests/golden/scores.json`.

### 5.8 Logging and observability of the service

JSON logs per request: `ts, level, correlationId, requestId, modelVersion, outcome|code, serviceLatencyMs, nHistory, nPeers, qualified, qualifiers`. **No** amounts, merchants, descriptions or raw bundle (NFR-03). Prometheus-style `/metrics` optional (counters by outcome, histograms of latency, cache hit ratio, loaded versions). Core remains the monitoring source of truth (section 7) because its attempt rows are transactional and tenant-attributed.

---

## 6. Core API orchestration (module `assessment`, detail in [03](03-Backend-Component-Design.md))

### 6.1 Submit-time (ADR-007)

Inside the submit transaction: resolve the ACTIVE `model_version` (if none: `ml_assessment` created directly as `UNAVAILABLE`, `error_code=NO_ACTIVE_MODEL`, no task), insert `ml_assessment(status=PENDING, model_version=<pinned>, revision=<n>)` and `outbox_task(type=ML_SCORE, status=PENDING, next_attempt_at=now, attempts=0, idempotency_key="ML_SCORE:{mlAssessmentId}:{generation}")` (format owned by [04](04-Data-Model.md)). `generation` = 0 initially and +1 per explicit retry; a reassessment creates a new `ml_assessment` row and therefore a new key, so the unique key blocks accidental double-enqueue yet permits intentional new attempts.

### 6.2 Worker, statuses, retries

```mermaid
stateDiagram-v2
    [*] --> PENDING: submit tx
    PENDING --> SUCCEEDED: 200 score
    PENDING --> PENDING: transient error,<br/>attempts &lt; max, backoff
    PENDING --> UNAVAILABLE: infrastructure / model unusable /<br/>insufficient history
    PENDING --> FAILED: rejected or errored on this input
    FAILED --> PENDING: authorized retry
    UNAVAILABLE --> PENDING: authorized retry
    SUCCEEDED --> [*]
```

| Status | Meaning (never shown as low risk, never counted as success) |
|---|---|
| `PENDING` | Task queued or in progress. UI shows "scoring in progress". |
| `SUCCEEDED` | Score, threshold, risk level, model version, features recorded. |
| `FAILED` | The service was reached but could not process this input (causes per 5.3.1). |
| `UNAVAILABLE` | Scoring could not be obtained (causes and retryability per 5.3.1). |

Worker algorithm (scheduler thread pool, default 4 workers, poll interval `SPENDGUARD_OUTBOX_POLL_INTERVAL_MS`, default 1 s):

1. Claim due `PENDING` tasks only (claim statement, lock hints, lease and the reaper that recovers expired leases of crashed workers, and all timings: [03](03-Backend-Component-Design.md); columns and hints: [04](04-Data-Model.md)). The claim never reclaims an `IN_PROGRESS` row; lease recovery is solely the 03 reaper.
2. Build the bundle (tenant-scoped repository queries, `as_of = revision.submitted_at`, 3.4); compute `evidenceHash`. Bundle building and the HTTP call (step 3) happen **before** the completion transaction and hold no lock (no external IO under a lock, D1).
3. Call the service with `Authorization: Bearer <internal token>` (R14; service on internal port 8000 only), `X-Correlation-Id`, requestId = `idempotency_key + ":" + attemptNo`.
4. In **one transaction** that first takes the revision lock (D1, lock order and hints per [04](04-Data-Model.md)): insert `ml_inference_attempt(outcome, http_status, error_code, latency_ms, started_at)`; on success update `ml_assessment` → `SUCCEEDED` (score, risk_level, threshold, qualifiers, features_json, evidence_hash, latency_ms) and mark the task `DONE`; on retryable error set `attempts+1`, `next_attempt_at = now + backoff`, `last_error_code`, clear the lease, task back to `PENDING`; on terminal error set the assessment status and the task `DONE`, or `DEAD` when `attempts = max_attempts`; always write audit (`ML_ASSESSMENT_SUCCEEDED|FAILED|UNAVAILABLE`, system actor).
5. Core cross-checks the response: `modelVersion` equals pinned; `threshold` equals registry value (±1e-9) and `riskLevel == (score ≥ threshold ? ELEVATED : LOW)` — otherwise `FAILED`, `error_code=MODEL_MISMATCH` (protects against a swapped artifact).

**Suspension (D15).** Tenant suspension blocks subsequent protected user operations only. Accepted work completes: the worker claims, scores and records outcomes for tasks accepted before the suspension (the completion transaction does not re-check tenant status), and nothing is deleted. Semantics: [07 §13](07-Expense-Lifecycle-and-Review-Workflow.md).

Retry policy: max **5** attempts for transient errors (timeouts, connect errors, 503, 500); backoff 5 s, 15 s, 45 s, 2 min, 5 min with ±20 % jitter; no retry for 422/404/409 (deterministic) → terminal on first occurrence. A circuit breaker (Resilience4j) in front of the client trips at 50 % failures over 20 calls and short-circuits to *scheduled retry*, not failure, preserving attempt budgets.

### 6.3 Authorized retry and reassessment (AC-08.5, AC-08.6; D11, D14)

Both operations are **REVIEWER only, never on the reviewer's own expense** (R7); TENANT_ADMIN has no such right (D11). Paths and DTOs: [10](10-API-Specification.md). `Idempotency-Key` is required (operations `ML_RETRY`, `ML_REASSESS`; contract in [10 §1.2](10-API-Specification.md)). Both take the revision lock first (D1) and are allowed on any frozen revision regardless of expense status. They never change a recorded decision ([07 §4.2](07-Expense-Lifecycle-and-Review-Workflow.md)).

Exactly **one active `ml_assessment` per revision** (filtered unique on `(revision_id) WHERE is_active=1`, [04](04-Data-Model.md); supersedes the former per-model uniqueness).

* **Retry** re-runs the same row: increments `generation`, sets the **same** `ml_assessment` row back to `PENDING` with a new outbox task, keeps the pinned model. Prior `ml_inference_attempt` rows stay, audit `ML_RETRY_REQUESTED`.
* **Reassess** supersedes the active row (`is_active=0`, `superseded_by` set, never overwritten or deleted) and inserts the new row (PENDING + task) in **one transaction**. Target = the currently ACTIVE version (default) or an explicitly selected **verified `REGISTERED`** version (passed verification, 5.2). Audit `ML_REASSESS_REQUESTED`. Decisions keep their references to the old assessment ids.

State x action matrix (ML codes owned here; workflow semantics in [07 §12](07-Expense-Lifecycle-and-Review-Workflow.md)):

| Active row state | Retry | Reassess |
|---|---|---|
| `PENDING` | `409 ML_ASSESSMENT_IN_PROGRESS` | `409 ML_ASSESSMENT_IN_PROGRESS` |
| `SUCCEEDED` | `409 ML_ASSESSMENT_NOT_RETRYABLE` | allowed |
| `FAILED` | allowed (same row, pinned model, `generation+1`) | allowed |
| `UNAVAILABLE`, retryable cause (5.3.1) | allowed (same row, pinned model, `generation+1`) | allowed |
| `UNAVAILABLE` `INSUFFICIENT_HISTORY` | `409 ML_ASSESSMENT_NOT_RETRYABLE` | allowed |
| `UNAVAILABLE` `NO_ACTIVE_MODEL` (null model) | allowed: pins the current ACTIVE model, else `409 NO_ACTIVE_MODEL` | allowed (target ACTIVE or verified `REGISTERED`) |

The assessment shown for a revision is its single active row; superseded rows appear in the history list. Columns `generation`, `superseded_by`, `is_active`, `qualifiers_json` per [04](04-Data-Model.md). Scoring time is `as_of = revision.submitted_at` for initial, retried and reassessed scoring; bundles are rebuilt and may include late-committed history (3.2).

### 6.3.1 Concurrency

Retry/reassess and completion transactions are totally ordered by the revision lock. Two concurrent retries: the second sees `PENDING` and gets `409 ML_ASSESSMENT_IN_PROGRESS` (or replays on the same key). Decision interplay: [07 §12.1](07-Expense-Lifecycle-and-Review-Workflow.md).

### 6.4 AC-08.8 demo fixture selection (reproducible, not hard-coded)

Goal: one **compliant** expense with **ELEVATED** ML risk and one **policy-violating** expense with **LOW** ML risk, chosen from model results.

Key mechanism: scoring uses `as_of = submitted_at`, so a dataset row loaded into the app with its original `submitted_at` sees the same history cutoff as offline. In the **demo seed** the full ordinary history is bulk-loaded in one step before any scoring, so no history row can commit late and the live bundle equals the offline bundle. This equality is a property of the seed procedure, not a general guarantee: in normal operation late-committed history can change a rebuilt bundle (3.2, D8).

Procedure (`python -m training demo-fixtures --run <run> --model <version> --tenant maple-corp --policy seed/seed_policies.json`, deterministic):

1. Take the **test-split** rows of the demo tenant (never used for fitting/selection) with `submitted_at` ≥ test cut-point.
2. Score them with the *registered* artifact through the **service code path** (the same `spendguard_features` + `ScoringModel` used for serving).
3. Evaluate the seed policy (v1, by `transaction_date`) with a small Python reference mirroring [06](06-Policy-Engine-and-Duplicate-Detection.md) semantics: `COMPLIANT` iff amount ≤ limit.
4. **Fixture A (compliant + ELEVATED):** among policy-`COMPLIANT` rows with `score ≥ τ`, prefer `is_anomaly=1`; pick the row with the highest score, ties → smallest `record_id`.
5. **Fixture B (violation + LOW):** among policy-`VIOLATION` rows with `score < τ`, choose the row with the **lowest** score, ties → smallest `record_id` (a clearly ordinary-risk violation).
6. If either set is empty, the command **fails** (and the docs say so) rather than relaxing silently; the operator may widen to other tenants/splits via explicit flags, which are recorded.
7. Write `seed/demo_fixtures.json`: record ids, tenant, model version, τ, dataset id/hash, selection parameters, and the offline scores. The seed loader loads these rows (and the ordinary history) with original timestamps as `SUBMITTED`.
8. **Verification step in `scripts/reset-demo`** (R13: local/demo profiles only; the script drops and recreates the database): after seeding, the Core API scores the fixtures through the live path; the script asserts the live `riskLevel` equals the offline one and `|score_live − score_offline| ≤ 1e-6` (valid under the bulk-load precondition above); a mismatch fails loudly (e.g. model activated after selection, or history committed out of order). Fixtures are model-version-specific; changing the active model requires rerunning selection.

The scripted scenarios of requirements §7 (CAD 120/350/350.01/680 hotel) are created via the normal API with *live* ML results; they make no claim about risk level.

### 6.5 Authoritative record of a successful inference (D8, option D)

The authoritative record is: `features_json`, `feature_schema_version`, `model_version_id`, `evidence_hash`, score, threshold, risk level, and the `ml_inference_attempt` rows. The raw historical evidence is not guaranteed to be exactly reconstructible later. Contract consequences: (a) retries of unsuccessful attempts and reassessments rebuild the bundle with the same `as_of` and may include late-committed history; (b) a `SUCCEEDED` row is never recomputed or edited; (c) tests assert the stored record, not bit-identical bundle rebuilds, except in the demo-seed case of 6.4 and the golden-bundle fixtures of 3.6 (fixed datasets).

---

## 7. Monitoring (FR-10, module `monitoring`)

**Source of truth:** `ml_inference_attempt` and `ml_assessment` rows ([04](04-Data-Model.md)); all numbers are SQL aggregates over them, reproducible from stored events. Views: tenant admins and reviewers see their tenant only; platform admins see **cross-tenant operational aggregates only** (counts, latency, model version, drift status) — no amounts, merchants or expense ids (AC-10.4). Filters: `from`, `to` (UTC, half-open `[from,to)`), `modelVersion`, (tenant implied by path; platform view optional tenant filter).

### 7.1 Definitions

| Metric | Definition | Denominator / note |
|---|---|---|
| `attemptsTotal` | rows in `ml_inference_attempt` with `started_at` in period (and model filter) | each try counts |
| `attemptsSucceeded` | attempts with `outcome='SUCCEEDED'` | |
| `attemptsFailed` | `attemptsTotal − attemptsSucceeded` (timeouts, errors, rejected) with breakdown by `error_code` | a failed inference is never counted as success (AC-10.5) |
| `assessmentsByStatus` | counts of `ml_assessment` rows (active only) by `PENDING/SUCCEEDED/FAILED/UNAVAILABLE`, by `created_at` | |
| `successRate` | `attemptsSucceeded / attemptsTotal` | `UNAVAILABLE` display if `attemptsTotal = 0` |
| Latency | over **succeeded** attempts: p50, p95, p99, max of `latency_ms` (Core-measured round trip); percentile = **nearest-rank** (`ceil(p·n)`-th smallest) so SQL and tests agree; separately `serviceLatencyMs` summary | `UNAVAILABLE` if n < 1; p99 shown only when n ≥ 100 |
| Risk distribution | fixed 10 bins `[0,0.1),…,[0.9,1.0]` of `score` over the **monitoring cohort** (7.1.1), plus counts of `LOW/ELEVATED`; `elevatedRate = ELEVATED / cohort size` | not shown as probability; policy violations are never counted into any ML metric (AC-10.5) |
| Qualified share | `qualified / cohort size` | zero cohort: `null`, `status: UNAVAILABLE` |

### 7.1.1 Monitoring cohort (D16)

**Cohort** = `ml_assessment` rows with `status = SUCCEEDED` and `completed_at` in `[from,to)`, grouped per model version, **including superseded rows** (`is_active=0`), because each is a real inference of that version. Risk distribution, qualified share, feedback aggregation and drift all use this cohort. Status counts (`assessmentsByStatus`) remain as defined above (active rows, by `created_at`).

### 7.2 Reviewer-feedback aggregation (AC-10.2, D16, D17)

From `review_feedback` where `signal='ML'` joined to the referenced `ml_assessment`, restricted to the cohort (7.1.1). Feedback is immutable and unique per (assessment, reviewer) (D17, [07 §8](07-Expense-Lifecycle-and-Review-Workflow.md)), so one reviewer contributes at most one record per assessment.

* **Feedback cutoff** `feedbackAsOf`: only feedback created at or before it is counted. Default = request time; always echoed in the payload so a response is reproducible.
* **Coverage** = distinct cohort assessments with at least one ML feedback record ÷ cohort size. **Coverage, not accuracy.**
* **Usefulness rate per risk level** (`ELEVATED`, `LOW`) = `USEFUL` feedback records ÷ (`USEFUL` + `NOT_USEFUL`) feedback records on cohort assessments of that level. `INCONCLUSIVE` is excluded from the denominator and reported separately (`inconclusive` count). The wire form carries `numerator`, `denominator` and `denominatorLabel: "useful+notUseful"` (names owned by [10](10-API-Specification.md)).
* Counts `feedbackCount`, `usefulCount`, `notUsefulCount`, `inconclusiveCount` are over the same records. Wire field names (`useful`, `notUseful`, `inconclusive`, `status`) are owned by [10](10-API-Specification.md).
* **Zero denominator** (cohort size 0, or `USEFUL+NOT_USEFUL = 0`): value `null` with `status: "UNAVAILABLE"`, never 0 %.
* Every payload carries `disclaimer: "Reviewer feedback is not verified fraud ground truth, usefulness is not model accuracy"`.

### 7.3 Drift: PSI on score and key features

Compared quantities: `score` and the scale-free key features `amount_robust_z_peer`, `emp_cat_amount_ratio`, `emp_cnt_7d`, `merchant_tenant_log_rarity` (the first three are numerically comparable across currencies; `log_amount` is intentionally excluded because currency scale differs per tenant).

**Reference distribution** — computed by the training pipeline on the **validation** split (not train: tree models fit train; validation is the unbiased comparable) with the final model, stored in `metadata.referenceDistribution`:

```json
{ "n": 3600, "split": "validation",
  "score": { "edges": [0.0, 0.12, "…", 1.0], "proportions": [0.1, "…"] },
  "features": { "amount_robust_z_peer": { "edges": ["…"], "proportions": ["…"] }, "...": {} } }
```

Bin construction: up to 10 quantile-based interior edges from the reference (deduplicated for discrete features such as counts → fewer bins), outer bins open (`−∞`, `+∞`), proportions of reference rows per bin.

**PSI** over bins *i*: `PSI = Σ (a_i − e_i) · ln(a_i / e_i)`, where `e_i` = reference proportion, `a_i` = proportion of current-period values (same edges), both clipped below at `1e-4` and renormalized. Current data: `score` and `features_json` of the monitoring cohort (7.1.1) of the selected model version and period (tenant-scoped).

| PSI | State |
|---|---|
| `< 0.10` | `STABLE` |
| `0.10 – 0.25` | `MODERATE_SHIFT` |
| `> 0.25` | `SIGNIFICANT_SHIFT` |
| current n < **200** or reference missing / `n_ref < 1000` | `INSUFFICIENT_DATA` (no number shown as zero) |

Caveats shown with the metric: the reference is pooled synthetic data from four tenants (tenant-level PSI vs pooled reference can reflect legitimate tenant differences), PSI is sensitive to binning, and it is an *indication*, not an alarm system (no alerting infrastructure per AC-10.6). The thresholds (0.1/0.25) are the conventional rule of thumb and are unvalidated for this domain.

### 7.4 Controlled shift injection (AC-10.3)

`scripts/inject_shift.py --tenant maple-corp --kind amount_scale|burst|new_merchants --n 300 --seed 11 [--control]` creates `n` synthetic expenses through the **public API** as seeded employees, then waits for scoring to complete:

* `amount_scale`: category amounts × 2.2; `burst`: 5 expenses per employee-day; `new_merchants`: tail merchants only. `--control` instead draws from the *unshifted* generator distribution.
* Documented expectations (asserted in an integration test against fixtures): control run → PSI(`score`) and PSI(`amount_robust_z_peer`) `< 0.10`; `amount_scale` run → PSI(`amount_robust_z_peer`) `> 0.25` and `state=SIGNIFICANT_SHIFT`; run with `n < 200` → `INSUFFICIENT_DATA`.
* The script only writes synthetic rows through normal channels (audited), never edits history.

### 7.5 Reconciliation test (AC-10.4)

`monitoring` integration test: seed a fixture of known events (e.g. 50 attempts: 40 SUCCEEDED, 6 timeouts, 4 `MODEL_NOT_FOUND`; fixed latencies 10…500 ms; assessments across 2 tenants and 2 model versions; 12 feedback rows). The expected values live in `golden/monitoring_expected.json`, produced by an **independent** pandas script from the same fixture CSV. The test calls the monitoring API and asserts equality of counts, nearest-rank percentiles, histogram bins, feedback denominators and rates, and `INSUFFICIENT_DATA` handling; PSI is compared to the Python implementation in `spendguard_features/reference.py` on the same inputs within 1e-9 (cross-language). Tenant isolation test: tenant B's rows never change tenant A's numbers; platform view contains no financial fields (schema assertion).

---

## 8. Traceability to acceptance criteria

| AC | Where addressed | Evidence |
|---|---|---|
| 07.1 | 2.2–2.3, `datagen generate` | manifest counts (≥ 10 000 rows, 4 tenants, 6 categories, 4 anomaly types, prevalence) |
| 07.2 | 2.1 | content-hash determinism test, two-seed test |
| 07.3 | 4.1, 4.7 | `run_manifest.json`, `make ml-reproduce` |
| 07.4 | 3.2, 4.2, 4.5 | split report, frozen `selection.json`, selector tests |
| 07.5 | 4.4, 4.6 | `report.md/json` |
| 07.6 | 4.6 | breakdown + error analysis sections |
| 07.7 | 5.1, 5.4 | metadata, hash/compat tests |
| 07.8 | header, 2.5 | `synthetic: true`, report disclaimer |
| 08.1–08.3 | 3.5, 5.3, 5.7 | service tests, parity test |
| 08.4–08.5 | 5.3, 5.3.1, 6.2, 6.3 | failure-injection tests, retry test |
| 08.6 | 5.2, 6.1, 6.3 | pin-on-create test, reassessment test |
| 08.7 | 3.4, 3.6 | tenant-blind bundle, golden bundle tests, cross-tenant fixture |
| 08.8 | 6.4, 6.5 | `demo_fixtures.json`, reset-demo verification |
| 10.1–10.6 | 7, 7.1.1, 7.2 | reconciliation, shift and feedback tests |

---

## 9. Open points / assumptions

* **O-4 Tenant-wide merchant stats** are sent as scalar counts (not raw rows) to keep the bundle small and tenant-blind; they are part of `evidence-v1`.
* **O-5 Reference distribution is pooled synthetic validation data**; tenant-level drift is therefore indicative only.
* **O-6 Platform endpoints** for model registration/activation/verification and monitoring are named here functionally; paths and DTOs belong to [10](10-API-Specification.md).
* **O-7 Group-ablation attributions** are a heuristic (no SHAP dependency); only risk-raising groups are surfaced in v1.
* **O-8 Generator numbers** (rates, medians, σ) are design defaults; the first generated manifest/report is the source of truth and the document will be reconciled after the first run.
* **O-3 resolved (D8):** reproducibility is not claimed for rebuilt bundles; see 3.2 and 6.5.

---

## Change log 1.0-rc1

| ID | Sections changed |
|---|---|
| D2 (SG-002) | 6.2 step 1 (reclaim-in-claim removed, link to 03 for claim, reaper, timings) |
| D1 (SG-001) | 6.2 steps 2 and 4 (revision lock, no IO under lock), 6.3 |
| D7 (SG-007) | 5.3 / new 5.3.1 (single authoritative error and status mapping, no fallback model), 6.2 status table |
| D8 (SG-008) | 3.2 (false reproducibility claim fixed), 6.4 (AC-08.8 fixture text, bulk-load precondition), new 6.5 (option D contract), 9 |
| D11 (SG-011) | 6.3 (REVIEWER only, not own expense) |
| D14 (SG-014) | 6.3, 6.3.1 (one active per revision, ML-side matrix, reassess target ACTIVE or verified REGISTERED) |
| D15 (SG-015) | 6.2 (worker completes accepted work during suspension) |
| D16 (SG-016) | 7.1, new 7.1.1 (cohort), 7.2 (feedbackAsOf, coverage, usefulness, zero denominator), 7.3 |
| D17 (SG-017) | 7.2 (feedback per assessment and reviewer) |
| Consistency pass | 7.2 (usefulness denominator wire form `numerator`/`denominator`/`denominatorLabel`) |
