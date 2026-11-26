# SpendGuard AI - ML (`ml/`)

Synthetic dataset generator, point-in-time feature library, training/evaluation, model artifacts and the FastAPI
inference service. Design authority: `Doc/08-ML-Pipeline-and-Inference.md` and `Doc/10-API-Specification.md` section 5.

**All data and results here are SYNTHETIC.** Labels mean "simulated anomaly", never fraud.

| Package | Content |
|---|---|
| `spendguard_features/` | `fs-v1` features, `evidence-v1` bundle parsing/validation, reference selector + `BundleStream`, `ScoringModel` (scoring + group-ablation signals), PSI drift. Used by training **and** the service. |
| `datagen/` | Deterministic generator (`sg-synth-1`), manifest, app seed fixture |
| `training/` | `run` / `export` CLI, metrics, report, artifact export |
| `service/` | FastAPI app, hash-verifying model store with LRU, `Dockerfile` (in `ml/`) |
| `tests/` | pytest (69 tests) |

## Setup (Python 3.12 or 3.13)

```bash
cd ml
python -m venv .venv && . .venv/Scripts/activate        # Linux/macOS: . .venv/bin/activate
pip install -r requirements-dev.txt && pip install -e .  # requirements.txt = service runtime only; -train adds tzdata
```

## Commands

```bash
# 1. dataset (24 000 rows, 4 tenants, ~963 anomalies) + manifest + seed fixture; ~3 s
python -m datagen.generate --seed 42 --out data/generated/sg-synth-1-s42      # from repo root: --out ml/data/generated/...
python -m datagen verify data/generated/sg-synth-1-s42                         # recompute hashes

# 2. train + evaluate + export the selected model (~1 min)
python -m training run --dataset data/generated/sg-synth-1-s42 --seed 7 \
       --out runs/sg-synth-1-s42-r7 --artifacts artifacts --version-tag 2026.11.1
python -m training export --run runs/sg-synth-1-s42-r7 --model zbase --version zbase-2026.11.1 --out artifacts   # any candidate

# 3. serve (MODEL_DIR = artifact store, read-only in production)
MODEL_DIR=artifacts ML_SERVICE_TOKEN=change-me uvicorn service.app:app_factory --factory --port 8000

# 4. tests (~70 s; runs a real datagen + training end to end)
python -m pytest tests -q
```

Docker: `docker build -t spendguard-ml ml/` (bakes `ml/artifacts/`; use `--build-arg MODEL_SRC=none`-style empty dir and mount
`/models` read-only instead if preferred), `docker run -e ML_SERVICE_TOKEN=... -p 8000:8000 spendguard-ml`. Python 3.12-slim, non-root, healthcheck on `/healthz`. Not built in this session.

Outputs of `training run`: `report.md`, `report.json`, `run_manifest.json`, `selection.json` (written and hashed before the test split
is unlocked), `candidates.json`, `models/<kind>.joblib`, and `artifacts/<kind>-<tag>/{model.joblib,metadata.json,report.json}`.
Committed evidence copy: `Doc/evidence/ml/`.

## Results (seed 42 dataset, training seed 7) - SYNTHETIC

Temporal 70/15/15 split by `submitted_at`; thresholds chosen on validation (max F1 subject to FPR <= 5 %); test touched once.

| model | precision | recall | F1 | PR-AUC | FPR | test F1 95 % CI |
|---|---|---|---|---|---|---|
| zbase (robust-z baseline) | 0.465 | 0.255 | 0.329 | 0.259 | 0.013 | 0.25 - 0.40 |
| iforest | 0.250 | 0.255 | 0.252 | 0.169 | 0.035 | 0.19 - 0.31 |
| **hgb (selected)** | 0.631 | 0.599 | 0.614 | 0.655 | 0.016 | 0.54 - 0.67 |

