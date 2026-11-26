"""Synthetic expense dataset generator (08 section 2). Deterministic for a given generator version, params and seed.

    python -m datagen.generate --seed 42 --out ml/data/generated/<version>

All randomness comes from one SeedSequence(seed) spawned into named child streams. Labels mean "simulated
anomaly", never fraud. The dataset is SYNTHETIC.
"""
from __future__ import annotations

import argparse
import bisect
import csv
import hashlib
import json
import sys
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
from statistics import NormalDist
from zoneinfo import ZoneInfo

import numpy as np

GENERATOR_VERSION = "sg-synth-1"
PERIOD_START = date(2024, 11, 1)
N_DAYS = 730  # 2024-11-01 .. 2026-10-31
BURN_IN_DAYS = 45
STREAMS = ("tenants", "employees", "merchants", "normal", "anomaly_extreme", "anomaly_burst",
           "anomaly_rare_merchant", "anomaly_repeat", "ids")  # append only: never reorder
CATEGORIES = ("HOTEL", "MEALS", "AIRFARE", "GROUND_TRANSPORT", "OFFICE_SUPPLIES", "OTHER")
CAT_SHARE = (0.12, 0.38, 0.07, 0.25, 0.14, 0.04)
CAT_MEDIAN = {"HOTEL": 210, "MEALS": 38, "AIRFARE": 520, "GROUND_TRANSPORT": 32, "OFFICE_SUPPLIES": 55, "OTHER": 70}
CAT_SIGMA = {"HOTEL": 0.45, "MEALS": 0.55, "AIRFARE": 0.55, "GROUND_TRANSPORT": 0.60, "OFFICE_SUPPLIES": 0.70, "OTHER": 0.90}
CAT_NOUN = {"HOTEL": "Hotel", "MEALS": "Cafe", "AIRFARE": "Air", "GROUND_TRANSPORT": "Taxi",
            "OFFICE_SUPPLIES": "Stationers", "OTHER": "Services"}
ADJ = ("Aurora", "Birch", "Cedar", "Delta", "Ember", "Fjord", "Granite", "Harbor", "Iris", "Juniper", "Kestrel",
       "Lumen", "Maple", "Nimbus", "Onyx", "Pine", "Quartz", "Raven", "Summit", "Tundra", "Umber", "Vista",
       "Willow", "Zephyr", "Atlas", "Beacon", "Coral", "Dune", "Elm", "Flint")
GRADES = ("STAFF", "MANAGER", "EXECUTIVE")
GRADE_P = (0.70, 0.22, 0.08)
GRADE_MULT = {"STAFF": 1.00, "MANAGER": 1.15, "EXECUTIVE": 1.35}
TENANTS = (
    dict(slug="maple-corp", name="Maple Corp", currency="CAD", tz="America/Toronto", country="CA", employees=120, units=6, weight=0.35, scale=1.00),
    dict(slug="nordlicht-gmbh", name="Nordlicht GmbH", currency="EUR", tz="Europe/Berlin", country="DE", employees=90, units=5, weight=0.25, scale=0.70),
    dict(slug="lakeside-llc", name="Lakeside LLC", currency="USD", tz="America/Chicago", country="US", employees=100, units=5, weight=0.25, scale=0.75),
    dict(slug="thames-partners", name="Thames Partners", currency="GBP", tz="Europe/London", country="GB", employees=60, units=4, weight=0.15, scale=0.60),
)
RATES = dict(extreme=0.016, burst=0.010, rare=0.010, repeat=0.004)
ANOMALY_TYPES = ("EXTREME_AMOUNT", "FREQUENCY_BURST", "RARE_MERCHANT", "REPEAT_SUBMISSION")
_ND = NormalDist()
EXPENSE_COLS = ["record_id", "tenant_id", "employee_id", "org_unit_id", "employee_role", "category", "merchant",
                "merchant_normalized", "amount", "currency", "country", "transaction_date", "submitted_at"]
