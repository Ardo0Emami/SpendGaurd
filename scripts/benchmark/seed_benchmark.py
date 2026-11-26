"""Top up the acme-demo tenant to >= TARGET SUBMITTED expenses (12 section 10.2). Synthetic, through the public API.
Usage: python scripts/benchmark/seed_benchmark.py [target=1000]"""
import concurrent.futures as cf, json, os, random, sys, uuid
sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
import seed_demo as s

target = int(sys.argv[1]) if len(sys.argv) > 1 else 1000
fx = json.load(open(os.path.join(s.ROOT, "e2e", ".generated", "demo-fixtures.json")))
t = fx["tenants"]["acme-demo"]; pw = fx["password"]; base = os.environ.get("E2E_BASE_URL", "http://localhost:8080")
rev = s.Api(base); rev.login(t["users"]["reviewer1"], pw)
have = rev.get(f"/tenants/{t['id']}/review-queue", size=1, status="SUBMITTED")["totalItems"]
need = max(0, target - have)
print(f"SUBMITTED now {have}, creating {need}")
adm = s.Api(base); adm.login(t["users"]["admin"], pw)
emps = sorted(m["email"] for m in adm.items(f"/tenants/{t['id']}/memberships", size=500, status="ACTIVE") if m["email"].startswith("employee-"))[:10]
print("employees", emps)
cats = ["MEALS", "HOTEL", "GROUND_TRANSPORT", "OTHER"]

def work(k):
    a = s.Api(base); a.login(emps[k], pw)
    for i in range(k, need, 10):
        r = random.Random(20261125 + i)
        p = f"/tenants/{t['id']}/expenses"
        e = a.call("POST", p, {"transactionDate": "2026-11-%02d" % r.randint(1, 20), "category": r.choice(cats), "merchant": f"BENCH-seed Vendor {i}",
                               "amount": {"amount": "%d.%02d" % (r.randint(5, 300), r.randint(0, 99)), "currency": "CAD"}, "country": "CA", "description": "Synthetic benchmark seed"})
        a.call("POST", f"{p}/{e['id']}/submit", {"expectedVersion": e["version"]}, {"Idempotency-Key": str(uuid.uuid4())})
with cf.ThreadPoolExecutor(10) as ex:
    list(ex.map(work, range(10)))
print("SUBMITTED now", rev.get(f"/tenants/{t['id']}/review-queue", size=1, status="SUBMITTED")["totalItems"])
