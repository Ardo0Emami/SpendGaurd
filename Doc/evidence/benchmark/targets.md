# Benchmark targets (AC-N03) - declared BEFORE the first run

Declared 2026-11-26, before any k6 request was sent, taken unchanged from Doc/12 section 10.4. They are not SLAs.
Machine: laptop-class, single host, loopback (k6 container limited to 1 CPU).

| Scenario | Operation | Load | p95 target | Error-rate target |
|---|---|---|---|---|
| B1 Review list | GET review-queue (status/category filters, paging) | 20 req/s constant, 2 min (+ 10 VU closed, 1 min) | <= 300 ms | < 0.5 % |
| B2 Expense detail | GET expenses/{id} | 20 req/s, 2 min | <= 300 ms | < 0.5 % |
| B3 Submission (sync) | POST expenses/{id}/submit | ramp 1 -> 10 req/s, 2 min | <= 600 ms | < 0.5 % |
| B4a ML inference (service latency) | ml_inference_attempt.service_latency_ms of SUCCEEDED rows | all attempts recorded | <= 150 ms | < 1 % non-SUCCEEDED |
| B4b submit -> ML complete lag | ml_assessment.completed_at - created_at | 100 submissions at 2 req/s | p95 <= 5 s | < 1 % failed |
| B5 Explanation, fake provider | POST .../explanations (distinct expenses, no cache hits) | 5 req/s, 1 min | <= 500 ms | < 1 % |

Errors: non-2xx, timeouts, failed check(). Warm-up (30 s) is discarded. Explanation limits/budget are lifted via deploy/docker-compose.bench.yml.
