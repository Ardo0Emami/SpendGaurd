#!/usr/bin/env python3
"""Idempotent demo seed for SpendGuard AI (Doc/12 2.6). Talks only to the public API through the gateway, so every
business rule (policy publish, duplicate detection, ML orchestration) runs for real. Standard library only.


Reads ./.env (DEMO_PASSWORD, DEMO_BOOTSTRAP_TOKEN, SPENDGUARD_BOOTSTRAP_EMAIL). Re-running is safe: tenants, accounts,
policies, the model registration and every expense (keyed by merchant label / fixture record id) are skipped when present.
Outputs: e2e/.generated/demo-fixtures.json and Doc/evidence/ml-demo-selection.json (AC-08.8: chosen from real model scores).
SYNTHETIC DATA ONLY. Passwords are printed only because this is the local/demo profile.
"""
import urllib.parse, argparse, concurrent.futures as cf, datetime as dt, http.cookiejar, json, os, sys, threading, time, urllib.error, urllib.request, uuid

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TENANTS = {  # demo tenant -> fixture source tenant (globex rows are relabelled CAD: fixture amounts are on the plausibility scale, not FX)
    "acme-demo": {"name": "Acme Demo Corp", "src": "maple-corp"},
    "globex-demo": {"name": "Globex Demo Inc", "src": "lakeside-llc"},
}
GRADES = ["STAFF", "MANAGER", "EXECUTIVE"]
SCN_PREFIX = "SCN-"


def load_env():
    env = dict(os.environ)
    p = os.path.join(ROOT, ".env")
    if os.path.exists(p):
        for line in open(p, encoding="utf-8"):
            line = line.strip()
            if line and not line.startswith("#") and "=" in line:
                k, v = line.split("=", 1)
                env.setdefault(k.strip(), v.strip())
    return env


class Api:
    """One simulated browser: cookie jar + CSRF echo."""

    def __init__(self, base):
        self.base = base.rstrip("/") + "/api/v1"
        self.jar = http.cookiejar.CookieJar()
        self.op = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar))
        self.lock = threading.Lock()

    def csrf(self):
        return next((c.value for c in self.jar if c.name == "XSRF-TOKEN"), None)

    def call(self, method, path, body=None, headers=None, ok=(200, 201, 204)):
        for attempt in range(6):
            if self.csrf() is None:
                self._raw("GET", "/auth/csrf")
            st, data, h = self._raw(method, path, body, headers)
            if st == 429 or st == 503:
                time.sleep(float(h.get("Retry-After", "1")))
                continue
            if st == 403 and isinstance(data, dict) and data.get("code") in ("CSRF_INVALID", "INVALID_CSRF_TOKEN"):
                self._raw("GET", "/auth/csrf")
                continue
            if st not in ok:
                raise RuntimeError(f"{method} {path} -> {st} {json.dumps(data)[:400]}")
            return data
        raise RuntimeError(f"{method} {path} kept failing")

    def try_call(self, method, path, body=None, headers=None):
        try:
            return self.call(method, path, body, headers), 200
        except RuntimeError as e:
            msg = str(e)
            return msg, int(msg.split("->")[1].split()[0]) if "->" in msg else 0

    def _raw(self, method, path, body=None, headers=None):
        h = {"Accept": "application/json"}
        if body is not None:
            h["Content-Type"] = "application/json"
        if method not in ("GET", "HEAD") and self.csrf():
            h["X-XSRF-TOKEN"] = self.csrf()
        h.update(headers or {})
        req = urllib.request.Request(self.base + path, data=json.dumps(body).encode() if body is not None else None, headers=h, method=method)
        try:
            r = self.op.open(req, timeout=60)
            st, raw, hd = r.status, r.read(), r.headers
        except urllib.error.HTTPError as e:
            st, raw, hd = e.code, e.read(), e.headers
        try:
            data = json.loads(raw) if raw else None
        except ValueError:
            data = raw.decode(errors="replace")
        return st, data, hd

    def get(self, path, **q):
        qs = "&".join(f"{k}={urllib.parse.quote(str(v))}" for k, v in q.items() if v is not None)
        return self.call("GET", path + ("?" + qs if qs else ""))

    def login(self, email, password):
        return self.call("POST", "/auth/login", {"email": email, "password": password})

    def items(self, path, **q):
        """All pages (the server clamps size to 100)."""
        if path.startswith("/platform/models"):
            r = self.get(path, **q)
            return r["items"] if isinstance(r, dict) else r
        q = dict(q, size=min(int(q.get("size", 100)), 100))
        out, pg = [], 0
        while True:
            r = self.get(path, page=pg, **q)
            if not (isinstance(r, dict) and "items" in r):
                return r
            out += r["items"]
            pg += 1
            if pg >= r.get("totalPages", 1):
                return out