LABEL_COLS = ["record_id", "is_anomaly", "anomaly_type"]


def _fmt_amount(cents: int) -> str:
    return f"{cents // 100}.{cents % 100:02d}"


def _day_probs() -> dict:
    """Per-category probability over the 730 transaction days (weekday weights, HOTEL/AIRFARE seasonality)."""
    wd = (1.0, 1.0, 1.0, 1.0, 1.0, 0.25, 0.15)
    out = {}
    for cat in CATEGORIES:
        w = np.empty(N_DAYS)
        for i in range(N_DAYS):
            d = PERIOD_START + timedelta(days=i)
            s = 1.4 if cat in ("HOTEL", "AIRFARE") and d.month in (3, 4, 5, 6, 9, 10) else 1.0
            w[i] = wd[d.weekday()] * s
        out[cat] = w
    return out


class World:
    def __init__(self, seed: int, rows: int):
        ss = np.random.SeedSequence(seed)
        self.rng = {n: np.random.Generator(np.random.PCG64(c)) for n, c in zip(STREAMS, ss.spawn(len(STREAMS)))}
        self.rows = rows
        self.used_ids: set = set()
        self.employees: list = []     # dicts
        self.by_tenant: dict = {}
        self._build_employees()
        self._build_merchants()
        dp = _day_probs()
        self.day_cdf = {c: np.cumsum(w / w.sum()) for c, w in dp.items()}
        self.day_cdf_post = {}
        for c, w in dp.items():
            w2 = w.copy()
            w2[:BURN_IN_DAYS] = 0
            self.day_cdf_post[c] = np.cumsum(w2 / w2.sum())

    # ------------------------------------------------------------ world
    def _hex(self, stream: str, nbytes: int) -> str:
        while True:
            h = self.rng[stream].bytes(nbytes).hex()
            if h not in self.used_ids:
                self.used_ids.add(h)
                return h

    def _build_employees(self):
        r = self.rng["employees"]
        for t in TENANTS:
            lst = []
            for k in range(t["employees"]):
                grade = GRADES[int(r.choice(3, p=GRADE_P))]
                lst.append(dict(
                    id="E-" + self._hex("employees", 4), tenant=t["slug"], idx=k + 1,
                    unit=f"OU-{t['slug']}-{int(r.integers(1, t['units'] + 1))}", grade=grade,
                    factor=float(np.exp(r.normal(0, 0.15))), activity=float(r.gamma(4.0, 1.0)),
                    fav={}, recurring=None, used=set()))
            self.employees += lst
            self.by_tenant[t["slug"]] = lst
        self.cum_act = {s: np.cumsum([e["activity"] for e in l]) / sum(e["activity"] for e in l)
                        for s, l in self.by_tenant.items()}

    def _build_merchants(self):
        r = self.rng["merchants"]
        zipf = 1.0 / np.arange(1, 26) ** 1.1
        self.head_p = 0.97 * zipf / zipf.sum()
        self.head_p_n = self.head_p / self.head_p.sum()
        self.pool = {}  # (tenant, cat) -> (head names, tail names)
        for t in TENANTS:
            for c in CATEGORIES:
                names = []
                seen = set()
                while len(names) < 175:
                    nm = f"{ADJ[int(r.integers(len(ADJ)))]} {CAT_NOUN[c]} {int(r.integers(1, 1000)):02d}"
                    if nm not in seen:
                        seen.add(nm)
                        names.append(nm)
                self.pool[(t["slug"], c)] = (names[:25], names[25:])
        for e in self.employees:
            for c in CATEGORIES:
                k = int(r.integers(3, 7))
                e["fav"][c] = [int(i) for i in r.choice(25, size=k, replace=False, p=self.head_p_n)]

    # ------------------------------------------------------------ sampling
    def pick_employee(self, r, tenant: str) -> dict:
        i = int(np.searchsorted(self.cum_act[tenant], r.random()))
        return self.by_tenant[tenant][min(i, len(self.by_tenant[tenant]) - 1)]

    def merchant(self, r, e: dict, cat: str) -> str:
        head, tail = self.pool[(e["tenant"], cat)]
        u = r.random()
        if u < 0.025:
            return tail[int(r.integers(len(tail)))]
        if u < 0.075:  # ordinary novelty: popular but not a favourite
            p = self.head_p_n.copy()
            p[e["fav"][cat]] = 0
            return head[int(r.choice(25, p=p / p.sum()))]
        fav = e["fav"][cat]
        p = self.head_p_n[fav]
        return head[fav[int(r.choice(len(fav), p=p / p.sum()))]]

    def params(self, e: dict, cat: str):
        t = self.tenant_of(e)
        return CAT_MEDIAN[cat] * t["scale"] * GRADE_MULT[e["grade"]], CAT_SIGMA[cat]

    @staticmethod
    def tenant_of(e):
        return next(t for t in TENANTS if t["slug"] == e["tenant"])

    def cents(self, r, cat: str, base: float) -> int:
        c = int(round(base * 100))
        if (cat == "MEALS" and r.random() < 0.12) or (cat == "GROUND_TRANSPORT" and r.random() < 0.20):
            c = int(round(base)) * 100
        return max(c, 100)

    def normal_amount(self, r, e: dict, cat: str) -> int:
        med, sig = self.params(e, cat)
        return self.cents(r, cat, med * e["factor"] * float(np.exp(sig * r.normal())))

    def when(self, r, e: dict, day: int):
        """(transaction_date, submitted_at UTC string); lag ~ LogNormal(0.2, 0.9) capped at 30 days."""
        td = PERIOD_START + timedelta(days=int(day))
        lag = min(int(np.exp(r.normal(0.2, 0.9))), 30)
        local = datetime(td.year, td.month, td.day, 8) + timedelta(days=lag, seconds=int(r.integers(0, 12 * 3600 + 1)))
        utc = local.replace(tzinfo=ZoneInfo(self.tenant_of(e)["tz"])).astimezone(timezone.utc)
        return td, utc

    def row(self, e: dict, cat: str, merchant: str, cents: int, td: date, sub: datetime) -> dict:
        t = self.tenant_of(e)
        return dict(tenant=e["tenant"], emp=e, cat=cat, merchant=merchant, cents=cents, currency=t["currency"],
                    country=t["country"], td=td, sub=sub, label="NONE", burst=None, copy_of=None)


