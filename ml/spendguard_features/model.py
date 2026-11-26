"""ScoringModel: wraps a model.joblib payload; the single scoring path for training and serving (08 5.1/5.6)."""
from __future__ import annotations

import numpy as np

from .features import FeatureResult
from .schema import FEATURE_GROUPS, FEATURE_NAMES

KINDS = ("zbase", "iforest", "hgb")
SEMANTICS = {"zbase": "NORMALIZED_RANK", "iforest": "NORMALIZED_RANK", "hgb": "CLASSIFIER_SCORE_UNCALIBRATED"}
_Z = FEATURE_NAMES.index("amount_robust_z_peer")
_Q = np.linspace(0.0, 1.0, 1001)

GROUP_TEXT = {
    "AMOUNT_VS_PEERS": "Amount is unusual relative to this tenant's historical {category} expenses in {currency}.",
    "EMPLOYEE_AMOUNT_HISTORY": "Amount is unusual relative to this employee's own history in this category.",
    "ACTIVITY_FREQUENCY": "The employee's recent submission frequency is unusual.",
    "MERCHANT_NOVELTY": "The merchant is new or rare for this employee/tenant.",
    "REPEATED_AMOUNT": "An identical amount was recently submitted by this employee.",
    "TIMING": "The transaction timing pattern is unusual.",
    "CATEGORY": "The category profile is unusual for this pattern.",
}


class ScoringModel:
    def __init__(self, payload: dict):
        self.kind = payload["kind"]
        if self.kind not in KINDS:
            raise ValueError(f"unknown model kind {self.kind!r}")
        self.estimator = payload.get("estimator")
        self.normalizer = payload.get("normalizer")
        self.constants = payload.get("constants", {})
        self.medians = np.array(payload["featureMedians"], dtype=np.float64) if payload.get("featureMedians") is not None else None
        self.categories = tuple(payload.get("categories", ()))
        self.semantics = SEMANTICS[self.kind]

    def score_matrix(self, X: np.ndarray) -> np.ndarray:
        X = np.atleast_2d(np.asarray(X, dtype=np.float64))
        if self.kind == "zbase":
            return np.minimum(np.abs(X[:, _Z]) / 10.0, 1.0)
        if self.kind == "iforest":
            raw = -self.estimator.score_samples(X)
            return np.interp(raw, self.normalizer["quantiles"], _Q)
        return self.estimator.predict_proba(X)[:, 1]

    def score(self, vec: np.ndarray) -> float:
        return float(self.score_matrix(vec)[0])

    def signals(self, res: FeatureResult, vec: np.ndarray, score: float, expense: dict) -> list:
        """Group-ablation contributions (deterministic) with separate observations and inference text."""
        if self.kind == "zbase":
            contrib = {"AMOUNT_VS_PEERS": score}
        else:
            contrib = {}
            for g, names in FEATURE_GROUPS.items():
                v2 = vec.copy()
                for n in names:
                    i = FEATURE_NAMES.index(n)
                    v2[i] = self.medians[i]
                contrib[g] = score - self.score(v2)
        top = sorted(((c, g) for g, c in contrib.items() if c > 0.02), key=lambda t: (-t[0], t[1]))[:3]
        return [{"group": g, "contribution": round(c, 6), "direction": "RAISES_RISK",
                 "observations": self._obs(g, res, expense),
                 "inference": GROUP_TEXT[g].format(category=expense["category"], currency=expense["currency"])}
                for c, g in top]

    @staticmethod
    def _obs(g: str, res: FeatureResult, e: dict) -> dict:
        v, d = res.values, res.details
        f = lambda x: None if x is None else f"{x:.2f}"  # noqa: E731
        if g == "AMOUNT_VS_PEERS":
            return {"amount": e["amount"], "currency": e["currency"], "peerMedian": f(d["peerMedian"]),
                    "peerCount": d["peerCount"], "peerPercentile": round(d["peerPercentile"], 4)}
        if g == "EMPLOYEE_AMOUNT_HISTORY":
            return {"amount": e["amount"], "employeeCategoryMedian": f(d["employeeCategoryMedian"]),
                    "employeeCategoryCount": d["employeeCategoryCount"]}
        if g == "ACTIVITY_FREQUENCY":
            return {"count3d": int(v["emp_cnt_3d"]), "count7d": int(v["emp_cnt_7d"]), "count30d": int(v["emp_cnt_30d"]),
                    "daysSinceLastRecord": int(v["days_since_last_emp_record"])}
        if g == "MERCHANT_NOVELTY":
            share = (d["merchantCount"] / d["totalCount"]) if d["totalCount"] else None
            return {"merchantNewForEmployee": bool(v["merchant_new_for_employee"]),
                    "employeeMerchantCount": int(v["emp_merchant_count"]),
                    "tenantMerchantShare": None if share is None else round(share, 6)}
        if g == "REPEATED_AMOUNT":
            return {"sameAmountRepeat30d": int(v["same_amount_repeat_30d"]),
                    "sameAmountMerchantRepeat30d": int(v["same_amount_merchant_repeat_30d"])}
        if g == "TIMING":
            return {"dayOfWeek": int(v["day_of_week"]), "isWeekend": bool(v["is_weekend"])}
        return {"category": e["category"], "unseenCategory": bool(v["cat_UNSEEN"])}
