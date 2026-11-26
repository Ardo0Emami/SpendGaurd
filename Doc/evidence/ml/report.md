# SpendGuard AI - ML evaluation report (SYNTHETIC)

> **SYNTHETIC DATA.** All numbers below come from a generator we wrote ourselves. Labels mean "simulated anomaly", never fraud. These results are not evidence of real-world fraud detection.

## 1. Synthetic-data disclaimer

The generator is our own model of normal behaviour. Models can learn its structure (lognormal tails, merchant pools). HGB uses labels that exist only because we generated the data; real reviewer feedback is not ground truth (FR-10), so the unsupervised path is the realistic production analogue.

## 2. Dataset identity and class balance

- datasetId `sg-synth-1-s42-299a7454`, contentSha256 `299a7454acf8db324df1ed831ef66b58a0544a5b8c3175f673f22a57d7ec049f`, seed 42
- rows 24000, anomalies 963, prevalence 0.0401
- split cut points: train < `2026-03-30T23:43:28Z` <= validation < `2026-07-13T14:43:06Z` <= test

| segment | rows | scorable | evaluated | prevalence (evaluated) | positives by type (all rows) |
|---|---|---|---|---|---|
| train | 16800 | 16547 | 15489 | 0.0414 | {'EXTREME_AMOUNT': 263, 'FREQUENCY_BURST': 154, 'RARE_MERCHANT': 160, 'REPEAT_SUBMISSION': 65} |
| validation | 3600 | 3600 | 3600 | 0.0456 | {'EXTREME_AMOUNT': 63, 'FREQUENCY_BURST': 39, 'RARE_MERCHANT': 47, 'REPEAT_SUBMISSION': 15} |
| test | 3600 | 3600 | 3600 | 0.0436 | {'EXTREME_AMOUNT': 58, 'FREQUENCY_BURST': 50, 'RARE_MERCHANT': 33, 'REPEAT_SUBMISSION': 16} |

Rows with fewer than MIN_PEER=10 peers cannot be scored (the service answers 422 INSUFFICIENT_HISTORY) and are excluded from fitting and evaluation; rows submitted in the 45-day burn-in are excluded from evaluation only.

## 3. Feature schema

`fs-v1`, 27 features: `log_amount`, `amount_robust_z_peer`, `amount_peer_percentile`, `peer_n_log`, `emp_cat_amount_ratio`, `emp_cnt_3d`, `emp_cnt_7d`, `emp_cnt_30d`, `days_since_last_emp_record`, `merchant_new_for_employee`, `emp_merchant_count`, `merchant_tenant_log_rarity`, `same_amount_repeat_30d`, `same_amount_merchant_repeat_30d`, `day_of_week`, `is_weekend`, `cat_HOTEL`, `cat_MEALS`, `cat_AIRFARE`, `cat_GROUND_TRANSPORT`, `cat_OFFICE_SUPPLIES`, `cat_OTHER`, `cat_UNSEEN`, `peer_sufficient`, `emp_history_sufficient`, `emp_cat_sufficient`, `tenant_stats_sufficient`

## 4. Candidates and configurations

- **zbase**: {'rule': 'min(|amount_robust_z_peer|/10, 1)'}
- **iforest**: {'n_estimators': 300, 'max_samples': 256, 'contamination': 'auto', 'random_state': 7, 'fit': 'train features, no labels'}
- **hgb**: {'winner': {'learning_rate': 0.05, 'max_leaf_nodes': 15, 'max_iter': 150, 'l2_regularization': 1.0, 'class_weight': 'balanced'}, 'random_state': 7, 'early_stopping': False}

## 5. Validation results and threshold decision

| model | precision | recall | F1 | PR-AUC | ROC-AUC | FPR | flag rate | TN/FP/FN/TP |
|---|---|---|---|---|---|---|---|---|
| zbase | 0.532 | 0.305 | 0.388 | 0.263 | 0.747 | 0.013 | 0.026 | 3392/44/114/50 |
| iforest | 0.195 | 0.232 | 0.212 | 0.145 | 0.786 | 0.046 | 0.054 | 3279/157/126/38 |
| hgb | 0.586 | 0.579 | 0.583 | 0.635 | 0.963 | 0.019 | 0.045 | 3369/67/69/95 |

