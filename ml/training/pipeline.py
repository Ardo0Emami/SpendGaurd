"""Training pipeline stages: load -> features -> split -> fit candidates -> select + threshold (validation only)
-> FREEZE -> test -> error analysis (08 section 4)."""
from __future__ import annotations

import csv
import hashlib
import json
import time
from datetime import date, timedelta
from pathlib import Path

import numpy as np
from sklearn.ensemble import HistGradientBoostingClassifier, IsolationForest
from sklearn.metrics import average_precision_score
from threadpoolctl import threadpool_limits

from spendguard_features import CATEGORIES, FEATURE_NAMES, C
from spendguard_features.bundle import BundleStream, parse_bundle
from spendguard_features.features import InsufficientHistory, compute_features
from spendguard_features.model import ScoringModel
from spendguard_features.reference import build_reference_distribution
from spendguard_features.schema import DRIFT_FEATURES, FEATURE_GROUPS

from . import metrics as M

TYPES = ("EXTREME_AMOUNT", "FREQUENCY_BURST", "RARE_MERCHANT", "REPEAT_SUBMISSION")
SIMPLICITY = ("zbase", "iforest", "hgb")
HGB_GRID = [dict(learning_rate=lr, max_leaf_nodes=ml, max_iter=mi, l2_regularization=l2, class_weight=cw)
            for lr in (0.05, 0.1) for ml in (15, 31) for mi in (150, 300) for l2 in (0.0, 1.0) for cw in (None, "balanced")]
IFOREST_CFG = dict(n_estimators=300, max_samples=256, contamination="auto")
MIN_POS_PER_SEGMENT = 10


class SplitAccessError(RuntimeError):
    pass


class FrozenSplit:
    """Holds the test arrays; unreadable until the selection file exists and still matches its recorded hash."""

    def __init__(self, payload: dict):
        self._payload = payload
        self._unlocked = False

    def unlock(self, selection_path: Path, expected_sha: str) -> None:
        p = Path(selection_path)
        if not p.exists() or hashlib.sha256(p.read_bytes()).hexdigest() != expected_sha:
            raise SplitAccessError("selection.json missing or modified: refusing to touch the test split")
        self._unlocked = True

    def get(self) -> dict:
        if not self._unlocked:
            raise SplitAccessError("test split is frozen until selection.json is written")
        return self._payload


# ---------------------------------------------------------------- data

def load_dataset(path: Path) -> tuple:
    path = Path(path)
    manifest = json.loads((path / "manifest.json").read_text(encoding="utf-8"))
    h = hashlib.sha256((path / "expenses.csv").read_bytes() + (path / "labels.csv").read_bytes()).hexdigest()
    if h != manifest["contentSha256"]:
        raise ValueError("dataset content hash differs from manifest")
    with open(path / "labels.csv", newline="", encoding="utf-8") as f:
        labels = {r["record_id"]: r for r in csv.DictReader(f)}
    with open(path / "expenses.csv", newline="", encoding="utf-8") as f:
        recs = list(csv.DictReader(f))
    return recs, labels, manifest


def featurize(recs: list) -> dict:
    """Features for every record from the point-in-time bundle the Core API would have built (single code path:
    parse_bundle -> compute_features, identical to the service)."""
    stream = BundleStream(recs)
    n = len(recs)
    X = np.full((n, len(FEATURE_NAMES)), np.nan)
    ok = np.zeros(n, dtype=bool)
    quals = [None] * n
    for i in range(n):
        try:
            res = compute_features(parse_bundle(stream.bundle(i)))
        except InsufficientHistory:
            continue
        X[i] = res.vector()
        ok[i] = True
        quals[i] = res.qualifiers
    return {"X": X, "scorable": ok, "qualifiers": quals}


