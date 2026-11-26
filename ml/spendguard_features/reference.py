"""Reference-distribution binning and PSI drift (08 section 7.3)."""
from __future__ import annotations


import numpy as np

MIN_CURRENT = 200
MIN_REFERENCE = 1000
EPS = 1e-4


def make_reference(values, n_interior: int = 10) -> dict:
    """Quantile interior edges (deduplicated) and reference proportions; outer bins are open."""
    v = np.asarray(values, dtype=np.float64)
    qs = np.quantile(v, [k / (n_interior + 1) for k in range(1, n_interior + 1)])
    edges = sorted({float(e) for e in qs})
    return {"edges": edges, "proportions": _props(v, edges)}


def _props(v: np.ndarray, edges: list) -> list:
    idx = np.searchsorted(np.asarray(edges), v, side="left")  # bin i = (e[i-1], e[i]]
    counts = np.bincount(idx, minlength=len(edges) + 1)
    return [float(c) / len(v) for c in counts]


def psi(ref: dict, current) -> float:
    cur = _props(np.asarray(current, dtype=np.float64), ref["edges"])
    e = np.clip(np.asarray(ref["proportions"]), EPS, None)
    a = np.clip(np.asarray(cur), EPS, None)
    e, a = e / e.sum(), a / a.sum()
    return float(np.sum((a - e) * np.log(a / e)))


def psi_state(value: float) -> str:
    return "STABLE" if value < 0.10 else ("MODERATE_SHIFT" if value <= 0.25 else "SIGNIFICANT_SHIFT")


def drift(reference: dict | None, current: dict) -> dict:
    """reference = metadata.referenceDistribution; current = {name: values}. Never reports a number as 0 when
    data is insufficient: state INSUFFICIENT_DATA with psi None."""
    n_cur = min((len(v) for v in current.values()), default=0)
    if not reference or reference.get("n", 0) < MIN_REFERENCE or n_cur < MIN_CURRENT:
        return {"state": "INSUFFICIENT_DATA", "psi": None, "metrics": {}, "nCurrent": n_cur}
    out = {}
    for name, vals in current.items():
        ref = reference["score"] if name == "score" else reference["features"].get(name)
        if ref is None:
            continue
        p = psi(ref, vals)
        out[name] = {"psi": p, "state": psi_state(p)}
    worst = max(out.values(), key=lambda m: m["psi"]) if out else None
    return {"state": worst["state"] if worst else "INSUFFICIENT_DATA", "psi": worst["psi"] if worst else None,
            "metrics": out, "nCurrent": n_cur}


def build_reference_distribution(scores, features: dict, split: str = "validation") -> dict:
    return {"n": int(len(scores)), "split": split, "score": make_reference(scores),
            "features": {k: make_reference(v) for k, v in features.items()}}


__all__ = ["make_reference", "psi", "psi_state", "drift", "build_reference_distribution"]