Threshold criterion: maximise F1 on validation subject to FPR <= 5 % (ties: largest threshold). ELEVATED is a workload-bearing flag, so FPR bounds extra reviewer attention to ~5 % of normal submissions. The same threshold is applied unchanged to the test set.

| model | threshold | quality |
|---|---|---|
| zbase | 0.240120 | OK |
| iforest | 0.909877 | OK |
| hgb | 0.907110 | OK |

Operating points on validation for the selected model `hgb`:

| FPR target | threshold | precision | recall | F1 | flag rate |
|---|---|---|---|---|---|
| 0.01 | 0.9415 | 0.710 | 0.433 | 0.538 | 0.028 |
| 0.02 | 0.9071 | 0.586 | 0.579 | 0.583 | 0.045 |
| 0.05 | 0.9071 | 0.586 | 0.579 | 0.583 | 0.045 |
| 0.1 | 0.9071 | 0.586 | 0.579 | 0.583 | 0.045 |
| unconstrained | 0.9071 | 0.586 | 0.579 | 0.583 | 0.045 |

## 6. Selection decision (made on validation only, before the test split was read)

Rule: validation PR-AUC; among candidates within 0.02 of best choose simplest zbase<iforest<hgb.

- validation PR-AUC: {'zbase': 0.2629973300104011, 'iforest': 0.14541858799942012, 'hgb': 0.6348513571362099}
- within tolerance: ['hgb']
- **selected: `hgb`** (selection.json sha256 `60ee66532434db9e8a3a3ad03ee9d4fa4a629b2dcfc189acd68c8731991d8ff5`)

## 7. Test results (frozen thresholds)

| model | precision | recall | F1 | PR-AUC | ROC-AUC | FPR | flag rate | TN/FP/FN/TP |
|---|---|---|---|---|---|---|---|---|
| zbase | 0.465 | 0.255 | 0.329 | 0.259 | 0.698 | 0.013 | 0.024 | 3397/46/117/40 |
| iforest | 0.250 | 0.255 | 0.252 | 0.169 | 0.810 | 0.035 | 0.044 | 3323/120/117/40 |
| hgb (selected) | 0.631 | 0.599 | 0.614 | 0.655 | 0.963 | 0.016 | 0.041 | 3388/55/63/94 |

No-skill PR-AUC (= prevalence): 0.0436. 95 % bootstrap CIs (1000 resamples):

| model | F1 CI | PR-AUC CI |
|---|---|---|
| zbase | 0.254 - 0.402 | 0.191 - 0.339 |
| iforest | 0.187 - 0.313 | 0.132 - 0.221 |
| hgb | 0.544 - 0.673 | 0.575 - 0.727 |

Honest summary: selected `hgb` has test F1 0.614 / PR-AUC 0.655 versus baseline `zbase` F1 0.329 / PR-AUC 0.259. No minimum F1 is asserted.

## 8. Breakdowns

Recall at the frozen threshold by anomaly type (test):

| model | EXTREME_AMOUNT | FREQUENCY_BURST | RARE_MERCHANT | REPEAT_SUBMISSION |
|---|---|---|---|---|
| zbase | 0.690 (n=58, median score 0.261) | 0.000 (n=50, median score 0.064) | 0.000 (n=33, median score 0.082) | 0.000 (n=16, median score 0.043) |
| iforest | 0.155 (n=58, median score 0.818) | 0.380 (n=50, median score 0.865) | 0.121 (n=33, median score 0.463) | 0.500 (n=16, median score 0.915) |
| hgb | 0.828 (n=58, median score 0.959) | 0.200 (n=50, median score 0.771) | 0.697 (n=33, median score 0.929) | 0.812 (n=16, median score 0.991) |

FPR by tenant (`hgb`): lakeside-llc: 0.016, maple-corp: 0.016, nordlicht-gmbh: 0.022, thames-partners: 0.006