Test prevalence 4.4 % (no-skill PR-AUC 0.044). Selected `hgb-2026.11.1` because its validation PR-AUC (0.635) beat the
others by far more than the 0.02 simplicity tolerance. Recall by type (hgb, test): EXTREME_AMOUNT 0.83, REPEAT_SUBMISSION 0.81,
RARE_MERCHANT 0.70, FREQUENCY_BURST 0.20 (burst records look like legitimate trip clusters). Isolation Forest does **not** beat the
baseline on PR-AUC/F1 (its ROC-AUC 0.81 is higher than zbase 0.70 but at the 5 %-FPR budget it is worse); that is reported as is.
The supervised model learned the generator's structure and uses labels that only exist because we generated the data; the
unsupervised path is the realistic production analogue. Permutation importance: `AMOUNT_VS_PEERS` explains 64 % of PR-AUC (flagged
> 60 % by the report). Leakage checks: metadata-only model PR-AUC 0.038 and label-permuted model 0.049, both ~ prevalence.
See `Doc/evidence/ml/report.md` for the full report (CIs, confusion matrices, operating points, error analysis).

## Service API (`ml/service`)

Auth `Authorization: Bearer $ML_SERVICE_TOKEN` on `/v1/*` (missing/malformed 401, wrong token 403, both `UNAUTHORIZED`);
`/healthz` and `/readyz` are unauthenticated. `X-Correlation-Id` is echoed (generated if absent). Errors are `application/problem+json`
`{type,title,status,code,detail}`.

`POST /v1/score` request: `{requestId, modelVersion, expectedSha256, bundle:{schema:"evidence-v1", featureSchema:"fs-v1", asOf,
expense:{transactionDate,category,merchantNormalized,amount,currency,country}, employeeHistory:{windowDays,cap,truncated,rows:[{transactionDate,
submittedAt,category,merchantNormalized,amount,currency}]}, peerSample:{category,currency,windowDays,cap,truncated,amounts[]},
tenantMerchantStats:{windowDays,merchantCount,totalCount}}}` (unknown fields rejected; amounts are decimal strings).
Response: `{requestId, modelVersion, featureSchema, score, threshold, riskLevel, scoreSemantics, qualified, qualifiers, features{27},
signals[{group,contribution,direction,observations,inference}], evidenceHash, serviceLatencyMs}`.

| Condition | HTTP / `code` |
|---|---|
| schema/invariant violation, bad version/sha format, body > 1 MB | 422 `INVALID_BUNDLE` |
| `n_P < 10` peers | 422 `INSUFFICIENT_HISTORY` (no score field) |
| unknown version | 404 `MODEL_NOT_FOUND` |
| hash differs from `expectedSha256` / `metadata.modelSha256` | 409 `MODEL_HASH_MISMATCH` |
| schema / feature names / numpy+sklearn major.minor / unreadable metadata | 409 `MODEL_INCOMPATIBLE` |
| unpickling failure | 503 `MODEL_LOAD_FAILED` (failed loads negative-cached 30 s) |
| `MAX_CONCURRENCY` (8) exceeded | 503 `OVERLOADED` |
| unexpected / non-finite score / 3 s compute budget exceeded | 500 `INTERNAL_ERROR` |

`10 <= n_P < 30`, short employee/tenant history or unseen category return 200 with `qualified=true` and `qualifiers`.
`POST /v1/models/{version}/verify` body `{expectedSha256}` -> `{status:"OK", metadata:{...}}` (forces reload, runs a smoke score).
`GET /v1/models` -> `{models:[{version,sha256,featureSchemaVersion,threshold,loaded,verified,problem?}]}`.
Env: `MODEL_DIR` (default `/models`), `ML_SERVICE_TOKEN` (required; service refuses to start without it), `MODEL_CACHE_SIZE` (3),
`MAX_CONCURRENCY` (8), `LOG_LEVEL`. JSON logs (`ts, level, correlationId, requestId, modelVersion, outcome|code, serviceLatencyMs,
nHistory, nPeers, qualified, qualifiers`) never contain amounts, merchants or bundles.

## App seed fixture schema (`<dataset>/seed/app_seed_fixture.json`)

