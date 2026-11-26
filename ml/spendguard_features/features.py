"""fs-v1 feature computation: parsed evidence bundle -> ordered feature vector (08 section 3.3).

Pure, no I/O/clock/randomness. Used identically by training and the inference service.
"""
from __future__ import annotations

import math
from dataclasses import dataclass, field

import numpy as np

from .bundle import ParsedBundle, parse_bundle
from .schema import C, CATEGORIES, FEATURE_NAMES


class InsufficientHistory(Exception):
    """n_P < MIN_PEER: the record cannot be scored (-> 422 INSUFFICIENT_HISTORY)."""

    def __init__(self, n_peers: int):
        super().__init__(f"{n_peers} peers < MIN_PEER={C.MIN_PEER}")
        self.n_peers = n_peers


@dataclass
class FeatureResult:
    values: dict           # name -> float, in FEATURE_NAMES order
    qualifiers: list
    details: dict = field(default_factory=dict)  # direct observations used by explanation signals

    def vector(self) -> np.ndarray:
        return np.array([self.values[n] for n in FEATURE_NAMES], dtype=np.float64)


def compute_features(p: ParsedBundle, categories=CATEGORIES) -> FeatureResult:
    n_p = len(p.peers)
    if n_p < C.MIN_PEER:
        raise InsufficientHistory(n_p)
    x, td = p.amount, p.td
    lp = np.log(p.peers)
    med = float(np.median(lp))
    mad = float(np.median(np.abs(lp - med)))
    z = (math.log(x) - med) / max(1.4826 * mad, C.MAD_FLOOR)
    z = float(min(max(z, -C.Z_CLIP), C.Z_CLIP))
    pct = (float((p.peers <= x).sum()) + 0.5 * float((p.peers == x).sum())) / n_p

    n_e = len(p.emp_td)
    cat_mask = np.fromiter((c == p.category and cu == p.currency for c, cu in zip(p.emp_cat, p.emp_currency)),
                           dtype=bool, count=n_e)
    n_ec = int(cat_mask.sum())
    ec_median = float(np.median(p.emp_amount[cat_mask])) if n_ec else None
    ratio = float(min(max(x / ec_median, 0.01), 100.0)) if n_ec >= C.SUFF_EMP_CAT else 1.0
    age = td - p.emp_td  # days, >= 0 by invariant
    cnt = {d: int(((age >= 0) & (age < d)).sum()) for d in (3, 7, 30)}
    days_since = float(min(90, int(age.min()))) if n_e else 90.0
    m_arr = np.fromiter((m == p.merchant for m in p.emp_merchant), dtype=bool, count=n_e)
    emp_m = int(m_arr.sum())
    rarity = -math.log((p.merchant_count + 1) / (p.total_count + 2))
    same = (p.emp_amount == x) & np.fromiter((cu == p.currency for cu in p.emp_currency), dtype=bool, count=n_e) & (age <= 30)
    dow = date_dow(td)

    v = {
        "log_amount": math.log(x), "amount_robust_z_peer": z, "amount_peer_percentile": pct,
        "peer_n_log": math.log(1 + n_p), "emp_cat_amount_ratio": ratio,
        "emp_cnt_3d": float(cnt[3]), "emp_cnt_7d": float(cnt[7]), "emp_cnt_30d": float(cnt[30]),
        "days_since_last_emp_record": days_since,
        "merchant_new_for_employee": 1.0 if emp_m == 0 else 0.0, "emp_merchant_count": float(emp_m),
        "merchant_tenant_log_rarity": rarity,
        "same_amount_repeat_30d": float(same.sum()), "same_amount_merchant_repeat_30d": float((same & m_arr).sum()),
        "day_of_week": float(dow), "is_weekend": 1.0 if dow >= 5 else 0.0,
    }
    for c in CATEGORIES:  # one-hot over the *model's* category list order is fixed to CATEGORIES in fs-v1
        v[f"cat_{c}"] = 1.0 if (p.category == c and c in categories) else 0.0
    unseen = p.category not in categories
    v["cat_UNSEEN"] = 1.0 if unseen else 0.0
    v["peer_sufficient"] = 1.0 if n_p >= C.SUFF_PEER else 0.0
    v["emp_history_sufficient"] = 1.0 if n_e >= C.SUFF_EMP else 0.0
    v["emp_cat_sufficient"] = 1.0 if n_ec >= C.SUFF_EMP_CAT else 0.0
    v["tenant_stats_sufficient"] = 1.0 if p.total_count >= C.SUFF_TENANT_STATS else 0.0
    values = {n: float(v[n]) for n in FEATURE_NAMES}

    q = []
    if not v["peer_sufficient"]:
        q.append("LOW_PEER_HISTORY")
    if not v["emp_history_sufficient"]:
        q.append("LOW_EMPLOYEE_HISTORY")
    if not v["emp_cat_sufficient"]:
        q.append("LOW_EMPLOYEE_CATEGORY_HISTORY")
    if not v["tenant_stats_sufficient"]:
        q.append("LOW_TENANT_MERCHANT_STATS")
    if unseen:
        q.append("UNSEEN_CATEGORY")
    details = {
        "amount": x, "peerMedian": float(np.median(p.peers)), "peerCount": n_p, "peerPercentile": pct,
        "employeeCategoryMedian": ec_median, "employeeCategoryCount": n_ec,
        "merchantCount": p.merchant_count, "totalCount": p.total_count,
        "nEmployeeHistory": n_e,
    }
    return FeatureResult(values, q, details)


def date_dow(ordinal: int) -> int:
    return (ordinal + 6) % 7  # date.toordinal(): 1 = Monday 0001-01-01 -> isoweekday()-1 == (ord+6)%7


def features_from_bundle(bundle: dict, categories=CATEGORIES) -> FeatureResult:
    return compute_features(parse_bundle(bundle), categories)