FPR by category: AIRFARE: 0.014, GROUND_TRANSPORT: 0.013, HOTEL: 0.027, MEALS: 0.013, OFFICE_SUPPLIES: 0.019, OTHER: 0.016

Cold-start segment (peer or employee history insufficient): {'n': 72, 'positives': 2, 'flagRate': 0.027777777777777776, 'fpr': 0.02857142857142857, 'recall': 0.0}

## 9. Error analysis (selected model, test split)

False negatives by type: {'EXTREME_AMOUNT': 10, 'FREQUENCY_BURST': 40, 'RARE_MERCHANT': 10, 'REPEAT_SUBMISSION': 3}

Top false negatives (lowest score first):

| type | score | z | percentile | 3d | 7d | reason |
|---|---|---|---|---|---|---|
| REPEAT_SUBMISSION | 0.009 | -1.59 | 0.066 | 0 | 1 | duplicate not distinguished from recurring identical spend (same-amount repeats 30d=0) |
| FREQUENCY_BURST | 0.011 | -1.31 | 0.104 | 0 | 0 | burst record with ordinary activity counts (3d=0, 7d=0); legitimate trip clusters look the same |
| REPEAT_SUBMISSION | 0.014 | 0.40 | 0.640 | 0 | 0 | duplicate not distinguished from recurring identical spend (same-amount repeats 30d=0) |
| FREQUENCY_BURST | 0.046 | 0.04 | 0.507 | 1 | 1 | burst record with ordinary activity counts (3d=1, 7d=1); legitimate trip clusters look the same |
| REPEAT_SUBMISSION | 0.048 | 0.22 | 0.624 | 1 | 1 | duplicate not distinguished from recurring identical spend (same-amount repeats 30d=0) |
| FREQUENCY_BURST | 0.169 | 1.58 | 0.954 | 2 | 2 | burst record with ordinary activity counts (3d=2, 7d=2); legitimate trip clusters look the same |
| FREQUENCY_BURST | 0.201 | 1.23 | 0.894 | 2 | 3 | burst record with ordinary activity counts (3d=2, 7d=3); legitimate trip clusters look the same |
| FREQUENCY_BURST | 0.244 | 0.60 | 0.720 | 2 | 2 | burst record with ordinary activity counts (3d=2, 7d=2); legitimate trip clusters look the same |
| FREQUENCY_BURST | 0.327 | -0.36 | 0.352 | 2 | 2 | burst record with ordinary activity counts (3d=2, 7d=2); legitimate trip clusters look the same |
| RARE_MERCHANT | 0.331 | 0.18 | 0.558 | 0 | 1 | amount near the peer middle (percentile 0.56); rarity 7.3 alone is ambiguous (2.5% of normals use tail merchants) |
| FREQUENCY_BURST | 0.356 | -1.25 | 0.103 | 3 | 3 | burst record with ordinary activity counts (3d=3, 7d=3); legitimate trip clusters look the same |
| FREQUENCY_BURST | 0.422 | -0.83 | 0.174 | 4 | 4 | burst record with ordinary activity counts (3d=4, 7d=4); legitimate trip clusters look the same |
| FREQUENCY_BURST | 0.436 | 0.80 | 0.784 | 3 | 3 | burst record with ordinary activity counts (3d=3, 7d=3); legitimate trip clusters look the same |
| FREQUENCY_BURST | 0.438 | -0.94 | 0.156 | 3 | 3 | burst record with ordinary activity counts (3d=3, 7d=3); legitimate trip clusters look the same |
| FREQUENCY_BURST | 0.452 | -0.48 | 0.316 | 2 | 2 | burst record with ordinary activity counts (3d=2, 7d=2); legitimate trip clusters look the same |
| EXTREME_AMOUNT | 0.474 | 2.06 | 0.970 | 0 | 0 | amount only 2.1 robust SDs above peer median (percentile 0.970); within the plausible tail the generator samples from |
| FREQUENCY_BURST | 0.533 | 1.03 | 0.844 | 2 | 2 | burst record with ordinary activity counts (3d=2, 7d=2); legitimate trip clusters look the same |
| EXTREME_AMOUNT | 0.603 | 1.98 | 0.972 | 0 | 0 | amount only 2.0 robust SDs above peer median (percentile 0.972); within the plausible tail the generator samples from |
| FREQUENCY_BURST | 0.607 | 0.03 | 0.510 | 4 | 4 | burst record with ordinary activity counts (3d=4, 7d=4); legitimate trip clusters look the same |
| FREQUENCY_BURST | 0.657 | 0.61 | 0.732 | 3 | 3 | burst record with ordinary activity counts (3d=3, 7d=3); legitimate trip clusters look the same |

