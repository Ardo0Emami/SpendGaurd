"""Evaluation metrics, threshold selection and bootstrap CIs (08 sections 4.4, 4.6)."""
from __future__ import annotations

import numpy as np
from sklearn.metrics import average_precision_score, roc_auc_score

FPR_CAP = 0.05
CRITERION = "MAX_F1_FPR_LE_0.05"


def confusion(y, flag) -> dict:
    y, flag = np.asarray(y).astype(bool), np.asarray(flag).astype(bool)
    return {"tn": int((~y & ~flag).sum()), "fp": int((~y & flag).sum()),
            "fn": int((y & ~flag).sum()), "tp": int((y & flag).sum())}


def _div(a, b):
    return float(a) / float(b) if b else None


def summarize(y, score, tau: float) -> dict:
    y = np.asarray(y)
    flag = np.asarray(score) >= tau
    c = confusion(y, flag)
    p, r = _div(c["tp"], c["tp"] + c["fp"]), _div(c["tp"], c["tp"] + c["fn"])
    f1 = _div(2 * c["tp"], 2 * c["tp"] + c["fp"] + c["fn"])
    fpr = _div(c["fp"], c["fp"] + c["tn"])
    both = len(set(y.tolist())) == 2
    return {"n": int(len(y)), "positives": int(y.sum()), "prevalence": float(y.mean()) if len(y) else None,
            "threshold": float(tau), "confusion": c, "precision": p, "recall": r, "f1": f1, "fpr": fpr,
            "specificity": None if fpr is None else 1 - fpr, "flagRate": float(flag.mean()) if len(y) else None,
            "prAuc": float(average_precision_score(y, score)) if both else None,
            "rocAuc": float(roc_auc_score(y, score)) if both else None,
            "noSkillPrAuc": float(y.mean()) if len(y) else None}


def choose_threshold(y, score) -> tuple:
    """max F1 s.t. FPR <= 5 % on validation; ties -> largest tau; fallback marks WEAK (08 4.4)."""
    y = np.asarray(y).astype(bool)
    score = np.asarray(score)
    best = None
    for tau in np.unique(score)[::-1]:  # descending: first strict improvement keeps the largest tau
        flag = score >= tau
        tp, fp = int((y & flag).sum()), int((~y & flag).sum())
        fn, tn = int((y & ~flag).sum()), int((~y & ~flag).sum())
        if fp / max(fp + tn, 1) > FPR_CAP:
            continue
        f1 = 2 * tp / max(2 * tp + fp + fn, 1)
        if best is None or f1 > best[0]:
            best = (f1, float(tau))
    if best is not None and best[0] > 0:
        return _clamp(best[1]), "OK"
    # fallback: lowest tau with FPR <= 5 %
    for tau in np.unique(score):
        flag = score >= tau
        fp, tn = int((~y & flag).sum()), int((~y & ~flag).sum())
        if fp / max(fp + tn, 1) <= FPR_CAP:
            return _clamp(float(tau)), "WEAK"
    return _clamp(float(score.max())), "WEAK"


def _clamp(t: float) -> float:
    return float(min(max(t, 1e-9), 1 - 1e-9))  # Core requires threshold in (0,1)


def operating_points(y, score) -> list:
    y = np.asarray(y).astype(bool)
    score = np.asarray(score)
    out = []
    neg = max(int((~y).sum()), 1)
    for target in (0.01, 0.02, 0.05, 0.10, None):
        best = None
        for tau in np.unique(score)[::-1]:
            flag = score >= tau
            tp, fp = int((y & flag).sum()), int((~y & flag).sum())
            fn = int((y & ~flag).sum())
            if target is not None and fp / neg > target:
                continue
            f1 = 2 * tp / max(2 * tp + fp + fn, 1)
            if best is None or f1 > best[0]:
                best = (f1, float(tau), tp, fp, fn)
        if best is None:
            continue
        f1, tau, tp, fp, fn = best
        out.append({"fprTarget": target, "threshold": tau, "precision": _div(tp, tp + fp), "recall": _div(tp, tp + fn),
                    "f1": f1, "fpr": fp / neg, "flagRate": (tp + fp) / len(y)})
    return out


def bootstrap_ci(y, score, tau, seed: int, n: int = 1000) -> dict:
    y, score = np.asarray(y), np.asarray(score)
    rng = np.random.default_rng(seed)
    f1s, aps = [], []
    for _ in range(n):
        i = rng.integers(0, len(y), len(y))
        yy, ss = y[i], score[i]
        if yy.sum() == 0:
            continue
        flag = ss >= tau
        tp, fp, fn = int((yy.astype(bool) & flag).sum()), int((~yy.astype(bool) & flag).sum()), int((yy.astype(bool) & ~flag).sum())
        f1s.append(2 * tp / max(2 * tp + fp + fn, 1))
        aps.append(average_precision_score(yy, ss))
    q = lambda a: [float(np.percentile(a, 2.5)), float(np.percentile(a, 97.5))]  # noqa: E731
    return {"resamples": n, "f1": q(f1s), "prAuc": q(aps)}


def per_type_recall(atype, score, tau, types) -> dict:
    atype, score = np.asarray(atype), np.asarray(score)
    out = {}
    for t in types:
        m = atype == t
        out[t] = {"n": int(m.sum()), "recall": _div((score[m] >= tau).sum(), m.sum()),
                  "medianScore": float(np.median(score[m])) if m.any() else None}
    return out


def fpr_by(group, y, score, tau) -> dict:
    group, y, score = np.asarray(group), np.asarray(y).astype(bool), np.asarray(score)
    out = {}
    for g in sorted(set(group.tolist())):
        m = (group == g) & ~y
        out[g] = {"negatives": int(m.sum()), "fpr": _div((score[m] >= tau).sum(), m.sum())}
    return out
