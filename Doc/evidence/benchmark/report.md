# Benchmark report (AC-N03)

Run id 1795730256; started 2026-11-26T21:57:36Z, finished 2026-11-26T22:07:59Z. Synthetic data only.
Raw data: `k6-summary.json`, `k6-console.txt`, `results.json`, `docker-stats.log`. Targets were committed before the run: `targets.md` (commit "bench: targets declared before first run").

## Environment
- Host: Windows 11 Home (10.0.26200), Intel64 Family 6 Model 154 Stepping 3, GenuineIntel, 20 logical CPUs, 16 GB RAM; Docker Desktop (engine 29.1.3), Linux VM with 20 CPUs / 7.6 GiB.
- Stack: docker compose (gateway nginx 1.27, core-api Java 21 / Spring Boot, ml-service python 3.12, SQL Server 2022 CU28 container) on the SAME machine as the load generator (loopback via gateway :8080). Containers have no CPU limits.
- Load generator: grafana/k6 0.54.0 in a container limited to 1 CPU, reaching the gateway via host.docker.internal.
- core-api started with `deploy/docker-compose.bench.yml` (explanation per-user/tenant limits and daily budget lifted so B5 measures the pipeline, not the limiter). LLM provider: **fake**. Model: hgb-2026.11.1 (real model, real ml-service).
- Dataset: all tenants 2498 expenses (APPROVED 29, SUBMITTED 2467, REJECTED 2), 250 memberships; benchmark tenant acme-demo had SUBMITTED topped up to >= 1,000 by `seed_benchmark.py` before the run. The stack was NOT reset with `--full`; it is the post-e2e demo state. The run itself added 760 more submitted expenses.
- Method: k6 scenarios sequential (never concurrent), 30 s warm-up (tag warm, discarded); constant-arrival-rate for B1/B2/B4b/B5, ramping-arrival-rate for B3, constant-VUs for B1c. One logged-in session per VU (login excluded). Errors = non-2xx or failed check().
  B3/B4b create each draft inside the iteration (request tagged `setup`, excluded) instead of pre-creating 600 drafts; only the submit call is measured.

## Results (HTTP, through the gateway)
| Scenario | Requests | p50 ms | p95 ms | p99 ms | max ms | Error rate | Target (p95 / err) | Met? |
|---|---|---|---|---|---|---|---|---|
| B1 Review list (20 req/s, 2 min) | 2400 | 21 | 30 | 42 | 61 | 0.00 % | <= 300 ms / < 0.5 % | YES |
| B1 Review list (closed, 10 VUs, 1 min) | 13945 | 42 | 56 | 64 | 191 | 0.00 % | <= 300 ms / < 0.5 % | YES |
| B2 Expense detail (20 req/s, 2 min) | 2400 | 12 | 23 | 39 | 176 | 0.00 % | <= 300 ms / < 0.5 % | YES |
| B3 Submission, sync path (ramp 1-10 req/s, 2 min) | 659 | 25 | 38 | 54 | 144 | 0.00 % | <= 600 ms / < 0.5 % | YES |
| B4b Submission at 2 req/s (50 s, ML lag run) | 101 | 23 | 35 | 37 | 44 | 0.00 % | <= 600 ms / < 0.5 % | YES |
| B5 Explanation, fake provider (5 req/s, 1 min) | 301 | 31 | 50 | 93 | 457 | 0.00 % | <= 500 ms / < 1.0 % | YES |

## B4a ML inference latency (`ml_inference_attempt`, SUCCEEDED attempts)
| Measure | n | p50 ms | p95 ms | p99 ms | Target |
|---|---|---|---|---|---|
| service_latency_ms, all attempts in DB | 2206 | 572 | 620 | 691 | p95 <= 150: MISSED |
| latency_ms (core-api round trip), all attempts | 2206 | 575 | 623 | 700 | informational |
| service_latency_ms, this benchmark run only | 760 | 571 | 609 | 645 | p95 <= 150: MISSED |