False positives: 55 total; causes: {'natural lognormal amount tail': 12, 'normal trip cluster / busy days': 6, 'other': 13, 'recurring identical spend': 2, 'tail merchant': 22}

Top false positives:

| score | cause | z | 3d | repeat30d |
|---|---|---|---|---|
| 0.985 | natural lognormal amount tail | 3.35 | 1 | 0 |
| 0.984 | natural lognormal amount tail | 3.15 | 0 | 0 |
| 0.982 | natural lognormal amount tail | 2.67 | 0 | 0 |
| 0.977 | natural lognormal amount tail | 2.71 | 0 | 0 |
| 0.975 | recurring identical spend | -1.21 | 1 | 1 |
| 0.972 | other | 2.35 | 0 | 0 |
| 0.970 | natural lognormal amount tail | 2.69 | 0 | 0 |
| 0.965 | recurring identical spend | 0.30 | 2 | 1 |
| 0.965 | natural lognormal amount tail | 2.83 | 0 | 0 |
| 0.959 | natural lognormal amount tail | 2.51 | 0 | 0 |
| 0.957 | tail merchant | 0.67 | 0 | 0 |
| 0.956 | other | 2.29 | 0 | 0 |
| 0.956 | natural lognormal amount tail | 2.62 | 1 | 0 |
| 0.955 | tail merchant | 1.33 | 0 | 0 |
| 0.952 | other | 2.50 | 0 | 0 |
| 0.951 | tail merchant | 2.24 | 0 | 0 |
| 0.951 | other | 2.50 | 0 | 0 |
| 0.949 | tail merchant | 1.65 | 0 | 0 |
| 0.949 | tail merchant | 0.97 | 1 | 0 |
| 0.949 | tail merchant | 0.73 | 0 | 0 |

Permutation importance per feature group (PR-AUC drop, base 0.655):

| group | drop | share of PR-AUC |
|---|---|---|
| AMOUNT_VS_PEERS | 0.420 | 0.641 |
| EMPLOYEE_AMOUNT_HISTORY | 0.013 | 0.020 |
| ACTIVITY_FREQUENCY | 0.155 | 0.236 |
| MERCHANT_NOVELTY | 0.147 | 0.225 |
| REPEATED_AMOUNT | 0.148 | 0.225 |
| TIMING | 0.010 | 0.015 |
| CATEGORY | 0.011 | 0.017 |

Groups explaining > 60 % of PR-AUC: ['AMOUNT_VS_PEERS']

Leakage checks (08 2.4):

- metadata-only model test PR-AUC 0.038 vs prevalence 0.044 (within +-0.01: True)
- label-permutation model test PR-AUC 0.049 (within +-0.01: True)
- Check (2) per-type KS tests are not implemented; see README design notes.

## 10. Limitations

- Synthetic data from our own generator; no real-world validity claim.
- Score is not a probability (`isProbability=false`); HGB scores are uncalibrated.
- Per-type KS leakage checks and score-ECDF plot data are not part of this run.
- Rare anomaly types have few test positives; see CIs.

## 11. Reproduction

```
python -m datagen.generate --seed 42 --rows 24000 --out <dataset dir>
python -m training run --dataset <dataset dir> --seed 7 --out <run dir> --artifacts <models dir> --version-tag 2026.11.1
```
