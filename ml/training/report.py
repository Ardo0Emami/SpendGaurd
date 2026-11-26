"""Markdown rendering of report.json (08 section 4.7). Every report is labelled SYNTHETIC (AC-07.8)."""
from __future__ import annotations

BANNER = ("> **SYNTHETIC DATA.** All numbers below come from a generator we wrote ourselves. Labels mean "
          "\"simulated anomaly\", never fraud. These results are not evidence of real-world fraud detection.")


def _f(x, nd=3):
    return "n/a" if x is None else (f"{x:.{nd}f}" if isinstance(x, float) else str(x))


def _row(name, s, ci=None):
    c = s["confusion"]
    return (f"| {name} | {_f(s['precision'])} | {_f(s['recall'])} | {_f(s['f1'])} | {_f(s['prAuc'])} | {_f(s['rocAuc'])} | "
            f"{_f(s['fpr'])} | {_f(s['flagRate'])} | {c['tn']}/{c['fp']}/{c['fn']}/{c['tp']} |")


HDR = ("| model | precision | recall | F1 | PR-AUC | ROC-AUC | FPR | flag rate | TN/FP/FN/TP |\n"
       "|---|---|---|---|---|---|---|---|---|")


def render(r: dict) -> str:
    L = ["# SpendGuard AI - ML evaluation report (SYNTHETIC)", "", BANNER, "",
         "## 1. Synthetic-data disclaimer", "",
         "The generator is our own model of normal behaviour. Models can learn its structure (lognormal tails, "
         "merchant pools). HGB uses labels that exist only because we generated the data; real reviewer feedback is "
         "not ground truth (FR-10), so the unsupervised path is the realistic production analogue.", "",
         "## 2. Dataset identity and class balance", "",
         f"- datasetId `{r['dataset']['datasetId']}`, contentSha256 `{r['dataset']['contentSha256']}`, seed {r['dataset']['seed']}",
         f"- rows {r['dataset']['rows']}, anomalies {r['dataset']['anomalies']}, prevalence {_f(r['dataset']['prevalence'], 4)}",
         f"- split cut points: train < `{r['split']['cutPoints']['trainEndsBefore']}` <= validation < `{r['split']['cutPoints']['validationEndsBefore']}` <= test",
         "", "| segment | rows | scorable | evaluated | prevalence (evaluated) | positives by type (all rows) |", "|---|---|---|---|---|---|"]
    for k, s in r["split"]["segments"].items():
        L.append(f"| {k} | {s['rows']} | {s['scorable']} | {s['evaluated']} | {_f(s['prevalenceEvaluated'], 4)} | {s['positivesByType']} |")
    L += ["", "Rows with fewer than MIN_PEER=10 peers cannot be scored (the service answers 422 INSUFFICIENT_HISTORY) and "
          "are excluded from fitting and evaluation; rows submitted in the 45-day burn-in are excluded from evaluation only.",
          "", "## 3. Feature schema", "",
          f"`{r['featureSchema']}`, {len(r['featureNames'])} features: " + ", ".join(f"`{n}`" for n in r["featureNames"]), "",
          "## 4. Candidates and configurations", ""]
    for k, c in r["candidates"].items():
        cfg = {a: b for a, b in c["config"].items() if a != "grid"}
        L.append(f"- **{k}**: {cfg}")
    L += ["", "## 5. Validation results and threshold decision", "", HDR]
    for k, c in r["candidates"].items():
        L.append(_row(k, c["validation"]))
    L += ["", "Threshold criterion: maximise F1 on validation subject to FPR <= 5 % (ties: largest threshold). "
          "ELEVATED is a workload-bearing flag, so FPR bounds extra reviewer attention to ~5 % of normal submissions. "
          "The same threshold is applied unchanged to the test set.", "",
          "| model | threshold | quality |", "|---|---|---|"]
    for k, c in r["candidates"].items():
        L.append(f"| {k} | {_f(c['threshold'], 6)} | {c['thresholdQuality']} |")
    sel = r["selection"]
    L += ["", f"Operating points on validation for the selected model `{sel['selected']}`:", "",
          "| FPR target | threshold | precision | recall | F1 | flag rate |", "|---|---|---|---|---|---|"]
    for o in r["candidates"][sel["selected"]]["operatingPoints"]:
        L.append(f"| {o['fprTarget'] if o['fprTarget'] is not None else 'unconstrained'} | {_f(o['threshold'], 4)} | {_f(o['precision'])} | {_f(o['recall'])} | {_f(o['f1'])} | {_f(o['flagRate'])} |")
    L += ["", "## 6. Selection decision (made on validation only, before the test split was read)", "",
          f"Rule: {sel['rule']}.", "", f"- validation PR-AUC: {sel['valPrAuc']}", f"- within tolerance: {sel['withinTolerance']}",
          f"- **selected: `{sel['selected']}`** (selection.json sha256 `{r['selectionSha256']}`)", "",
          "## 7. Test results (frozen thresholds)", "", HDR]
    for k, c in r["candidates"].items():
        L.append(_row(k + (" (selected)" if k == sel["selected"] else ""), c["test"]))
    L += ["", f"No-skill PR-AUC (= prevalence): {_f(r['candidates'][sel['selected']]['test']['noSkillPrAuc'], 4)}. "
          "95 % bootstrap CIs (1000 resamples):", "", "| model | F1 CI | PR-AUC CI |", "|---|---|---|"]
    for k, c in r["candidates"].items():
        L.append(f"| {k} | {c['ci']['f1'][0]:.3f} - {c['ci']['f1'][1]:.3f} | {c['ci']['prAuc'][0]:.3f} - {c['ci']['prAuc'][1]:.3f} |")
    base, selm = r["candidates"]["zbase"]["test"], r["candidates"][sel["selected"]]["test"]
    L += ["", f"Honest summary: selected `{sel['selected']}` has test F1 {_f(selm['f1'])} / PR-AUC {_f(selm['prAuc'])} "
          f"versus baseline `zbase` F1 {_f(base['f1'])} / PR-AUC {_f(base['prAuc'])}. No minimum F1 is asserted.", "",
          "## 8. Breakdowns", "", "Recall at the frozen threshold by anomaly type (test):", "",
          "| model | " + " | ".join(next(iter(r["candidates"].values()))["perType"].keys()) + " |",
          "|---|" + "---|" * len(next(iter(r["candidates"].values()))["perType"])]
    for k, c in r["candidates"].items():
        L.append(f"| {k} | " + " | ".join(f"{_f(v['recall'])} (n={v['n']}, median score {_f(v['medianScore'])})" for v in c["perType"].values()) + " |")
    sc = r["candidates"][sel["selected"]]
    L += ["", f"FPR by tenant (`{sel['selected']}`): " + ", ".join(f"{t}: {_f(v['fpr'])}" for t, v in sc["fprByTenant"].items()),
          "", f"FPR by category: " + ", ".join(f"{t}: {_f(v['fpr'])}" for t, v in sc["fprByCategory"].items()),
          "", f"Cold-start segment (peer or employee history insufficient): {sc['coldStart']}", "",
          "## 9. Error analysis (selected model, test split)", ""]
    ea = r["errorAnalysis"]
    L += [f"False negatives by type: {ea['falseNegativesByType']}", "", "Top false negatives (lowest score first):", "",
          "| type | score | z | percentile | 3d | 7d | reason |", "|---|---|---|---|---|---|---|"]
    for e in ea["topFalseNegatives"]:
        f = e["features"]
        L.append(f"| {e['type']} | {_f(e['score'])} | {_f(f['amount_robust_z_peer'], 2)} | {_f(f['amount_peer_percentile'])} | {f['emp_cnt_3d']:.0f} | {f['emp_cnt_7d']:.0f} | {e['plausibleReason']} |")
    L += ["", f"False positives: {ea['falsePositiveTotal']} total; causes: {ea['falsePositiveCauses']}", "",
          "Top false positives:", "", "| score | cause | z | 3d | repeat30d |", "|---|---|---|---|---|"]
    for e in ea["topFalsePositives"]:
        f = e["features"]
        L.append(f"| {_f(e['score'])} | {e['cause']} | {_f(f['amount_robust_z_peer'], 2)} | {f['emp_cnt_3d']:.0f} | {f['same_amount_repeat_30d']:.0f} |")
    L += ["", f"Permutation importance per feature group (PR-AUC drop, base {_f(ea['permutationBasePrAuc'])}):", "",
          "| group | drop | share of PR-AUC |", "|---|---|---|"]
    for g, v in ea["permutationImportance"].items():
        L.append(f"| {g} | {_f(v['prAucDrop'])} | {_f(v['shareOfPrAuc'])} |")
    L.append(f"\nGroups explaining > 60 % of PR-AUC: {ea['dominantGroupFlag'] or 'none'}")
    lk = r["leakage"]
    L += ["", "Leakage checks (08 2.4):", "", f"- metadata-only model test PR-AUC {_f(lk['metadataOnlyPrAuc'])} vs prevalence {_f(lk['testPrevalence'])} (within +-0.01: {lk['metadataOnlyWithinPlusMinus0.01']})",
          f"- label-permutation model test PR-AUC {_f(lk['permutedLabelPrAuc'])} (within +-0.01: {lk['permutedLabelWithinPlusMinus0.01']})",
          f"- {lk['note']}", "", "## 10. Limitations", "",
          "- Synthetic data from our own generator; no real-world validity claim.",
          "- Score is not a probability (`isProbability=false`); HGB scores are uncalibrated.",
          "- Per-type KS leakage checks and score-ECDF plot data are not part of this run.",
          "- Rare anomaly types have few test positives; see CIs.", "",
          "## 11. Reproduction", "", "```", r["reproduction"], "```", ""]
    return "\n".join(L)