Attempts by outcome (outcome, count, avg service ms, max service ms, max round trip ms): [['ERROR', '6', 'NULL', 'NULL', '4004'], ['TIMEOUT', '4', 'NULL', 'NULL', '2008'], ['REJECTED', '292', 'NULL', 'NULL', '38'], ['SUCCEEDED', '2206', '561.76065276518591', '1509', '1511']].
A direct k6 run against ml-service was NOT done (port not published, needs an evidence bundle); recorded production-path attempts are used.

## B4b submit -> ML complete lag (ml_assessment.created_at -> completed_at)
| Set | n | p50 ms | p95 ms | p99 ms | Target |
|---|---|---|---|---|---|
| last 100 benchmark submissions (B4b, 2 req/s) | 100 | 205897 | 206864 | 206880 | p95 <= 5000: MISSED |
| all benchmark submissions (B3 + B4b) | 760 | 107492 | 206756 | 212924 | informational |

Active benchmark assessments by status (status, count): [['SUCCEEDED', '760']]; SUCCEEDED 760/760, 0.00 % not succeeded at query time (target < 1 % failed).
created_at is written in the submit transaction.

### B4b re-run in isolation (empty ML queue, 100 submissions at 2 req/s, `b4b-isolated/`)
| n | p50 ms | p95 ms | p99 ms | status counts | Target |
|---|---|---|---|---|---|
| 101 | 1425 | 2338 | 2370 | [['SUCCEEDED', '101']] | p95 <= 5000: MET |


## Bottlenecks and resource sampling
`docker-stats.log` has CPU/memory per container every ~5 s. Peak container CPU during the run (docker-stats.log, 5 s samples, 100 % = one core): ml-service 379 %, sqlserver 349 %, core-api 137 %, gateway 13 %.
1. ML inference is the bottleneck of the asynchronous path. Recorded service latency is p50 573 ms / p95 622 ms, i.e. the 150 ms target (B4a) is MISSED by about 4x; ml-service is CPU bound (about 3.8 cores while scoring). The submit response never waits for it (B3 p95 38 ms), but sustained submission above the ML throughput builds a backlog: B3 ramped to 10 req/s, ML completed fewer tasks per second than were submitted, and the last of the 760 assessments of the run finished about 207 s after submission (B4b target MISSED in the full sequential run). Re-run alone with an empty queue at 2 req/s, the lag is p95 2.3 s (MET). So the 5 s lag target holds only while submissions stay below the ML completion rate (roughly 2-3 per second on this machine).
2. Not measured further: which part of the 570 ms is feature construction versus model scoring versus group-ablation signals (no profiler run). SQL Server was also busy during the B3/B4 phase (evidence-bundle reads); DB wait statistics were not collected.
3. nginx gateway uses a variable proxy_pass with a resolver (so core-api is re-resolved), which disables upstream keep-alive: every proxied request opens a new upstream TCP connection. During two earlier, invalid, runs (client sessions failing with 401, so requests returned in 1-2 ms at ~2,000 req/s) nginx logged 28,801 "connect() failed (99: Address not available)" errors, i.e. ephemeral-port exhaustion. The valid run peaked at about 230 req/s in B1c and logged no such errors; the effect is a ceiling of a few hundred req/s per gateway on this host.
4. HTTP read paths (B1/B2) and the synchronous submission path have large headroom against the targets (p95 30-60 ms versus 300-600 ms).
Run history: two earlier complete runs were discarded because of defects in the benchmark script itself (1: every VU logged in as the same user and core-api keeps at most 5 sessions per user; 2: k6 clears cookies between iterations, so replayed sessions were lost). Their results were not used; the fixes are in scripts/benchmark/bench.js (setup logs in once per account, noCookiesReset).

## Limitations
Single machine, loopback, load generator shares host CPU, no production SLA claimed, fake LLM (live Claude latency NOT measured: no API key), synthetic data, post-e2e dataset plus top-up, DB wait statistics and slow-query log not collected.

## Reproduce
`docker compose --env-file .env -f deploy/docker-compose.yml -f deploy/docker-compose.bench.yml up -d --no-deps core-api`, `python scripts/benchmark/seed_benchmark.py 1000`, `bash scripts/benchmark/run.sh Doc/evidence/benchmark`, `python scripts/benchmark/report.py Doc/evidence/benchmark`.
