"""Build Doc/evidence/benchmark/report.md from k6-summary.json + DB rows (12 section 10.6). Usage: python scripts/benchmark/report.py <out_dir>"""
import json, platform, subprocess, sys

out = sys.argv[1] if len(sys.argv) > 1 else "Doc/evidence/benchmark"
env = dict(l.strip().split("=", 1) for l in open(".env") if "=" in l and not l.startswith("#"))
S = json.load(open(f"{out}/k6-summary.json"))["metrics"]
run_id = open(f"{out}/run_id.txt").read().strip()
BOTTLENECKS = open(f"{out}/bottlenecks.txt").read().strip() if __import__("os").path.exists(f"{out}/bottlenecks.txt") else "(none recorded)"


def sql(q):
    r = subprocess.run(["docker", "exec", "spendguard-sqlserver-1", "/opt/mssql-tools18/bin/sqlcmd", "-C", "-U", "sa", "-P", env["MSSQL_SA_PASSWORD"],
                        "-d", env.get("DB_NAME", "spendguard"), "-W", "-h", "-1", "-s", ",", "-Q", "SET NOCOUNT ON; " + q], capture_output=True, text=True)
    if r.returncode or "Msg " in r.stdout:
        raise SystemExit(r.stderr + r.stdout)
    return [l.split(",") for l in r.stdout.strip().splitlines() if l.strip()]


def m(b, key): return S.get(f"http_req_duration{{bench:{b}}}", {}).get(key)
def cnt(b): return int(S.get(f"http_reqs{{bench:{b}}}", {}).get("count", 0))
def fail(b): return S.get(f"http_req_failed{{bench:{b}}}", {}).get("value")
def chk(b): return S.get(f"checks{{bench:{b}}}", {}).get("value")


rows = [("B1", "B1 Review list (20 req/s, 2 min)", 300, 0.5), ("B1c", "B1 Review list (closed, 10 VUs, 1 min)", 300, 0.5),
        ("B2", "B2 Expense detail (20 req/s, 2 min)", 300, 0.5), ("B3", "B3 Submission, sync path (ramp 1-10 req/s, 2 min)", 600, 0.5),
        ("B4b", "B4b Submission at 2 req/s (50 s, ML lag run)", 600, 0.5), ("B5", "B5 Explanation, fake provider (5 req/s, 1 min)", 500, 1.0)]
lines, raw = [], {}
for b, name, t95, terr in rows:
    p95, er = m(b, "p(95)"), fail(b)
    ok = p95 is not None and p95 <= t95 and er is not None and er * 100 < terr
    raw[b] = dict(requests=cnt(b), p50=m(b, "med"), p95=p95, p99=m(b, "p(99)"), max=m(b, "max"), error_rate=er, checks_pass_rate=chk(b), target_p95=t95, target_err_pct=terr, met=ok)
    f = lambda v: "n/a" if v is None else f"{v:.0f}"
    lines.append(f"| {name} | {cnt(b)} | {f(m(b, 'med'))} | {f(p95)} | {f(m(b, 'p(99)'))} | {f(m(b, 'max'))} | {0 if er is None else er * 100:.2f} % | <= {t95} ms / < {terr} % | {'YES' if ok else 'NO'} |")


def pct(col, where):
    r = sql(f"SELECT DISTINCT PERCENTILE_DISC(0.5) WITHIN GROUP (ORDER BY {col}) OVER (), PERCENTILE_DISC(0.95) WITHIN GROUP (ORDER BY {col}) OVER (), "
            f"PERCENTILE_DISC(0.99) WITHIN GROUP (ORDER BY {col}) OVER (), COUNT(*) OVER () FROM ({where}) q")
    return [float(x) for x in r[0]]