`{schema:"spendguard-app-seed-1", generatorVersion, seed, synthetic:true, categories:[...6], tenants:[{slug,displayName,status,defaultCurrency,timeZone,country}],
orgUnits:[{orgUnitId,tenantSlug,name}], members:[{tenantSlug|null,email,employeeId|null,orgUnitId|null,role,grade|null}],
policies:[{tenantSlug,version,effectiveFrom,currency,limits:{CATEGORY:int}}],
expenses:[{recordId,tenantSlug,memberEmail,employeeId,orgUnitId,category,merchant,merchantNormalized,amount(string),currency,country,transactionDate,submittedAt}]}`

Roles: `EMPLOYEE` (`employee-<n>@<slug>.example.test`), per tenant `TENANT_ADMIN`, 2 `REVIEWER`, `AUDITOR`, plus one `PLATFORM_ADMIN`
(tenantSlug null). No passwords or hashes (seeder sets credentials from env). Policy v1 per tenant (CAD: HOTEL 350, MEALS 80, AIRFARE 1500,
GROUND_TRANSPORT 120, OFFICE_SUPPLIES 300; other currencies scaled by the plausibility scale, not FX) and a future-dated v2 (HOTEL 400 scaled).
`expenses` are the 2 000 most recent dataset rows (no labels). The fixture is for seeding only; training never reads it.

## Design notes (ambiguities and deviations)

- Output is CSV only (no Parquet/pyarrow dependency); content hash = sha256(`expenses.csv` + `labels.csv`) in file order `(submitted_at, record_id)`.
- Manifest omits `createdAt` so all outputs are byte-identical for a seed (requirement) - 08 listed it as informational. Artifact `metadata.json` does carry `createdAt`.
- 08 requires >= 30 positives per anomaly type per segment, but REPEAT_SUBMISSION at 0.4 % of 24 000 rows is ~96 rows, ~14 per 15 % segment. The guarantee is
  relaxed to `--min-per-segment` (default 10) in the generator and `MIN_POS_PER_SEGMENT = 10` in training; rates are unchanged. Small-sample caveat applies to its recall.
- Only `python -m datagen.generate` / `python -m datagen generate|verify` exist; the 08 `--generator-version` flag and the CI hash pin for `--seed 1 --rows 2000` are not implemented
  (the version is a code constant). The seed fixture is one JSON file instead of 08's several CSV/JSON files.
- Not implemented from 08 section 2.4/4.6: per-type KS test (2.4 check 2), score-ECDF plot data, `training register`, `make ml-reproduce`, `/metrics`, load timeout (10 s),
  cross-platform `golden/scores.json`, Java golden bundles. Selector equivalence is tested on 150 random records (08: 500), parity on 3 x 60 records (08: 1 000).
- Rows with `n_P < 10` are excluded from fitting/evaluation (the service cannot score them: 422). Burn-in (first 45 days) excluded from evaluation only. Cold-start metrics reported separately.
- No revisions exist in the generated dataset, so `expense_id == record_id`; the reference selector still excludes same-expense rows (tested with a synthetic prior revision).
- `/healthz` and `/readyz` are unauthenticated (container health checks); everything under `/v1` requires the bearer token.
- Threshold is clamped into (0, 1) (Core requires an open interval). `riskLevel`: `score >= threshold` -> `ELEVATED`.
- PSI bins: 10 quantile interior edges (deduplicated), outer bins open, bin = `(e[i-1], e[i]]`; reference built on the validation split of the *selected* model (all candidates store one).
- Signals: group-ablation with training-median reference values; only groups with contribution > 0.02, max 3. Observations are echoed from the request evidence; `inference` is a fixed template.
- The HGB grid is run with `threadpool_limits(1)` for reproducibility; artifact bytes were identical across two independent runs on this machine.
- Library pins were taken from a clean venv on Python 3.13 (numpy 2.5.5, scikit-learn 1.9.1); not yet installed/tested on 3.12 (wheels exist for both). The service refuses artifacts whose numpy/scikit-learn major.minor differs.