def build_arrays(recs: list, labels: dict, manifest: dict) -> dict:
    d = featurize(recs)
    n = len(recs)
    subs = [r["submitted_at"] for r in recs]  # already sorted by (submitted_at, record_id)
    c1, c2 = subs[int(0.70 * n)], subs[int(0.85 * n)]
    split = np.array([0 if s < c1 else (1 if s < c2 else 2) for s in subs])
    start = date.fromisoformat(manifest["params"]["periodStart"]) + timedelta(days=manifest["params"]["burnInDays"])
    burn = np.array([s < start.isoformat() for s in subs])
    y = np.array([int(labels[r["record_id"]]["is_anomaly"]) for r in recs])
    atype = np.array([labels[r["record_id"]]["anomaly_type"] for r in recs])
    cold = ~(d["X"][:, FEATURE_NAMES.index("peer_sufficient")] == 1) | ~(d["X"][:, FEATURE_NAMES.index("emp_history_sufficient")] == 1)
    d.update(y=y, atype=atype, split=split, burn=burn, cold=cold & d["scorable"], cuts=(c1, c2),
             tenant=np.array([r["tenant_id"] for r in recs]), category=np.array([r["category"] for r in recs]),
             recs=recs)
    d["eligible"] = d["scorable"] & ~burn
    for s, name in enumerate(("train", "validation", "test")):
        for t in TYPES:
            k = int(((atype == t) & (split == s)).sum())
            if k < MIN_POS_PER_SEGMENT:
                raise ValueError(f"{t} has only {k} positives in {name}; need >= {MIN_POS_PER_SEGMENT}")
    return d


def split_summary(d: dict) -> dict:
    out = {"cutPoints": {"trainEndsBefore": d["cuts"][0], "validationEndsBefore": d["cuts"][1]}, "segments": {}}
    for s, name in enumerate(("train", "validation", "test")):
        m = d["split"] == s
        e = m & d["eligible"]
        out["segments"][name] = {
            "rows": int(m.sum()), "scorable": int((m & d["scorable"]).sum()), "evaluated": int(e.sum()),
            "prevalenceAll": float(d["y"][m].mean()), "prevalenceEvaluated": float(d["y"][e].mean()),
            "positivesByType": {t: int(((d["atype"] == t) & m).sum()) for t in TYPES},
            "positivesByTypeEvaluated": {t: int(((d["atype"] == t) & e).sum()) for t in TYPES}}
    return out


# ---------------------------------------------------------------- candidates

def payload(kind, est=None, norm=None, medians=None) -> dict:
    return {"kind": kind, "estimator": est, "normalizer": norm, "constants": C.as_dict(),
            "featureMedians": None if medians is None else [float(v) for v in medians], "categories": list(CATEGORIES)}


def fit_candidates(d: dict, seed: int) -> dict:
    """Returns {kind: {"payload", "config"}}; fits on the training split only."""
    fit = (d["split"] == 0) & d["scorable"]
    Xtr, ytr = d["X"][fit], d["y"][fit]
    med = np.median(Xtr, axis=0)
    out = {"zbase": {"payload": payload("zbase", medians=med), "config": {"rule": "min(|amount_robust_z_peer|/10, 1)"}}}
    with threadpool_limits(1):
        iso = IsolationForest(random_state=seed, **IFOREST_CFG).fit(Xtr)
        raw = -iso.score_samples(Xtr)
        q = np.quantile(raw, np.linspace(0, 1, 1001))
        out["iforest"] = {"payload": payload("iforest", iso, {"quantiles": q}, med),
                          "config": {**IFOREST_CFG, "random_state": seed, "fit": "train features, no labels"}}
        val = (d["split"] == 1) & d["eligible"]
        best = None
        grid_results = []
        for cfg in HGB_GRID:
            clf = HistGradientBoostingClassifier(early_stopping=False, random_state=seed, **cfg).fit(Xtr, ytr)
            ap = float(average_precision_score(d["y"][val], clf.predict_proba(d["X"][val])[:, 1]))
            grid_results.append({**cfg, "valPrAuc": ap})
            if best is None or ap > best[0]:
                best = (ap, clf, cfg)
        out["hgb"] = {"payload": payload("hgb", best[1], None, med),
                      "config": {"winner": best[2], "random_state": seed, "early_stopping": False, "grid": grid_results}}
    return out


def score_all(d: dict, cand: dict) -> np.ndarray:
    s = np.full(len(d["y"]), np.nan)
    m = d["scorable"]
    s[m] = ScoringModel(cand["payload"]).score_matrix(d["X"][m])
    return s