def log(*a):
    print("[seed]", *a, flush=True)


def money(a, c="CAD"):
    return {"amount": a, "currency": c}


class Seeder:
    def __init__(self, a):
        self.a = a
        self.env = load_env()
        self.pw = self.env.get("DEMO_PASSWORD", "Demo-Passw0rd!2026")
        self.base = a.base
        self.fx = {"synthetic": True, "password": self.pw, "tenants": {}}
        self.fixture = json.load(open(self.find_fixture(), encoding="utf-8"))

    @staticmethod
    def find_fixture():
        import glob
        c = sorted(glob.glob(os.path.join(ROOT, "ml", "data", "generated", "*", "seed", "app_seed_fixture.json")))
        if not c:
            sys.exit("ML seed fixture missing: run scripts/train-model.sh first")
        return c[0]

    # ------------------------------------------------------------------ platform
    def platform(self):
        email = self.env.get("SPENDGUARD_BOOTSTRAP_EMAIL", "admin@example.test")
        self.pa_email = email
        api = Api(self.base)
        _, st = api.try_call("POST", "/auth/bootstrap", {"token": self.env["DEMO_BOOTSTRAP_TOKEN"], "displayName": "Platform Admin", "password": self.pw})
        log("platform admin bootstrap:", "created" if st == 200 else f"already done ({st})")
        api.login(email, self.pw)
        self.pa = api
        self.fx["platformAdmin"] = email
        self.register_model()

    def register_model(self):
        meta = json.load(open(os.path.join(ROOT, "ml", "artifacts", "hgb-2026.11.1", "metadata.json"), encoding="utf-8"))
        have = {m["version"]: m for m in self.pa.items("/platform/models")}
        v = meta["modelVersion"]
        if v not in have:
            m = self.pa.call("POST", "/platform/models", {"version": v, "sha256": meta["modelSha256"], "threshold": meta["threshold"],
                             "featureSchemaVersion": meta["featureSchemaVersion"], "artifactUri": f"file:///models/{v}", "metadata": meta})
            log("model registered", v)
        else:
            m = have[v]
        if m["status"] != "ACTIVE":
            ev = m.get("rowVersion") or m.get("version_") or m.get("expectedVersion")
            self.pa.call("POST", f"/platform/models/{m['id']}/activate", {"expectedVersion": ev})
            log("model verified (ML service /verify) and activated", v)
        self.fx["model"] = {"version": v, "sha256": meta["modelSha256"]}

    # ------------------------------------------------------------------ tenants
    def tenant(self, slug, spec):
        existing = {t["slug"]: t for t in self.pa.items("/platform/tenants", size=100)}
        admin_email = f"admin@{slug}.example.test"
        if slug in existing:
            tid = existing[slug]["id"]
        else:
            r = self.pa.call("POST", "/platform/tenants", {"slug": slug, "displayName": spec["name"], "defaultCurrency": "CAD", "timeZone": "America/Toronto",
                             "initialAdmin": {"email": admin_email, "displayName": "Tenant Admin"}})
            tid = r["id"]
            self.redeem(r["initialAdmin"]["invitation"]["token"], "Tenant Admin")
            log("tenant created", slug)
        t = {"id": tid, "slug": slug, "users": {}}
        self.fx["tenants"][slug] = t
        adm = Api(self.base)
        adm.login(admin_email, self.pw)
        t["users"]["admin"] = admin_email
        self.setup_tenant(adm, t, spec)
        return adm, t

    def redeem(self, token, name):
        Api(self.base).call("POST", "/auth/invitations/redeem", {"mode": "NEW_ACCOUNT", "token": token, "password": self.pw, "displayName": name})

    def setup_tenant(self, adm, t, spec):
        p = f"/tenants/{t['id']}"
        slug = t["slug"]
        # grades
        codes = adm.get(p + "/employee-roles")
        cur = codes.get("codes", codes) if isinstance(codes, dict) else codes
        cur = [c["code"] if isinstance(c, dict) else c for c in cur]
        if not set(GRADES) <= set(cur):
            adm.call("PUT", p + "/employee-roles", {"codes": sorted(set(cur) | set(GRADES)), "expectedVersion": (codes.get("version") if isinstance(codes, dict) else None)})
        # org units
        ous = {o["name"]: o["id"] for o in adm.items(p + "/org-units", size=200)}
        src = spec["src"]
        t["orgUnits"] = {}
        for ou in self.fixture["orgUnits"]:
            if ou["tenantSlug"] != src:
                continue
            if ou["name"] not in ous:
                ous[ou["name"]] = adm.call("POST", p + "/org-units", {"name": ou["name"]})["id"]
            t["orgUnits"][ou["orgUnitId"]] = ous[ou["name"]]
        # policy
        self.policy(adm, t)

    def policy(self, adm, t):
        p = f"/tenants/{t['id']}"
        pols = adm.items(p + "/policies")
        pol = next((x for x in pols if x["name"] == "Travel policy"), None)
        if pol is None:
            pol = adm.call("POST", p + "/policies", {"name": "Travel policy", "description": "Demo travel & expense limits (synthetic)"})
        det = adm.get(f"{p}/policies/{pol['id']}")
        published = {v["effectiveFrom"] for v in det.get("versions", []) if v["status"] == "PUBLISHED"}
        for eff, hotel in (("2024-11-01", "350.00"), ("2027-01-01", "400.00")):
            if eff in published:
                continue
            rules = [{"category": c, "country": None, "employeeRole": None, "orgUnitId": None, "limit": money(a)} for c, a in
                     (("HOTEL", hotel), ("MEALS", "80.00"), ("AIRFARE", "1500.00"), ("GROUND_TRANSPORT", "120.00"), ("OFFICE_SUPPLIES", "300.00"))]
            draft = next((v for v in det.get("versions", []) if v["status"] == "DRAFT"), None)
            if draft is None:
                draft = adm.call("POST", f"{p}/policies/{pol['id']}/versions", {"effectiveFrom": eff})
            draft = adm.call("PUT", f"{p}/policies/{pol['id']}/versions/{draft['id']}", {"effectiveFrom": eff, "rules": rules, "expectedVersion": draft["version"]})
            adm.call("POST", f"{p}/policies/{pol['id']}/versions/{draft['id']}/publish", {"expectedVersion": draft["version"]})
            log(f"{t['slug']}: published policy version effective {eff} (HOTEL {hotel})")
            det = adm.get(f"{p}/policies/{pol['id']}")
        t["policyId"] = pol["id"]

    # ------------------------------------------------------------------ members
    def members(self, adm, t, employees):
        """Ensure staff accounts and the employees that own seeded expenses exist (invite + redeem)."""
        p = f"/tenants/{t['id']}"
        slug = t["slug"]
        have = {m["email"].lower() for m in adm.items(p + "/memberships", size=500, status="INVITED,ACTIVE,DEACTIVATED")}
        want = []  # (email, name, roles, grade, ou)
        for i in (1, 2):
            want.append((f"reviewer{i}@{slug}.example.test", f"Reviewer {i}", ["REVIEWER"], "MANAGER", None))
        want.append((f"auditor@{slug}.example.test", "Auditor", ["AUDITOR"], "STAFF", None))
        want.append((f"multi@{slug}.example.test", "Employee Reviewer", ["EMPLOYEE", "REVIEWER"], "STAFF", None))
        for e in ("alice", "bob"):  # named employees for scenarios; fixture employees follow
            want.append((f"{e}@{slug}.example.test", e.title(), ["EMPLOYEE"], "STAFF", None))
        by_email = {m["email"]: m for m in self.fixture["members"] if m["tenantSlug"] == self.cur_src}
        for em in sorted(employees):
            m = by_email[em]
            want.append((em.replace(self.cur_src, slug), em.split("@")[0].replace("-", " ").title(), ["EMPLOYEE"], m.get("grade") or "STAFF",
                         t["orgUnits"].get(m.get("orgUnitId"))))
        todo = [w for w in want if w[0].lower() not in have]

        def one(w):
            email, name, roles, grade, ou = w
            body = {"email": email, "displayName": name, "employeeRole": grade, "roles": roles}
            if ou:
                body["orgUnitId"] = ou
            r = adm.call("POST", p + "/invitations", body)
            self.redeem(r["invitation"]["token"], name)

        with cf.ThreadPoolExecutor(6) as ex:
            list(ex.map(one, todo))
        log(f"{slug}: {len(todo)} accounts created, {len(want) - len(todo)} present")
        t["users"].update({"reviewer1": f"reviewer1@{slug}.example.test", "reviewer2": f"reviewer2@{slug}.example.test", "auditor": f"auditor@{slug}.example.test",
                           "multi": f"multi@{slug}.example.test", "alice": f"alice@{slug}.example.test", "bob": f"bob@{slug}.example.test"})

    # ------------------------------------------------------------------ expenses
    def submit(self, api, t, label_or_merchant, amount, category="HOTEL", date=None, currency="CAD", description=None, country="CA", receipt=None):
        p = f"/tenants/{t['id']}/expenses"
        body = {"transactionDate": date or (dt.date.today() - dt.timedelta(days=3)).isoformat(), "category": category, "merchant": label_or_merchant,
                "amount": money(amount, currency), "country": country, "description": description or "Synthetic demo expense"}
        if receipt:
            body["receiptRef"] = receipt
        e = api.call("POST", p, body)
        r = api.call("POST", f"{p}/{e['id']}/submit", {"expectedVersion": e["version"]}, {"Idempotency-Key": str(uuid.uuid4())})
        return e["id"], r

    def sessions(self, slug_users, t):
        pool = {}

        def get(email):
            if email not in pool:
                a = Api(self.base)
                a.login(email, self.pw)
                pool[email] = a
            return pool[email]
        return get

    def history(self, t, src, limit):
        """>= 1,000 historical expenses from the ML seed fixture, in submission order (so evidence history accumulates)."""
        slug = t["slug"]
        rows = [e for e in self.fixture["expenses"] if e["tenantSlug"] == src]
        rows.sort(key=lambda e: e["submittedAt"])
        rows = rows[:limit]
        sess = {}
        lk = threading.Lock()

        def api_for(email):
            with lk:
                if email not in sess:
                    a = Api(self.base)
                    a.login(email, self.pw)
                    sess[email] = a
                return sess[email]

        # idempotency: a re-run finds the historical marker merchants already present
        admin = Api(self.base)
        admin.login(t["users"]["admin"], self.pw)
        rev = Api(self.base)
        rev.login(t["users"]["reviewer1"], self.pw)
        have = rev.get(f"/tenants/{t['id']}/review-queue", size=1, status="SUBMITTED,APPROVED,REJECTED,NEEDS_CLARIFICATION")
        total = have.get("totalItems", 0) if isinstance(have, dict) else 0
        if total >= len(rows):
            log(f"{slug}: {total} expenses present, history skipped")
            return
        log(f"{slug}: submitting {len(rows)} historical expenses ({total} already present)")
        # simple restart safety: a partial earlier run is topped up from the tail
        rows = rows[total:]
        by_user = {}
        for e in rows:
            by_user.setdefault(e["memberEmail"], []).append(e)
        n = 0
        # Per-employee order is preserved; different employees run in parallel.
        def run(item):
            email, es = item
            a = api_for(email.replace(src, slug))
            for e in es:
                self.submit(a, t, e["merchant"], e["amount"], e["category"], e["transactionDate"], "CAD", "Historical (synthetic fixture " + e["recordId"][:8] + ")",
                            "CA")
            return len(es)
        with cf.ThreadPoolExecutor(8) as ex:
            for k in ex.map(run, by_user.items()):
                n += k
        log(f"{slug}: {n} historical expenses submitted")


def main():
    ap = argparse.ArgumentParser()
    port = load_env().get("GATEWAY_HOST_PORT", "8080")
    ap.add_argument("--base", default=os.environ.get("SPENDGUARD_BASE_URL", f"http://localhost:{port}"))
    a = ap.parse_args()
    s = Seeder(a)
    s.platform()
    for slug, spec in TENANTS.items():
        adm, t = s.tenant(slug, spec)
        s.cur_src = spec["src"]
        rows = [e for e in s.fixture["expenses"] if e["tenantSlug"] == spec["src"]][: 700 if slug == "acme-demo" else 560]
        emps = {e["memberEmail"] for e in rows}
        s.members(adm, t, emps)
        s.history(t, spec["src"], len(rows))
    import seed_scenarios
    seed_scenarios.run(s)


if __name__ == "__main__":
    main()