def _draw_day(r, cdf) -> int:
    return min(int(np.searchsorted(cdf, r.random())), N_DAYS - 1)


def build(seed: int, rows: int) -> list:
    w = World(seed, rows)
    n_ext, n_rare, n_rep = (round(RATES[k] * rows) for k in ("extreme", "rare", "repeat"))
    n_burst_lab = round(RATES["burst"] * rows)
    rn, ra = w.rng["normal"], w.rng["anomaly_burst"]
    tenants_r = w.rng["tenants"]

    # --- bursts first: they fix how many "ordinary-looking" rows they add to the total
    bursts, lab = [], 0
    while lab < n_burst_lab:
        tenant = TENANTS[int(tenants_r.choice(4, p=[t["weight"] for t in TENANTS]))]["slug"]
        e = w.pick_employee(ra, tenant)
        k, nd = int(ra.integers(4, 9)), int(ra.integers(1, 4))
        d0 = _draw_day(ra, w.day_cdf_post["MEALS"])
        recs = []
        for _ in range(k):
            cat = CATEGORIES[int(ra.choice(6, p=CAT_SHARE))]
            td, sub = w.when(ra, e, min(d0 + int(ra.integers(0, nd)), N_DAYS - 1))
            recs.append(w.row(e, cat, w.merchant(ra, e, cat), w.normal_amount(ra, e, cat), td, sub))
        recs.sort(key=lambda x: x["sub"])
        for i, x in enumerate(recs):
            x["burst"] = f"B{len(bursts)}"
            if i >= 2:
                x["label"] = "FREQUENCY_BURST"
        bursts.append(recs)
        lab += k - 2
    burst_rows = [x for b in bursts for x in b]

    # --- normal rows
    n_normal = rows - n_ext - n_rare - n_rep - len(burst_rows)
    normal = []
    quotas = [round(n_normal * t["weight"]) for t in TENANTS]
    quotas[-1] = n_normal - sum(quotas[:-1])
    trip = ("HOTEL", "MEALS", "GROUND_TRANSPORT", "MEALS", "MEALS", "GROUND_TRANSPORT")
    for t, quota in zip(TENANTS, quotas):
        made = 0
        while made < quota:
            e = w.pick_employee(rn, t["slug"])
            u = rn.random()
            if u < 0.03:  # legitimate trip cluster
                size, nd = int(rn.integers(2, 7)), int(rn.integers(2, 5))
                d0 = _draw_day(rn, w.day_cdf["HOTEL"])
                for j in range(min(size, quota - made)):
                    cat = trip[j]
                    td, sub = w.when(rn, e, min(d0 + int(rn.integers(0, nd)), N_DAYS - 1))
                    m = w.merchant(rn, e, cat)
                    e["used"].add(m)
                    normal.append(w.row(e, cat, m, w.normal_amount(rn, e, cat), td, sub))
                    made += 1
                continue
            if u < 0.042:  # recurring identical spend (same merchant + amount, different dates)
                cat = "GROUND_TRANSPORT"
                if e["recurring"] is None:
                    e["recurring"] = (w.merchant(rn, e, cat), w.normal_amount(rn, e, cat))
                m, c = e["recurring"]
            else:
                cat = CATEGORIES[int(rn.choice(6, p=CAT_SHARE))]
                m, c = w.merchant(rn, e, cat), w.normal_amount(rn, e, cat)
            e["used"].add(m)
            td, sub = w.when(rn, e, _draw_day(rn, w.day_cdf[cat]))
            normal.append(w.row(e, cat, m, c, td, sub))
            made += 1

    # --- EXTREME_AMOUNT
    r = w.rng["anomaly_extreme"]
    extreme = []
    for _ in range(n_ext):
        tenant = TENANTS[int(r.choice(4, p=[t["weight"] for t in TENANTS]))]["slug"]
        e = w.pick_employee(r, tenant)
        cat = CATEGORIES[int(r.choice(6, p=CAT_SHARE))]
        med, sig = w.params(e, cat)
        q = med * float(np.exp(sig * _ND.inv_cdf(float(r.uniform(0.990, 0.9995)))))
        td, sub = w.when(r, e, _draw_day(r, w.day_cdf_post[cat]))
        x = w.row(e, cat, w.merchant(r, e, cat), w.cents(r, cat, q * float(r.uniform(1.0, 1.5))), td, sub)
        x["label"] = "EXTREME_AMOUNT"
        extreme.append(x)

    # --- RARE_MERCHANT
    r = w.rng["anomaly_rare_merchant"]
    rare = []
    for _ in range(n_rare):
        tenant = TENANTS[int(r.choice(4, p=[t["weight"] for t in TENANTS]))]["slug"]
        e = w.pick_employee(r, tenant)
        cat = CATEGORIES[int(r.choice(6, p=CAT_SHARE))]
        tail = [m for m in w.pool[(tenant, cat)][1] if m not in e["used"]]
        m = tail[int(r.integers(len(tail)))]
        e["used"].add(m)
        med, sig = w.params(e, cat)
        q = med * e["factor"] * float(np.exp(sig * _ND.inv_cdf(float(r.uniform(0.75, 0.97)))))
        td, sub = w.when(r, e, _draw_day(r, w.day_cdf_post[cat]))
        x = w.row(e, cat, m, w.cents(r, cat, q), td, sub)
        x["label"] = "RARE_MERCHANT"
        rare.append(x)

    # --- REPEAT_SUBMISSION (copy is labelled, original is not)
    r = w.rng["anomaly_repeat"]
    cutoff = datetime.combine(PERIOD_START + timedelta(days=BURN_IN_DAYS), datetime.min.time(), timezone.utc)
    originals = [x for x in normal if x["sub"] >= cutoff]
    repeat = []
    for _ in range(n_rep):
        o = originals[int(r.integers(len(originals)))]
        shift = 0 if r.random() < 0.70 else int(r.choice((-1, 1)))
        c = dict(o)
        c.update(td=o["td"] + timedelta(days=shift), sub=o["sub"] + timedelta(seconds=int(r.integers(3600, 10 * 86400 + 1))),
                 label="REPEAT_SUBMISSION", copy_of=o)
        repeat.append(c)

    allrows = normal + burst_rows + extreme + rare + repeat
    for x in allrows:  # ids assigned after all content is fixed -> unrelated to labels/order
        x["id"] = w._hex("ids", 16)
    allrows.sort(key=lambda x: (x["sub"], x["id"]))
    return allrows, w