exp = sql("SELECT status, COUNT(*) FROM expense GROUP BY status")
tot = sum(int(r[1]) for r in exp)
users = sql("SELECT COUNT(*) FROM membership")[0][0]
att = sql("SELECT outcome, COUNT(*), AVG(CAST(service_latency_ms AS FLOAT)), MAX(service_latency_ms), MAX(latency_ms) FROM ml_inference_attempt GROUP BY outcome")
sv = pct("service_latency_ms", "SELECT service_latency_ms FROM ml_inference_attempt WHERE outcome='SUCCEEDED' AND service_latency_ms IS NOT NULL")
tl = pct("latency_ms", "SELECT latency_ms FROM ml_inference_attempt WHERE outcome='SUCCEEDED' AND latency_ms IS NOT NULL")
J = f"JOIN ml_assessment m ON m.id=a.ml_assessment_id JOIN expense_revision r ON r.id=m.revision_id"
svb = pct("service_latency_ms", f"SELECT a.service_latency_ms FROM ml_inference_attempt a {J} WHERE a.outcome='SUCCEEDED' AND r.merchant LIKE 'BENCH-{run_id}-%'")
base = (f"SELECT {{top}} DATEDIFF(MILLISECOND, m.created_at, m.completed_at) lag FROM ml_assessment m JOIN expense_revision r ON r.id=m.revision_id "
        f"WHERE r.merchant LIKE 'BENCH-{run_id}-%' AND m.is_active=1 AND m.status='SUCCEEDED' {{order}}")
