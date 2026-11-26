"""Evidence bundle (evidence-v1): validation/parsing, canonical hash, reference selector and fast stream selector.

The reference selector (`select_bundle`) implements 08 sections 3.2/3.4 literally; `BundleStream` is the
vectorised equivalent used by training. A test binds both (08 3.6).
"""
from __future__ import annotations

import hashlib
import json
import re
from dataclasses import dataclass
from datetime import date, datetime, timezone
from typing import Any

import numpy as np

from .schema import C, EVIDENCE_SCHEMA_VERSION, FEATURE_SCHEMA_VERSION

DAY = 86400
_AMT = re.compile(r"^\d{1,12}(\.\d{1,4})?$")
_DATE = re.compile(r"^\d{4}-\d{2}-\d{2}$")
_TS = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$")
_CUR = re.compile(r"^[A-Z]{3}$")


class BundleError(ValueError):
    """Schema or invariant violation (-> 422 INVALID_BUNDLE)."""


def ts_epoch(s: str) -> int:
    if not isinstance(s, str) or not _TS.match(s):
        raise BundleError(f"bad timestamp {s!r}")
    try:
        return int(datetime.strptime(s, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=timezone.utc).timestamp())
    except ValueError as e:
        raise BundleError(str(e)) from None


def date_ord(s: str) -> int:
    if not isinstance(s, str) or not _DATE.match(s):
        raise BundleError(f"bad date {s!r}")
    try:
        return date.fromisoformat(s).toordinal()
    except ValueError as e:
        raise BundleError(str(e)) from None


def amount(s: str) -> float:
    if not isinstance(s, str) or not _AMT.match(s):
        raise BundleError(f"bad amount {s!r}")
    v = float(s)
    if not v > 0:
        raise BundleError("amount must be positive")
    return v