def _ts(d: datetime) -> str:
    return d.strftime("%Y-%m-%dT%H:%M:%SZ")


def _write_csv(path: Path, cols: list, rows: list):
    with open(path, "w", newline="", encoding="utf-8") as f:
        wr = csv.writer(f, lineterminator="\n")
        wr.writerow(cols)
        wr.writerows(rows)


def _sha(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def segments(subs: list) -> tuple:
    n = len(subs)
    return subs[int(0.70 * n)], subs[int(0.85 * n)]


def generate(seed: int, out: Path, rows: int = 24000, seed_expenses: int = 2000, min_per_segment: int = 10) -> dict:
    allrows, w = build(seed, rows)
    out = Path(out)
    (out / "seed").mkdir(parents=True, exist_ok=True)
    exp_rows, lab_rows, truth = [], [], []
    for x in allrows:
        e = x["emp"]
        exp_rows.append([x["id"], x["tenant"], e["id"], e["unit"], e["grade"], x["cat"], x["merchant"],
                         x["merchant"].lower(), _fmt_amount(x["cents"]), x["currency"], x["country"],
                         x["td"].isoformat(), _ts(x["sub"])])
        lab_rows.append([x["id"], 0 if x["label"] == "NONE" else 1, x["label"]])
        truth.append([x["id"], x["burst"] or "", x["copy_of"]["id"] if x["copy_of"] else ""])

    # class balance guarantees (08 2.3)
    subs = [_ts(x["sub"]) for x in allrows]
    c1, c2 = segments(subs)
    seg = lambda s: 0 if s < c1 else (1 if s < c2 else 2)  # noqa: E731
    seg_counts = {t: [0, 0, 0] for t in ANOMALY_TYPES}
    for x, s in zip(allrows, subs):
        if x["label"] != "NONE":
            seg_counts[x["label"]][seg(s)] += 1
    prevalence = sum(1 for x in allrows if x["label"] != "NONE") / len(allrows)
    if rows >= 10000 and not 0.035 <= prevalence <= 0.045:
        raise RuntimeError(f"prevalence {prevalence:.4f} outside 3.5-4.5%")
    for t, cnt in seg_counts.items():
        if min(cnt) < min_per_segment:
            raise RuntimeError(f"{t} has {cnt} positives per train/val/test segment, need >= {min_per_segment}")

    _write_csv(out / "expenses.csv", EXPENSE_COLS, exp_rows)
    _write_csv(out / "labels.csv", LABEL_COLS, lab_rows)
    _write_csv(out / "generator_truth.csv", ["record_id", "burst_id", "copy_of_record_id"], truth)  # internal only
    _write_csv(out / "employees.csv", ["employee_id", "tenant_id", "org_unit_id", "employee_role", "member_index"],
               [[e["id"], e["tenant"], e["unit"], e["grade"], e["idx"]] for e in w.employees])
    mrows = []
    for (t, c), (head, tail) in sorted(w.pool.items()):
        mrows += [[t, c, m.lower(), "head", f"{p:.6f}"] for m, p in zip(head, w.head_p)]
        mrows += [[t, c, m.lower(), "tail", f"{0.03 / len(tail):.6f}"] for m in tail]
    _write_csv(out / "merchants.csv", ["tenant_id", "category", "merchant_normalized", "pool", "popularity"], mrows)
    (out / "tenants.json").write_text(json.dumps(
        [{k: t[k] for k in ("slug", "name", "currency", "tz", "country", "employees", "units", "weight")} for t in TENANTS],
        indent=2) + "\n", encoding="utf-8")
    _write_seed_fixture(out / "seed" / "app_seed_fixture.json", seed, allrows, w, seed_expenses)

    content = hashlib.sha256((out / "expenses.csv").read_bytes() + (out / "labels.csv").read_bytes()).hexdigest()
    counts = {}
    for x in allrows:
        k = f"{x['tenant']}|{x['currency']}|{x['label']}"
        counts[k] = counts.get(k, 0) + 1
    files = []
    for name in ("expenses.csv", "labels.csv", "generator_truth.csv", "employees.csv", "merchants.csv", "tenants.json",
                 "seed/app_seed_fixture.json"):
        p = out / name
        files.append({"name": name, "sha256": _sha(p), "rows": max(0, p.read_text(encoding="utf-8").count("\n") - 1)
                      if name.endswith(".csv") else None, "bytes": p.stat().st_size})
    manifest = {
        "datasetId": f"{GENERATOR_VERSION}-s{seed}-{content[:8]}", "generatorVersion": GENERATOR_VERSION, "seed": seed,
        "params": {"rows": rows, "seedExpenses": seed_expenses, "periodStart": PERIOD_START.isoformat(), "days": N_DAYS,
                   "burnInDays": BURN_IN_DAYS, "rates": RATES, "minPerSegment": min_per_segment,
                   "tenants": [{k: t[k] for k in ("slug", "currency", "employees", "weight", "scale")} for t in TENANTS],
                   "streams": list(STREAMS)},
        "numpyVersion": np.__version__, "files": files, "contentSha256": content,
        "contentHashDefinition": "sha256(expenses.csv bytes + labels.csv bytes); canonical CSV, LF, UTF-8",
        "rows": len(allrows), "anomalies": sum(1 for x in allrows if x["label"] != "NONE"),
        "prevalence": round(prevalence, 6),
        "countsByTenantCurrencyType": dict(sorted(counts.items())),
        "plannedSplit": {"trainEndsBefore": c1, "validationEndsBefore": c2, "fractions": [0.70, 0.15, 0.15]},
        "anomaliesPerSegmentTrainValTest": seg_counts, "synthetic": True,
        "note": "SYNTHETIC data. Labels mean simulated anomaly, never fraud. createdAt omitted so outputs are byte-reproducible.",
    }
    (out / "manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    return manifest


POLICY_BASE = {"HOTEL": 350, "MEALS": 80, "AIRFARE": 1500, "GROUND_TRANSPORT": 120, "OFFICE_SUPPLIES": 300}


def _write_seed_fixture(path: Path, seed: int, allrows: list, w: World, n_expenses: int):
    """App seed fixture for the backend seeder (schema documented in ml/README.md). No labels, no credentials."""
    tenants, units, members, policies = [], [], [], []
    for t in TENANTS:
        s = t["slug"]
        tenants.append({"slug": s, "displayName": t["name"], "status": "ACTIVE", "defaultCurrency": t["currency"],
                        "timeZone": t["tz"], "country": t["country"]})
        units += [{"orgUnitId": f"OU-{s}-{k}", "tenantSlug": s, "name": f"Unit {k}"} for k in range(1, t["units"] + 1)]
        for e in w.by_tenant[s]:
            members.append({"tenantSlug": s, "email": f"employee-{e['idx']}@{s}.example.test", "employeeId": e["id"],
                            "orgUnitId": e["unit"], "role": "EMPLOYEE", "grade": e["grade"]})
        for email, role in (("tenant-admin", "TENANT_ADMIN"), ("reviewer-1", "REVIEWER"), ("reviewer-2", "REVIEWER"),
                            ("auditor", "AUDITOR")):
            members.append({"tenantSlug": s, "email": f"{email}@{s}.example.test", "employeeId": None,
                            "orgUnitId": None, "role": role, "grade": None})
        limits = {c: int(round(v * t["scale"] / 5.0) * 5) for c, v in POLICY_BASE.items()}
        policies.append({"tenantSlug": s, "version": 1, "effectiveFrom": "2024-11-01", "currency": t["currency"], "limits": limits})
        policies.append({"tenantSlug": s, "version": 2, "effectiveFrom": "2027-01-01", "currency": t["currency"],
                         "limits": {**limits, "HOTEL": int(round((400 * t["scale"]) / 5.0) * 5)}})
    members.append({"tenantSlug": None, "email": "platform-admin@spendguard.example.test", "employeeId": None,
                    "orgUnitId": None, "role": "PLATFORM_ADMIN", "grade": None})
    emails = {(m["tenantSlug"], m["employeeId"]): m["email"] for m in members if m["employeeId"]}
    exps = []
    for x in allrows[-n_expenses:]:
        e = x["emp"]
        exps.append({"recordId": x["id"], "tenantSlug": x["tenant"], "memberEmail": emails[(x["tenant"], e["id"])],
                     "employeeId": e["id"], "orgUnitId": e["unit"], "category": x["cat"], "merchant": x["merchant"],
                     "merchantNormalized": x["merchant"].lower(), "amount": _fmt_amount(x["cents"]),
                     "currency": x["currency"], "country": x["country"], "transactionDate": x["td"].isoformat(),
                     "submittedAt": _ts(x["sub"])})
    doc = {"schema": "spendguard-app-seed-1", "generatorVersion": GENERATOR_VERSION, "seed": seed, "synthetic": True,
           "tenants": tenants, "orgUnits": units, "members": members,
           "categories": list(CATEGORIES), "policies": policies, "expenses": exps}
    path.write_text(json.dumps(doc, indent=1, sort_keys=True) + "\n", encoding="utf-8")


def verify(path: Path) -> bool:
    path = Path(path)
    m = json.loads((path / "manifest.json").read_text(encoding="utf-8"))
    h = hashlib.sha256((path / "expenses.csv").read_bytes() + (path / "labels.csv").read_bytes()).hexdigest()
    ok = h == m["contentSha256"] and all(_sha(path / f["name"]) == f["sha256"] for f in m["files"])
    return ok


def main(argv=None):
    ap = argparse.ArgumentParser(prog="datagen.generate", description="Generate the SYNTHETIC SpendGuard dataset")
    ap.add_argument("--seed", type=int, required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--rows", type=int, default=24000)
    ap.add_argument("--seed-expenses", type=int, default=2000, help="expenses in the app seed fixture (>= 1000)")
    ap.add_argument("--min-per-segment", type=int, default=10)
    a = ap.parse_args(argv)
    if a.rows < 10000 and a.min_per_segment > 0:
        print("note: rows < 10000; consider --min-per-segment 0", file=sys.stderr)
    m = generate(a.seed, Path(a.out), a.rows, a.seed_expenses, a.min_per_segment)
    print(json.dumps({k: m[k] for k in ("datasetId", "rows", "anomalies", "prevalence", "contentSha256")}, indent=2))


if __name__ == "__main__":
    main()