lag = pct("lag", base.format(top="TOP 100", order="ORDER BY r.submitted_at DESC"))
lagall = pct("lag", base.format(top="", order=""))
nonok = sql(f"SELECT m.status, COUNT(*) FROM ml_assessment m JOIN expense_revision r ON r.id=m.revision_id WHERE r.merchant LIKE 'BENCH-{run_id}-%' AND m.is_active=1 GROUP BY m.status")
okn = sum(int(r[1]) for r in nonok if r[0] == "SUCCEEDED")
alln = sum(int(r[1]) for r in nonok)
raw["B4a"] = dict(service_p50_p95_p99_n=sv, roundtrip_p50_p95_p99_n=tl, during_run_service_p50_p95_p99_n=svb, attempts_by_outcome=att)
raw["B4b"] = dict(last100_lag_p50_p95_p99_n=lag, all_lag_p50_p95_p99_n=lagall, status=nonok)
json.dump(raw, open(f"{out}/results.json", "w"), indent=1)
import os
iso = ""
if os.path.exists(f"{out}/b4b-isolated/run_id.txt"):
    rid = open(f"{out}/b4b-isolated/run_id.txt").read().strip()
    q = f"SELECT DATEDIFF(MILLISECOND, m.created_at, m.completed_at) lag FROM ml_assessment m JOIN expense_revision r ON r.id=m.revision_id WHERE r.merchant LIKE 'BENCH-{rid}-%' AND m.is_active=1 AND m.status='SUCCEEDED'"
    il = pct("lag", q)
    ist = sql(f"SELECT m.status, COUNT(*) FROM ml_assessment m JOIN expense_revision r ON r.id=m.revision_id WHERE r.merchant LIKE 'BENCH-{rid}-%' AND m.is_active=1 GROUP BY m.status")
    isum = json.load(open(f"{out}/b4b-isolated/k6-summary.json"))["metrics"]
    raw["B4b_isolated"] = dict(lag_p50_p95_p99_n=il, status=ist, submit_p95_ms=isum.get("http_req_duration{bench:B4b}", {}).get("p(95)"))
    json.dump(raw, open(f"{out}/results.json", "w"), indent=1)
    iso = f"""
### B4b re-run in isolation (empty ML queue, 100 submissions at 2 req/s, `b4b-isolated/`)
| n | p50 ms | p95 ms | p99 ms | status counts | Target |
|---|---|---|---|---|---|
| {int(il[3])} | {il[0]:.0f} | {il[1]:.0f} | {il[2]:.0f} | {ist} | p95 <= 5000: {'MET' if il[1] <= 5000 else 'MISSED'} |
"""
ex = ", ".join(r[0] + " " + r[1] for r in exp)
md = f"""# Benchmark report (AC-N03)

Run id {run_id}; started {open(out + '/run_started_utc.txt').read().strip()}, finished {open(out + '/run_finished_utc.txt').read().strip()}. Synthetic data only.
Raw data: `k6-summary.json`, `k6-console.txt`, `results.json`, `docker-stats.log`. Targets were committed before the run: `targets.md` (commit "bench: targets declared before first run").

## Environment
- Host: Windows 11 Home (10.0.26200), {platform.processor()}, 20 logical CPUs, 16 GB RAM; Docker Desktop (engine 29.1.3), Linux VM with 20 CPUs / 7.6 GiB.
- Stack: docker compose (gateway nginx 1.27, core-api Java 21 / Spring Boot, ml-service python 3.12, SQL Server 2022 CU28 container) on the SAME machine as the load generator (loopback via gateway :8080). Containers have no CPU limits.
- Load generator: grafana/k6 0.54.0 in a container limited to 1 CPU, reaching the gateway via host.docker.internal.
- core-api started with `deploy/docker-compose.bench.yml` (explanation per-user/tenant limits and daily budget lifted so B5 measures the pipeline, not the limiter). LLM provider: **fake**. Model: hgb-2026.11.1 (real model, real ml-service).
- Dataset: all tenants {tot} expenses ({ex}), {users} memberships; benchmark tenant acme-demo had SUBMITTED topped up to >= 1,000 by `seed_benchmark.py` before the run. The stack was NOT reset with `--full`; it is the post-e2e demo state. The run itself added {alln} more submitted expenses.
- Method: k6 scenarios sequential (never concurrent), 30 s warm-up (tag warm, discarded); constant-arrival-rate for B1/B2/B4b/B5, ramping-arrival-rate for B3, constant-VUs for B1c. One logged-in session per VU (login excluded). Errors = non-2xx or failed check().
  B3/B4b create each draft inside the iteration (request tagged `setup`, excluded) instead of pre-creating 600 drafts; only the submit call is measured.

## Results (HTTP, through the gateway)
| Scenario | Requests | p50 ms | p95 ms | p99 ms | max ms | Error rate | Target (p95 / err) | Met? |
|---|---|---|---|---|---|---|---|---|
""" + "\n".join(lines) + f"""

## B4a ML inference latency (`ml_inference_attempt`, SUCCEEDED attempts)
| Measure | n | p50 ms | p95 ms | p99 ms | Target |
|---|---|---|---|---|---|
| service_latency_ms, all attempts in DB | {int(sv[3])} | {sv[0]:.0f} | {sv[1]:.0f} | {sv[2]:.0f} | p95 <= 150: {'MET' if sv[1] <= 150 else 'MISSED'} |
| latency_ms (core-api round trip), all attempts | {int(tl[3])} | {tl[0]:.0f} | {tl[1]:.0f} | {tl[2]:.0f} | informational |
| service_latency_ms, this benchmark run only | {int(svb[3])} | {svb[0]:.0f} | {svb[1]:.0f} | {svb[2]:.0f} | p95 <= 150: {'MET' if svb[1] <= 150 else 'MISSED'} |

Attempts by outcome (outcome, count, avg service ms, max service ms, max round trip ms): {att}.
A direct k6 run against ml-service was NOT done (port not published, needs an evidence bundle); recorded production-path attempts are used.

## B4b submit -> ML complete lag (ml_assessment.created_at -> completed_at)
| Set | n | p50 ms | p95 ms | p99 ms | Target |
|---|---|---|---|---|---|
| last 100 benchmark submissions (B4b, 2 req/s) | {int(lag[3])} | {lag[0]:.0f} | {lag[1]:.0f} | {lag[2]:.0f} | p95 <= 5000: {'MET' if lag[1] <= 5000 else 'MISSED'} |
| all benchmark submissions (B3 + B4b) | {int(lagall[3])} | {lagall[0]:.0f} | {lagall[1]:.0f} | {lagall[2]:.0f} | informational |

Active benchmark assessments by status (status, count): {nonok}; SUCCEEDED {okn}/{alln}, {(alln - okn) / max(alln, 1) * 100:.2f} % not succeeded at query time (target < 1 % failed).
created_at is written in the submit transaction.
{iso}

## Bottlenecks and resource sampling
`docker-stats.log` has CPU/memory per container every ~5 s. {BOTTLENECKS}

## Limitations
Single machine, loopback, load generator shares host CPU, no production SLA claimed, fake LLM (live Claude latency NOT measured: no API key), synthetic data, post-e2e dataset plus top-up, DB wait statistics and slow-query log not collected.

## Reproduce
`docker compose --env-file .env -f deploy/docker-compose.yml -f deploy/docker-compose.bench.yml up -d --no-deps core-api`, `python scripts/benchmark/seed_benchmark.py 1000`, `bash scripts/benchmark/run.sh Doc/evidence/benchmark`, `python scripts/benchmark/report.py Doc/evidence/benchmark`.
"""
open(f"{out}/report.md", "w", encoding="utf-8").write(md)
print(md)