def canonical_json(obj: Any) -> bytes:
    return json.dumps(obj, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode("utf-8")


def evidence_hash(bundle: dict) -> str:
    return hashlib.sha256(canonical_json(bundle)).hexdigest()


@dataclass(frozen=True)
class ParsedBundle:
    as_of: int
    td: int  # transaction date ordinal
    category: str
    merchant: str
    amount: float
    currency: str
    country: str
    emp_td: np.ndarray
    emp_cat: tuple
    emp_merchant: tuple
    emp_amount: np.ndarray
    emp_currency: tuple
    peers: np.ndarray
    merchant_count: int
    total_count: int


def _need(d: dict, key: str, typ=dict):
    v = d.get(key) if isinstance(d, dict) else None
    if not isinstance(v, typ):
        raise BundleError(f"missing or invalid {key}")
    return v


def parse_bundle(b: dict) -> ParsedBundle:
    """Validate (incl. 08 3.4 service-side invariants) and convert an evidence-v1 `bundle` object."""
    if not isinstance(b, dict):
        raise BundleError("bundle must be an object")
    if b.get("schema") != EVIDENCE_SCHEMA_VERSION or b.get("featureSchema") != FEATURE_SCHEMA_VERSION:
        raise BundleError("unsupported bundle schema / featureSchema")
    as_of = ts_epoch(b.get("asOf"))
    e = _need(b, "expense")
    td = date_ord(e.get("transactionDate"))
    cat, cur = e.get("category"), e.get("currency")
    merch = e.get("merchantNormalized")
    if not isinstance(cat, str) or not cat or not isinstance(merch, str) or not isinstance(e.get("country"), str):
        raise BundleError("invalid expense fields")
    if not isinstance(cur, str) or not _CUR.match(cur):
        raise BundleError("invalid currency")
    x = amount(e.get("amount"))
    eh = _need(b, "employeeHistory")
    rows = _need(eh, "rows", list)
    if len(rows) > C.EMP_CAP:
        raise BundleError("employeeHistory cap exceeded")
    r_td, r_cat, r_m, r_a, r_c = [], [], [], [], []
    for r in rows:
        if not isinstance(r, dict):
            raise BundleError("invalid history row")
        if ts_epoch(r.get("submittedAt")) >= as_of:
            raise BundleError("history row submitted at/after asOf")
        t = date_ord(r.get("transactionDate"))
        if t > td:
            raise BundleError("history row dated after expense transactionDate")
        hc = r.get("currency")
        if not isinstance(hc, str) or not _CUR.match(hc):
            raise BundleError("invalid history currency")
        if not isinstance(r.get("category"), str) or not isinstance(r.get("merchantNormalized"), str):
            raise BundleError("invalid history row")
        r_td.append(t)
        r_cat.append(r["category"])
        r_m.append(r["merchantNormalized"])
        r_a.append(amount(r.get("amount")))
        r_c.append(hc)
    ps = _need(b, "peerSample")
    if ps.get("category") != cat or ps.get("currency") != cur:
        raise BundleError("peerSample category/currency differ from expense")
    pam = _need(ps, "amounts", list)
    if len(pam) > C.PEER_CAP:
        raise BundleError("peerSample cap exceeded")
    peers = np.fromiter((amount(a) for a in pam), dtype=np.float64, count=len(pam))
    ms = _need(b, "tenantMerchantStats")
    mc, tc = ms.get("merchantCount"), ms.get("totalCount")
    if not (isinstance(mc, int) and isinstance(tc, int) and not isinstance(mc, bool) and not isinstance(tc, bool)
            and 0 <= mc <= tc):
        raise BundleError("invalid tenantMerchantStats")
    return ParsedBundle(as_of, td, cat, merch, x, cur, str(e["country"]), np.array(r_td, dtype=np.int64),
                        tuple(r_cat), tuple(r_m), np.array(r_a, dtype=np.float64), tuple(r_c), peers, mc, tc)


# ---------------------------------------------------------------- selection (training side)

def _bundle(rec: dict, emp: list, peers: list, emp_trunc: bool, peer_trunc: bool, mc: int, tc: int) -> dict:
    return {
        "schema": EVIDENCE_SCHEMA_VERSION, "featureSchema": FEATURE_SCHEMA_VERSION, "asOf": rec["submitted_at"],
        "expense": {"transactionDate": rec["transaction_date"], "category": rec["category"],
                    "merchantNormalized": rec["merchant_normalized"], "amount": rec["amount"],
                    "currency": rec["currency"], "country": rec["country"]},
        "employeeHistory": {"windowDays": C.EMP_WINDOW_DAYS, "cap": C.EMP_CAP, "truncated": emp_trunc, "rows": emp},
        "peerSample": {"category": rec["category"], "currency": rec["currency"], "windowDays": C.PEER_WINDOW_DAYS,
                       "cap": C.PEER_CAP, "truncated": peer_trunc, "amounts": peers},
        "tenantMerchantStats": {"windowDays": C.TENANT_MERCHANT_WINDOW_DAYS, "merchantCount": mc, "totalCount": tc},
    }


def _hist_row(h: dict) -> dict:
    return {"transactionDate": h["transaction_date"], "submittedAt": h["submitted_at"], "category": h["category"],
            "merchantNormalized": h["merchant_normalized"], "amount": h["amount"], "currency": h["currency"]}


def select_bundle(records: list, idx: int) -> dict:
    """Reference selector: literal O(n) implementation of H(r) (08 3.2). `records` carry string fields
    (record_id, tenant_id, employee_id, category, merchant_normalized, amount, currency, country,
    transaction_date, submitted_at). One revision per expense, so `expense_id` == `record_id`."""
    r = records[idx]
    as_of, td = ts_epoch(r["submitted_at"]), date_ord(r["transaction_date"])
    hist = [h for h in records
            if h["tenant_id"] == r["tenant_id"] and h["record_id"] != r["record_id"]
            and ts_epoch(h["submitted_at"]) < as_of and date_ord(h["transaction_date"]) <= td]
    hist.sort(key=lambda h: (h["submitted_at"], h["record_id"]))

    def window(rows, days):
        return [h for h in rows if ts_epoch(h["submitted_at"]) >= as_of - days * DAY]

    emp = window([h for h in hist if h["employee_id"] == r["employee_id"]], C.EMP_WINDOW_DAYS)
    peers = window([h for h in hist if h["category"] == r["category"] and h["currency"] == r["currency"]],
                   C.PEER_WINDOW_DAYS)
    ten = window(hist, C.TENANT_MERCHANT_WINDOW_DAYS)
    return _bundle(r, [_hist_row(h) for h in emp[-C.EMP_CAP:]], [h["amount"] for h in peers[-C.PEER_CAP:]],
                   len(emp) > C.EMP_CAP, len(peers) > C.PEER_CAP,
                   sum(1 for h in ten if h["merchant_normalized"] == r["merchant_normalized"]), len(ten))


class BundleStream:
    """Vectorised selector over a dataset sorted by (submitted_at, record_id); equals `select_bundle`."""

    def __init__(self, records: list):
        self.records = records
        n = len(records)
        order = sorted(range(n), key=lambda i: (records[i]["submitted_at"], records[i]["record_id"]))
        if order != list(range(n)):
            raise ValueError("records must be sorted by (submitted_at, record_id)")
        self.sub = np.array([ts_epoch(r["submitted_at"]) for r in records], dtype=np.int64)
        self.td = np.array([date_ord(r["transaction_date"]) for r in records], dtype=np.int64)
        mids: dict = {}
        self.mid = np.array([mids.setdefault(r["merchant_normalized"], len(mids)) for r in records], dtype=np.int64)
        groups: dict = {}
        for i, r in enumerate(records):
            for key in (("e", r["tenant_id"], r["employee_id"]), ("p", r["tenant_id"], r["category"], r["currency"]),
                        ("t", r["tenant_id"])):
                groups.setdefault(key, []).append(i)
        self._groups = {k: np.array(v, dtype=np.int64) for k, v in groups.items()}

    def _sel(self, key: tuple, i: int, days: int) -> np.ndarray:
        g = self._groups[key]
        s = self.sub[g]
        as_of = self.sub[i]
        lo = np.searchsorted(s, as_of - days * DAY, "left")
        hi = np.searchsorted(s, as_of, "left")  # strict: rows submitted at asOf (incl. itself) excluded
        g = g[lo:hi]
        return g[self.td[g] <= self.td[i]]

    def bundle(self, i: int) -> dict:
        r = self.records[i]
        emp = self._sel(("e", r["tenant_id"], r["employee_id"]), i, C.EMP_WINDOW_DAYS)
        peers = self._sel(("p", r["tenant_id"], r["category"], r["currency"]), i, C.PEER_WINDOW_DAYS)
        ten = self._sel(("t", r["tenant_id"]), i, C.TENANT_MERCHANT_WINDOW_DAYS)
        recs = self.records
        return _bundle(r, [_hist_row(recs[j]) for j in emp[-C.EMP_CAP:]],
                       [recs[j]["amount"] for j in peers[-C.PEER_CAP:]],
                       len(emp) > C.EMP_CAP, len(peers) > C.PEER_CAP,
                       int((self.mid[ten] == self.mid[i]).sum()), len(ten))