def validate_and_select(d: dict, cands: dict) -> dict:
    """Validation-only: thresholds, metrics, selection rule. Never touches the test arrays."""
    v = (d["split"] == 1) & d["eligible"]
    res = {}
    for k, c in cands.items():
        s = score_all(d, c)
        tau, quality = M.choose_threshold(d["y"][v], s[v])
        res[k] = {"scores": s, "threshold": tau, "thresholdQuality": quality,
                  "validation": M.summarize(d["y"][v], s[v], tau),
                  "operatingPoints": M.operating_points(d["y"][v], s[v])}
    best = max(r["validation"]["prAuc"] for r in res.values())
    within = [k for k in SIMPLICITY if res[k]["validation"]["prAuc"] >= best - 0.02]
    chosen = within[0]  # simplicity ranks are distinct, so the "lower validation FPR" tie-break never applies
    selection = {"rule": "validation PR-AUC; among candidates within 0.02 of best choose simplest zbase<iforest<hgb",
                 "valPrAuc": {k: res[k]["validation"]["prAuc"] for k in SIMPLICITY}, "bestValPrAuc": best,
                 "withinTolerance": within, "selected": chosen,
                 "thresholds": {k: res[k]["threshold"] for k in SIMPLICITY}, "valFprAtThreshold": res[chosen]["validation"]["fpr"]}
    return {"results": res, "selection": selection}


# ---------------------------------------------------------------- test stage + analysis

def feature(d, name):
    return d["X"][:, FEATURE_NAMES.index(name)]


def evaluate_test(d: dict, frozen: FrozenSplit, cands: dict, vs: dict, seed: int) -> dict:
    t = frozen.get()["mask"]
    out = {}
    for k, r in vs["results"].items():
        s = r["scores"][t]
        out[k] = {"test": M.summarize(d["y"][t], s, r["threshold"]),
                  "ci": M.bootstrap_ci(d["y"][t], s, r["threshold"], seed),
                  "perType": M.per_type_recall(d["atype"][t & (d["y"] == 1)], r["scores"][t & (d["y"] == 1)], r["threshold"], TYPES),
                  "fprByTenant": M.fpr_by(d["tenant"][t], d["y"][t], s, r["threshold"]),
                  "fprByCategory": M.fpr_by(d["category"][t], d["y"][t], s, r["threshold"])}
        cold = t & d["cold"]
        cs = r["scores"][cold]
        yc = d["y"][cold]
        out[k]["coldStart"] = {"n": int(cold.sum()), "positives": int(yc.sum()),
                               "flagRate": float((cs >= r["threshold"]).mean()) if len(cs) else None,
                               "fpr": M._div(((cs >= r["threshold"]) & (yc == 0)).sum(), (yc == 0).sum()),
                               "recall": M._div(((cs >= r["threshold"]) & (yc == 1)).sum(), yc.sum())}
    return out


def _fn_reason(t: str, f: dict) -> str:
    if t == "EXTREME_AMOUNT":
        return (f"amount only {f['amount_robust_z_peer']:.1f} robust SDs above peer median (percentile {f['amount_peer_percentile']:.3f}); "
                "within the plausible tail the generator samples from")
    if t == "FREQUENCY_BURST":
        return f"burst record with ordinary activity counts (3d={f['emp_cnt_3d']:.0f}, 7d={f['emp_cnt_7d']:.0f}); legitimate trip clusters look the same"
    if t == "RARE_MERCHANT":
        return (f"amount near the peer middle (percentile {f['amount_peer_percentile']:.2f}); rarity "
                f"{f['merchant_tenant_log_rarity']:.1f} alone is ambiguous (2.5% of normals use tail merchants)")
    return ("duplicate not distinguished from recurring identical spend (same-amount repeats 30d="
            f"{f['same_amount_repeat_30d']:.0f})")


def _fp_cause(f: dict) -> str:
    if f["same_amount_repeat_30d"] >= 1:
        return "recurring identical spend"
    if f["merchant_new_for_employee"] == 1 and f["merchant_tenant_log_rarity"] > 5:
        return "tail merchant"
    if f["emp_cnt_3d"] >= 2:
        return "normal trip cluster / busy days"
    if f["amount_robust_z_peer"] >= 2.5:
        return "natural lognormal amount tail"
    return "other"


