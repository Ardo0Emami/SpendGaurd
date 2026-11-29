# SpendGuard AI

Multi-tenant expense policy and risk review: deterministic policy and duplicate checks (authoritative), an independent ML risk
signal (advisory), AI-generated explanations (advisory, gated) and an audited reviewer workflow. All demo data is **synthetic**.
Design baseline: `Doc/` (start at `Doc/00-README.md`); conventions: `CONTRIBUTING.md`.

| Part | Path | Docs |
|---|---|---|
| Core API (Java 21, Spring Boot) | `backend/` | `backend/README.md` |
| Web SPA (React, TypeScript) | `frontend/` | `frontend/README.md` |
| ML (datagen, training, inference service) | `ml/` | `ml/README.md` |
| Compose stack, nginx gateway | `deploy/` | `Doc/12` |
| Seed / reset / model scripts | `scripts/` | below |
| End-to-end tests (Playwright) | `e2e/` | below |

## Run the whole application (Docker Compose, through the gateway)

Prerequisites: Docker (Compose v2), Python >= 3.12 (model training and the seed script), Node 22 (only for the e2e tests).
Images used: `mcr.microsoft.com/mssql/server:2022-latest`, `eclipse-temurin:21-jdk|jre`, `python:3.12-slim`, `node:22-alpine`, `nginx:1.27-alpine`.

```bash
cp .env.example .env                          # then replace the CHANGE_ME values (all placeholders)
bash scripts/train-model.sh                   # Windows: scripts/train-model.ps1. Generates data + trains ml/artifacts/ ONLY if missing
docker compose --env-file .env -f deploy/docker-compose.yml up -d --build --wait
bash scripts/seed-demo.sh                     # Windows: scripts/seed-demo.ps1. Idempotent; ~10 min the first time (ML scores ~1,200 expenses)
```

Open **http://localhost:8080** and sign in with one of the accounts printed by the seed (password: `DEMO_PASSWORD` from `.env`,
default in `.env.example` is `Demo-Passw0rd!2026`; synthetic accounts, demo profile only):

| Role | acme-demo (CAD, America/Toronto) | globex-demo (CAD, America/Toronto) |
|---|---|---|
| Platform admin | `admin@example.test` (`SPENDGUARD_BOOTSTRAP_EMAIL`) | - |
| Tenant admin | `admin@acme-demo.example.test` | `admin@globex-demo.example.test` |
| Reviewers | `reviewer1@...`, `reviewer2@...` | same pattern |
| Auditor | `auditor@acme-demo.example.test` | same pattern |
| Employees | `alice@`, `bob@`, `employee-<n>@acme-demo.example.test`; `multi@` (employee + reviewer, for self-review checks) | same pattern |

What the stack contains: `gateway` (nginx + built SPA, `/api` proxy with the Doc/03 s16.1 timeouts, CSP/security headers; the only published
port, 8080), `core-api` (profile `demo`, outbox on, fake LLM by default), `ml-service` (serves `ml/artifacts` mounted read-only),
`sqlserver` + one-shot `db-init` (RCSI on, three logins). Named volume `sqldata` keeps the database across `down`/`up`/`restart`;
`docker compose ... down -v` destroys it. SQL Server is published on `127.0.0.1:${SQLSERVER_HOST_PORT}` (14330 by default: 1433 is
reserved on some Windows hosts).

### What the seed does (`scripts/seed_demo.py`, all through the public API)

Platform admin bootstrap; registers, verifies (ML service `/verify`) and **activates the trained model** `hgb-2026.11.1`; two tenants with
org units, grades, accounts per role, policy "Travel policy" v1 (Hotel CAD 350, Meals CAD 80, ..., effective 2024-11-01) and a future v2
(Hotel CAD 400, effective 2027-01-01); **1,177 historical expenses** from the ML seed fixture (`globex-demo` rows are relabelled CAD),
all scored by the real model; reviewer approvals and ML feedback on part of the history; and named scenario fixtures
(`SCN-01-ordinary-120`, `SCN-02-boundary-35000/35001`, `SCN-03-violation-680`, `SCN-04-duplicate-pair`, `SCN-07-*`, `SCN-08/09/10/13`).
The AC-08.8 fixtures (compliant + ELEVATED risk, violating + LOW risk) are **selected from real model scores**, never hard-coded, and
recorded in `Doc/evidence/ml-demo-selection.json`. Ids are written to `e2e/.generated/demo-fixtures.json` (git-ignored).

### Reset

```bash
# .env: SPENDGUARD_DEMO_RESET_ENABLED=true (and SPRING_PROFILES_ACTIVE=local|demo, DB_NAME=spendguard)
bash scripts/reset-demo.sh            # asks you to type RESET; --yes skips the prompt; --full also wipes the sqldata volume
```

Drops and recreates the database, re-runs Flyway by restarting core-api, and reseeds. It **refuses** unless the three guards hold
(reset flag, `local`/`demo` profile, demo DB name). `ml/artifacts` is never touched.

## End-to-end tests (Playwright, chromium)

```bash
cd e2e && npm install --registry=https://registry.npmjs.org/ && npx playwright install chromium
npx playwright test                    # needs the stack up and seeded; base URL: E2E_BASE_URL (default http://localhost:8080)
npx playwright show-report
```

Specs (`e2e/tests/`): `sc00-setup` (tenant lifecycle and invitations through the UI), `sc01`..`sc14` (the Doc/13 section 8 demo scenarios),
`sc15-persistence` (`docker compose restart`), `a11y` (axe scans + keyboard-only decision). `sc11` stops the `ml-service` container,
`sc12`/`sc13` recreate `core-api` with `SPENDGUARD_LLM_PROVIDER=disabled` / `SPENDGUARD_EXPLANATION_FAKE_MODE=FOLLOW_INJECTION` and restore it;
they use the Docker CLI, so run them only against your local demo stack. Evidence of the last run: `Doc/evidence/e2e/`.

## Acceptance and evidence

Final per-criterion status (84 mandatory ACs), mocked integrations, blocked items and limitations: [`Doc/16-Acceptance-Report.md`](Doc/16-Acceptance-Report.md). Evidence: `Doc/evidence/` (`e2e/`, `ml/`, `benchmark/`, `ci-local/`). Benchmark: `bash scripts/benchmark/run.sh` (see the report for the exact steps).

## Other test suites

`cd backend && ./gradlew build integrationTest` | `cd frontend && npm ci && npm test` | `cd ml && python -m pytest tests -q`.

## Troubleshooting

- Port 8080 or 14330 taken: set `GATEWAY_HOST_PORT` / `SQLSERVER_HOST_PORT` in `.env` (and `--base` for the seed, `E2E_BASE_URL` for e2e).
- Docker Desktop cannot pull: all images above are local; builds do not pull anything else except Gradle/npm/pip dependencies.
- `SPENDGUARD_SEED_ON_START` is reserved: seeding is the explicit `seed-demo` step.
- `container spendguard-sqlserver-1 is unhealthy` with `Login failed for user 'sa'. Reason: Password did not match` in
  `docker logs spendguard-sqlserver-1`: `MSSQL_SA_PASSWORD` only takes effect when the `sqldata` volume is first created, so the
  volume still holds the old password after `.env` changes. Restore the old value in `.env`, or wipe the demo database with
  `docker compose --env-file .env -f deploy/docker-compose.yml down -v` and start again (then re-run `seed-demo`).