def error_analysis(d: dict, kind: str, vs: dict, cands: dict, test_mask: np.ndarray, seed: int) -> dict:
    r = vs["results"][kind]
    s, tau, y = r["scores"], r["threshold"], d["y"]
    idx = np.where(test_mask)[0]

    def feats(i):
        return {n: float(d["X"][i, j]) for j, n in enumerate(FEATURE_NAMES)}

    fn = [i for i in idx if y[i] == 1 and s[i] < tau]
    fn.sort(key=lambda i: s[i])
    fp = [i for i in idx if y[i] == 0 and s[i] >= tau]
    fp.sort(key=lambda i: -s[i])
    key = ("amount_robust_z_peer", "amount_peer_percentile", "emp_cnt_3d", "emp_cnt_7d", "merchant_new_for_employee",
           "merchant_tenant_log_rarity", "same_amount_repeat_30d")
    top_fn = [{"recordId": d["recs"][i]["record_id"], "type": str(d["atype"][i]), "score": float(s[i]),
               "features": {k: feats(i)[k] for k in key}, "plausibleReason": _fn_reason(str(d["atype"][i]), feats(i))} for i in fn[:20]]
    top_fp = [{"recordId": d["recs"][i]["record_id"], "score": float(s[i]), "cause": _fp_cause(feats(i)),
               "features": {k: feats(i)[k] for k in key}} for i in fp[:20]]
    causes = {}
    for i in fp:
        c = _fp_cause(feats(i))
        causes[c] = causes.get(c, 0) + 1
    fn_by_type = {t: sum(1 for i in fn if d["atype"][i] == t) for t in TYPES}
    # permutation importance per feature group on the test split (seeded)
    rng = np.random.default_rng(seed)
    model = ScoringModel(cands[kind]["payload"])
    Xt, yt = d["X"][test_mask], y[test_mask]
    base = average_precision_score(yt, model.score_matrix(Xt))
    imp = {}
    for g, names in FEATURE_GROUPS.items():
        cols = [FEATURE_NAMES.index(n) for n in names]
        drops = []
        for _ in range(3):
            X2 = Xt.copy()
            X2[:, cols] = Xt[rng.permutation(len(Xt))][:, cols]
            drops.append(base - average_precision_score(yt, model.score_matrix(X2)))
        imp[g] = {"prAucDrop": float(np.mean(drops)), "shareOfPrAuc": float(np.mean(drops) / base) if base else None}
    return {"topFalseNegatives": top_fn, "falseNegativesByType": fn_by_type, "topFalsePositives": top_fp,
            "falsePositiveCauses": dict(sorted(causes.items())), "falsePositiveTotal": len(fp),
            "permutationImportance": imp, "permutationBasePrAuc": float(base),
            "dominantGroupFlag": [g for g, v in imp.items() if v["shareOfPrAuc"] and v["shareOfPrAuc"] > 0.6]}


def leakage_checks(d: dict, seed: int) -> dict:
    """08 2.4 (1) and (3): metadata-only model and label-permutation model must score ~ prevalence on test."""
    recs = d["recs"]
    tenants = sorted(set(d["tenant"]))
    units = sorted({r["org_unit_id"] for r in recs})
    meta = np.array([[tenants.index(r["tenant_id"]), int(r["employee_id"][2:], 16) % 100003, units.index(r["org_unit_id"]),
                      i, int(r["record_id"][:8], 16), date.fromisoformat(r["transaction_date"]).weekday(),
                      int(r["submitted_at"][11:13])] for i, r in enumerate(recs)], dtype=float)
    tr, te = (d["split"] == 0) & d["eligible"], (d["split"] == 2) & d["eligible"]
    prev = float(d["y"][te].mean())
    with threadpool_limits(1):
        m = HistGradientBoostingClassifier(max_iter=100, random_state=seed).fit(meta[tr], d["y"][tr])
        ap_meta = float(average_precision_score(d["y"][te], m.predict_proba(meta[te])[:, 1]))
        rng = np.random.default_rng(seed)
        yperm = rng.permutation(d["y"][tr])
        p = HistGradientBoostingClassifier(max_iter=100, random_state=seed).fit(d["X"][tr], yperm)
        ap_perm = float(average_precision_score(d["y"][te], p.predict_proba(d["X"][te])[:, 1]))
    return {"testPrevalence": prev,
            "metadataOnlyPrAuc": ap_meta, "metadataOnlyWithinPlusMinus0.01": abs(ap_meta - prev) <= 0.01,
            "permutedLabelPrAuc": ap_perm, "permutedLabelWithinPlusMinus0.01": abs(ap_perm - prev) <= 0.01,
            "note": "Check (2) per-type KS tests are not implemented; see README design notes."}


def reference_for(d: dict, model_payload: dict, scores: np.ndarray) -> dict:
    v = (d["split"] == 1) & d["eligible"]
    return build_reference_distribution(scores[v], {n: feature(d, n)[v] for n in DRIFT_FEATURES})


def timed(f, *a, **k):
    t = time.perf_counter()
    r = f(*a, **k)
    return r, time.perf_counter() - t
