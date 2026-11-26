# SpendGuard AI — Deployment, DevOps and Observability

**Status:** 1.0 (Design Baseline) · **Version:** 1.0 · **Date:** 2026-11-25
**Refines:** [01-Architecture-Overview.md](01-Architecture-Overview.md) (ADR-018, ADR-019, ADR-020). Related: [03](03-Backend-Component-Design.md), [05](05-Security-and-Tenancy.md), [08](08-ML-Pipeline-and-Inference.md), [09](09-LLM-Explanation-Design.md), [13](13-Testing-Strategy-and-Traceability.md).

Principle (requirements NFR-04, section 9): Docker Compose is the **verified** delivery path. Kubernetes and S3/MinIO are **optional** and may only be claimed when the demonstration criteria in sections 9 and 10 are met and evidenced.

---

## 1. Local development

### 1.1 Prerequisites

| Tool | Version | Notes |
|---|---|---|
| Docker Desktop | current stable, Compose v2, ≥ 6 GB RAM allocated | SQL Server 2022 container needs ≥ 2 GB; WSL2 backend on Windows |
| JDK | 21 | Provisioned automatically by the **Gradle toolchain** (`java { toolchain { languageVersion = 21 } }`); no manual install needed if Gradle can download JDKs (foojay resolver) |
| Node.js | 22 LTS | `.nvmrc` / `engines` in `frontend/package.json` |
| Python | 3.12 with **uv** | `ml/` uses `uv sync --frozen` against `uv.lock` |
| Git, Make (optional) | — | `scripts/` provide PowerShell (`.ps1`) and POSIX (`.sh`) variants of each command |

No paid cloud account and no LLM key are needed (NFR-04). The default LLM provider is `fake`.

### 1.2 Quick start

```
git clone <repo> && cd spendguard
cp deploy/.env.example deploy/.env        # contains only non-secret dev defaults and a dev DB password
docker compose -f deploy/docker-compose.yml --env-file deploy/.env up --build -d
# wait for healthy (see 2.3), then
scripts/seed-demo.sh                        # idempotent; or runs automatically in demo profile
open http://localhost:8080                  # login credentials listed in README (synthetic accounts)
```

Developer loop without full image rebuilds:
`docker compose up -d sqlserver ml-service` + `./gradlew :backend:bootRun --args='--spring.profiles.active=local'` + `npm run dev` (Vite proxy to `localhost:8081`).

Train a model locally (documented commands, details in [08](08-ML-Pipeline-and-Inference.md)): `uv run python -m datagen --seed 42 --out ml/data/` then `uv run python -m training.train --data ml/data --out models/`. The compose `models/` volume is mounted into `ml-service` read-only.

---

## 2. Docker Compose topology

### 2.1 Diagram

```mermaid
flowchart LR
    Browser(["Browser<br/>http://localhost:8080"])
    subgraph net["compose network: spendguard-net"]
        GW["gateway<br/>nginx:1.27-alpine<br/>:8080 -> :80"]
        API["core-api<br/>:8081 (internal)<br/>Spring Boot"]
        ML["ml-service<br/>:8000 (internal)<br/>FastAPI"]
        DB[("sqlserver<br/>mcr.microsoft.com/mssql/server:2022<br/>:1433 (host optional)")]
        MINIO["minio (profile: s3)<br/>:9000 / :9001"]
    end
    VDB[/"vol: sqldata<br/>/var/opt/mssql"/]
    VMOD[/"vol/bind: ./models (ro for ml-service)"/]
    Browser --> GW
    GW -- "/api/*" --> API
    API --> DB
    API -- "HTTP /v1/score" --> ML
    ML --> VMOD
    DB --- VDB
    ML -. "optional S3 artifact store" .-> MINIO
    API -. "optional (registry sync)" .-> MINIO
    API -. "HTTPS, only when provider=claude" .-> EXT[(Claude API)]
```

### 2.2 Services

| Service | Image / build | Ports (host) | Depends on | Healthcheck |
|---|---|---|---|---|
| `sqlserver` | `mcr.microsoft.com/mssql/server:2022-CU<pinned>-ubuntu-22.04` | `1433` (dev only, bound to 127.0.0.1) | — | `/opt/mssql-tools18/bin/sqlcmd -C -S localhost -U sa -P "$MSSQL_SA_PASSWORD" -Q "SELECT 1"`; interval 10 s, retries 12, start_period 30 s |
| `db-init` (one-shot) | same image | — | `sqlserver` healthy | exits 0 after `CREATE DATABASE spendguard` (idempotent) and creating the application login (least privilege: `db_datareader/writer/ddladmin` for Flyway role; separate runtime login with `DENY UPDATE, DELETE ON audit_event`, see [05](05-Security-and-Tenancy.md)) |
| `ml-service` | build `ml/service/Dockerfile` | internal `8000` | — | `GET /healthz` (process up) and `GET /readyz` (≥ 1 verified model loadable); interval 10 s |
| `core-api` | build `backend/Dockerfile` | internal `8081` | `db-init` completed, `ml-service` **started** (not required healthy: ML must not gate API availability) | `GET /actuator/health/readiness` (DB + Flyway done); liveness `GET /actuator/health/liveness` |
| `gateway` | build `frontend/Dockerfile` (multi-stage: Node build → nginx) | `8080` | `core-api` healthy | `wget -qO- http://localhost/healthz` |
| `minio` | `minio/minio:<pinned>` | `9000`, `9001` | — | `mc ready local` (profile `s3` only) |
| `minio-init` (profile `s3`) | `minio/mc` | — | `minio` healthy | creates bucket `spendguard-models` |

### 2.3 Startup ordering

1. `sqlserver` healthy → 2. `db-init` (exit 0) → 3. `core-api` starts, **Flyway migrates on startup** (section 2.5), becomes ready → 4. `gateway`. `ml-service` starts in parallel with the DB; `core-api` does not block on it (ML `UNAVAILABLE` is a handled state). Compose `depends_on` with `condition: service_healthy` / `service_completed_successfully`. `restart: unless-stopped` for runtime services.

### 2.4 Volumes and persistence

| Volume | Mounted at | Persists | Reset |
|---|---|---|---|
| `sqldata` (named) | `sqlserver:/var/opt/mssql` | DB data across `docker compose down/up` and restarts (AC-N04 retention check) | Only `docker compose down -v` or `reset-demo` (drop/recreate DB, R13) |
| `./models` (bind, or named `models`) | `ml-service:/models:ro`, trainer writes | Versioned artifacts (`<version>/model.joblib` + `metadata.json`) | Not touched by reset-demo |
| `minio-data` (profile `s3`) | `minio:/data` | optional | — |

`docker compose down` keeps volumes; documentation warns that `down -v` destroys data.

### 2.5 Flyway on startup

`spring.flyway.enabled=true`, locations `classpath:db/migration`, `validate-on-migrate=true`, `baseline-on-migrate=false`. Flyway runs with the **migration login** (DDL rights); the application's runtime datasource uses a **restricted login** (`spendguard_app`), configured through separate `SPRING_FLYWAY_USER/PASSWORD` and `SPRING_DATASOURCE_USERNAME/PASSWORD`. A migration failure keeps the readiness probe DOWN and the container restarts (visible in logs). Migrations are forward-only; repeatable migrations are limited to reference data (categories, currency list). The `prod` profile sets `spring.flyway.clean-disabled=true`.

### 2.6 Seed and safe reset-demo

| Command | Behaviour |
|---|---|
| `scripts/seed-demo.sh` / `.ps1` | Calls `POST /internal/demo/seed` ... or runs the CLI `java -jar core-api.jar --spring.profiles.active=demo --spendguard.seed.run=true`. Idempotent (natural keys: tenant slugs, fixed demo UUIDv5 ids). Creates 3 tenants (two comparable for isolation scenarios), users for each role, policies (HOTEL 350 CAD, MEALS 80 CAD, a future version 400), ≥ 1,000 seeded expenses for the benchmark tenant (see section 12; counted as a separate "bench" seed set) and the scenario fixtures from requirements section 7 (stable ids documented in `doc/demo-fixtures.md`). Model-driven fixtures (AC-08.8) are **selected by a script that queries real model scores** and recorded, not hard-coded. |
| `scripts/reset-demo.sh` / `.ps1` | **Drops and recreates the database** (R13), re-runs Flyway, reseeds, re-registers the models found in `./models` and re-runs the AC-08.8 fixture verification. The append-only `audit_event` is never mutated in place. **Guards (all must hold):** (a) env `SPENDGUARD_DEMO_RESET_ENABLED=true`; (b) active Spring profile is `local` or `demo`, never `prod` (the bean is `@Profile("local|demo")`; the endpoint does not exist elsewhere); (c) database name equals the configured demo DB; (d) interactive confirmation `type RESET to continue` unless `--yes` supplied. Because the database is recreated, the reset itself leaves no audit row in it; it is logged by the script. `./models` is untouched. `--full` additionally wipes the `sqldata` volume (`docker compose down -v && up`). |

**Seeded invitations (D5).** The seed creates some memberships in status `INVITED` (for the invitation redemption demo and tests). One-time tokens are printed to the **local console only** in profiles `local` and `demo` (clearly marked synthetic) and are **never logged in profile `prod`** (never in structured logs, audit JSON or metrics in any profile; the console print is a seed-script output, not a log event). `ProdProfileGuard` fails startup if the token-printing seed option is enabled under `prod`. Trusted-delivery note: in the MVP the inviting admin hands the token to the invitee, so the admin is on the token path; this is acceptable only for synthetic local demo data. Production delivery to the email owner is out of scope (see [05](05-Security-and-Tenancy.md), ADR-028). Reset-demo recreates the database, so outstanding seeded tokens are invalidated by reseeding. Tenant-admin credential reset does not exist; only the platform admin can reset credentials, which invalidates all sessions and outstanding tokens of that user.

Seed runs automatically on first start in profile `demo` when `tenant` table is empty and `SPENDGUARD_SEED_ON_START=true`.

### 2.7 Backup / restore note (demo DB)

Demo-grade only (no DR guarantee, requirements section 8):

```
# backup (container path, then copy out)
docker compose exec sqlserver /opt/mssql-tools18/bin/sqlcmd -C -S localhost -U sa -P "$MSSQL_SA_PASSWORD" \
  -Q "BACKUP DATABASE spendguard TO DISK='/var/opt/mssql/backup/spendguard.bak' WITH INIT, CHECKSUM"
docker compose cp sqlserver:/var/opt/mssql/backup/spendguard.bak ./backups/
# restore
docker compose cp ./backups/spendguard.bak sqlserver:/var/opt/mssql/backup/
docker compose exec sqlserver /opt/mssql-tools18/bin/sqlcmd -C -S localhost -U sa -P "$MSSQL_SA_PASSWORD" \
  -Q "ALTER DATABASE spendguard SET SINGLE_USER WITH ROLLBACK IMMEDIATE; RESTORE DATABASE spendguard FROM DISK='/var/opt/mssql/backup/spendguard.bak' WITH REPLACE, CHECKSUM; ALTER DATABASE spendguard SET MULTI_USER;"
```

`./backups/` is git-ignored. Backups contain only synthetic data. Restore is verified once in the quality evidence before being documented as supported.

---

## 3. Configuration and profiles

### 3.1 Spring profiles

| Profile | Purpose | DB | LLM provider | Reset endpoint | Notes |
|---|---|---|---|---|---|
| `local` | Developer on host (`bootRun`) | compose SQL Server on localhost | `fake` | allowed (with flag) | Verbose logging, pretty console logs |
| `test` | Automated tests | Testcontainers SQL Server | `fake` / WireMock | n/a | Random ports, fixed `Clock` where needed |
| `demo` | Compose default | compose SQL Server | `fake` (or `claude` if key supplied) | allowed (with flag) | Seeds data, JSON logs |
| `prod` | Reference production posture | external SQL Server | `claude` or `disabled` | **absent** | JSON logs, `Secure` cookies required, HTTPS-only, Flyway clean disabled, demo beans excluded, fails startup if `fake` provider or default passwords are configured |

Fail-fast validation: `ProdProfileGuard` refuses to start under `prod` when any of: default SA password pattern, `SPENDGUARD_DEMO_RESET_ENABLED=true`, `spendguard.llm.provider=fake`, `cookie.secure=false`.

### 3.2 Environment variable catalogue

| Variable | Service | Default (local/demo) | Secret | Description |
|---|---|---|---|---|
| `SPRING_PROFILES_ACTIVE` | core-api | `demo` | no | Profile |
| `SPRING_DATASOURCE_URL` | core-api | `jdbc:sqlserver://sqlserver:1433;databaseName=spendguard;encrypt=true;trustServerCertificate=true` | no | `trustServerCertificate` only in local/demo; prod uses a trusted cert |
| `SPRING_DATASOURCE_USERNAME` / `_PASSWORD` | core-api | `spendguard_app` / from `.env` | password yes | Runtime login (restricted) |
| `SPRING_FLYWAY_USER` / `_PASSWORD` | core-api | `spendguard_migrator` / from `.env` | password yes | DDL login |
| `MSSQL_SA_PASSWORD` | sqlserver, db-init | `.env` (dev only) | yes | Never committed except `.env.example` placeholder |
| `SPENDGUARD_ML_BASE_URL` | core-api | `http://ml-service:8000` | no | Inference endpoint |
| `SPENDGUARD_ML_CONNECT_TIMEOUT_MS` / `SPENDGUARD_ML_READ_TIMEOUT_MS` | core-api | `2000` / `10000` | no | ML client timeouts (03 section 16.1) |
| `SPENDGUARD_ML_MAX_ATTEMPTS` | core-api | `5` | no | Outbox attempts before FAILED |
| `SPENDGUARD_OUTBOX_POLL_INTERVAL_MS` | core-api | `1000` | no | Worker poll interval |
| `SPENDGUARD_LLM_PROVIDER` | core-api | `fake` | no | `fake` / `claude` / `disabled` |
| `ANTHROPIC_API_KEY` | core-api | unset | **yes** | Only for live demo; env/Docker secret; never logged |
| `SPENDGUARD_LLM_MODEL` | core-api | `claude-…` (pinned id recorded in 09) | no | Model identifier |
| `SPENDGUARD_LLM_ATTEMPT_TIMEOUT_MS` / `SPENDGUARD_LLM_PROVIDER_BUDGET_MS` / `SPENDGUARD_EXPLANATION_DEADLINE_MS` | core-api | `12000` / `28000` / `35000` | no | Provider and explanation timings (03 section 16.1) |
| `SPENDGUARD_COOKIE_SECURE` | core-api | `false` (local http) / `true` (prod) | no | Session cookie `Secure` flag |
| `SPENDGUARD_SESSION_TIMEOUT` | core-api | `PT30M` | no | Idle timeout |
| `SPENDGUARD_DEMO_RESET_ENABLED` | core-api | `false` | no | Guard for reset-demo |
| `SPENDGUARD_SEED_ON_START` | core-api | `true` in demo | no | Seed when empty |
| `SPENDGUARD_BOOTSTRAP_ADMIN_EMAIL` / `_PASSWORD` | core-api | demo values | password yes | Initial platform admin (prod: supplied via secret, rotated) |
| `SPENDGUARD_MODEL_DIR` | ml-service | `/models` | no | Artifact directory |
| `SPENDGUARD_ARTIFACT_STORE` | ml-service | `file` | no | `file` or `s3` |
| `S3_ENDPOINT`, `S3_BUCKET`, `S3_ACCESS_KEY`, `S3_SECRET_KEY` | ml-service, trainer | MinIO dev values | key/secret yes | Optional store |
| `LOG_LEVEL`, `LOG_FORMAT` | all | `INFO`, `json` | no | |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | core-api, ml-service | unset | no | Optional tracing export |
| `VITE_APP_VERSION` | frontend build | git sha | no | Only non-secret build arg |

### 3.3 Secrets handling

- Defaults need **no LLM key**: `fake` is a deterministic, labelled test provider (UI shows "provider: fake (test)"); `disabled` returns `UNAVAILABLE`. The live `claude` provider activates only when both `SPENDGUARD_LLM_PROVIDER=claude` and `ANTHROPIC_API_KEY` are present; missing key with `claude` selected degrades to `UNAVAILABLE` (AC-09.6) rather than failing startup.
- `deploy/.env` is git-ignored; `deploy/.env.example` holds placeholders. Compose supports Docker `secrets:` files (`/run/secrets/anthropic_api_key`) via `SPRING_CONFIG_IMPORT=optional:configtree:/run/secrets/`. Kubernetes: `Secret` objects.
- The SPA bundle contains no secrets; the API key exists only in `core-api` memory. Log redaction filter masks `Authorization`, `Cookie`, `X-CSRF-TOKEN`, `x-api-key`, strings matching `sk-ant-…`. Gitleaks gate in CI (section 7, AC-09.9, AC-N01).
- Documented transport expectations (NFR-01): TLS terminated at the gateway/ingress in any non-local deployment (`Strict-Transport-Security`, `Secure` cookie); internal hops use the private network; SQL Server `encrypt=true`.

---

## 4. Dockerfiles

General rules: multi-stage builds; base images **pinned by tag and digest** (digests updated by Dependabot/Renovate); non-root runtime user (UID 10001); read-only root filesystem where practical (`read_only: true` + `tmpfs: /tmp`); no build tools in runtime image; `HEALTHCHECK` declared; `.dockerignore` excludes `.git`, `node_modules`, `build`, `.venv`, `models/`, `.env`.

| Image | Build stage | Runtime stage | Notes |
|---|---|---|---|
| `spendguard/core-api` | `eclipse-temurin:21-jdk-jammy@sha256:…` + Gradle wrapper (`./gradlew :backend:bootJar -x test`, dependency layer cached) | `eclipse-temurin:21-jre-jammy@sha256:…`, Spring Boot layered jar (`java -Djarmode=layertools extract`), `USER 10001`, `JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=75` | Exposes 8081; no secrets baked in |
| `spendguard/ml-service` | `python:3.12-slim@sha256:…` + `uv` to build a locked venv (`uv sync --frozen --no-dev`) | `python:3.12-slim@sha256:…` copy venv only, `USER 10001`, `uvicorn service.main:app --host 0.0.0.0 --port 8000` | Includes `spendguard_features`; models **not** baked in (mounted volume / S3) |
| `spendguard/web` (gateway) | `node:22-alpine@sha256:…` `npm ci && npm run build` | `nginxinc/nginx-unprivileged:1.27-alpine@sha256:…` (non-root, port 8080 internal) with `nginx.conf` (static, `/api` proxy, security headers, gzip, SPA fallback, `/healthz`) | One image serves SPA + proxy |
| `spendguard/trainer` (optional, CI) | same as ml-service plus `[train]` extras | — | Used for train-smoke |

### 4.1 Image tagging

`ghcr.io/<owner>/spendguard-<component>:<tag>` where tags are: `sha-<git-short-sha>` (always, immutable), `vX.Y.Z` (release tags), `main` (moving, latest successful main), never `latest` for deployment manifests. OCI labels: `org.opencontainers.image.revision`, `source`, `created`, `version`. Model artifacts are versioned independently (`iforest-2026.11.1`) and recorded in the `model_version` table, not in image tags.

### 4.2 nginx gateway essentials

`location /api/ { proxy_pass http://core-api:8081; proxy_set_header X-Correlation-Id $request_id (if absent); proxy_set_header X-Forwarded-Proto $scheme; proxy_read_timeout 75s; proxy_send_timeout 75s; proxy_connect_timeout 5s; }` (values owned by [03 section 16.1](03-Backend-Component-Design.md): at least 2x over the 35 s explanation deadline; the SPA waits 90 s for explanations so it sees the gateway 504 first) `location / { try_files $uri /index.html; }` with headers `Content-Security-Policy`, `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`, `Permissions-Policy`, `X-Frame-Options: DENY`, and `Cache-Control: no-store` for `/api/`. The core-api trusts `X-Forwarded-*` only from the gateway network (`server.forward-headers-strategy=framework` and network isolation).

---

## 5. CI/CD (GitHub Actions)

### 5.1 Workflow overview

```mermaid
flowchart LR
    PR[Push / PR] --> B[backend]
    PR --> F[frontend]
    PR --> M[ml]
    PR --> L[llm-eval]
    PR --> S[secret-scan + dependency-scan]
    B & F & M & L --> I[images: build]
    I --> T[trivy scan]
    I --> E[e2e Playwright vs compose]
    T & E & S --> G{{gate: all required checks green}}
    G -->|main + tag| P[push images to GHCR]
    G --> R[upload reports / evidence artifacts]
```

Triggers: `pull_request`, `push` to `main`, tags `v*`, and a nightly `schedule` for the slower suites (full e2e, dependency scan, optional benchmark smoke). `concurrency` cancels superseded PR runs. Default `permissions: contents: read`; `packages: write` only in the publish job. Actions are pinned by SHA. All runs on `ubuntu-24.04` clean runners (AC-N04).

### 5.2 Jobs

| Job | Steps | Evidence artifacts |
|---|---|---|
| `backend` | setup JDK 21 (Gradle toolchain), Gradle cache; `./gradlew spotlessCheck test` (unit + slice + ArchUnit/Modulith verification); `./gradlew integrationTest` using **Testcontainers SQL Server** (`mcr.microsoft.com/mssql/server:2022` pulled on runner; includes the **required `OutboxClaimRcsiIT` gate**, see 5.2a; Docker available on GitHub runners; reuse container across test classes via singleton); JaCoCo report; OWASP dependency-check or `gradle dependencyCheckAnalyze` (nightly) | JUnit XML, JaCoCo HTML, test report HTML |
| `frontend` | Node 22, `npm ci`; `npm run lint`; `npm run typecheck` (`tsc --noEmit`); `npm test -- --coverage` (Vitest + RTL + MSW + axe); `npm run build`; `npm audit --omit=dev --audit-level=high` | Vitest/Coverage reports, build size summary |
| `ml` | `uv sync --frozen`; `ruff check`, `ruff format --check`, `mypy`; `pytest` (feature parity, determinism, service contract); **train-smoke**: `datagen --seed 1 --n-records 2000 --tenants 3` + `train --smoke` + `evaluate` producing metadata and a SHA-256 integrity file, asserting artifact load via the service; full 10 000-record training run is nightly/manual | pytest XML, smoke evaluation report (labelled SYNTHETIC), model metadata |
| `llm-eval` | Run backend test task `llmEvalTest` with `provider=fake` (deterministic doubles) over the ≥ 12-case suite (AC-09.8); a separate **manual** (`workflow_dispatch`) `llm-live-eval` job uses a repository secret `ANTHROPIC_API_KEY`, runs only against synthetic fixtures, never on fork PRs, and uploads a separate report | `llm-eval-report.json/html` (fake), `llm-live-report` (manual) |
| `images` | `docker buildx` build of core-api, ml-service, web; layer cache via `type=gha`; load locally for later jobs | image digests list |
| `trivy` | `aquasecurity/trivy-action` on each image: fail on `CRITICAL,HIGH` with `ignore-unfixed: true`; also `trivy fs` for config/IaC (Dockerfiles, k8s manifests); SARIF uploaded | SARIF, trivy report |
| `secret-scan` | `gitleaks/gitleaks-action` over full history with repo `.gitleaks.toml` allowlist for documented placeholders | gitleaks report |
| `e2e` | `docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.ci.yml up -d --wait` (images from this run, fake LLM, seeded demo, trained smoke model in `models/`); `npx playwright test` (Chromium) with axe checks; stop with logs collected | Playwright HTML report, traces, videos on failure, screenshots of demo scenarios, `docker compose logs` |
| `publish` (main/tag only) | login GHCR, push images with tags per 4.1, attach SBOM (`syft`) | SBOM, image digests |
| `kind-smoke` (optional, nightly/manual) | only when k8s manifests exist; see section 9 | kubectl outputs |
| `benchmark-smoke` (optional) | reduced k6 run for regression, **not** the official benchmark | k6 summary |

### 5.2a Required gate: outbox claim on SQL Server 2022 with RCSI (D2, SG-002)

The `backend` job must run the outbox claim test class (`OutboxClaimRcsiIT`, planned, see [13](13-Testing-Strategy-and-Traceability.md)) against **Testcontainers SQL Server 2022** with `READ_COMMITTED_SNAPSHOT` asserted ON first (`SELECT is_read_committed_snapshot_on FROM sys.databases WHERE name = DB_NAME()` must return 1, otherwise the test fails). The test runs the production claim SQL (`WITH (UPDLOCK, READPAST, READCOMMITTEDLOCK)`, no `ROWLOCK`, only due `PENDING` rows) and the lock-protocol tests for the revision lock (D1). It is a **required status check**: a skipped or excluded test fails the job (the job asserts that the test report contains the class with zero skips). Status: **implementation verification pending** (the design is resolved; no run has been performed). If the gate fails, the documented fallback (`UPDLOCK, READCOMMITTEDLOCK` without `READPAST`) is adopted and the design docs updated.

Required status checks for merge: `backend`, `frontend`, `ml`, `llm-eval`, `trivy`, `secret-scan`, `e2e` (the RCSI outbox claim gate is part of `backend`). Test results are aggregated into a single `evidence` artifact consumed by the final acceptance review ([13](13-Testing-Strategy-and-Traceability.md)).

### 5.3 Reproducible clean-checkout check (AC-N04)

A nightly job `readme-verify` executes the README commands literally (scripted from a fenced block) on a clean runner: build, `up --wait`, seed, run primary demo flow (Playwright smoke), `docker compose restart`, assert data retained, `docker compose down` / `up` to assert volume persistence. Manual verification record template is in [13](13-Testing-Strategy-and-Traceability.md).

---

## 6. Optional artifact store: S3 / MinIO

Default is a bind-mounted `./models` directory. With `SPENDGUARD_ARTIFACT_STORE=s3`, the ml-service and trainer use the S3 API against MinIO (compose profile `s3`) or AWS S3.

| Aspect | Design |
|---|---|
| Layout | `s3://spendguard-models/<version>/model.joblib`, `metadata.json`, `evaluation.json`, `SHA256SUMS` |
| Integrity | Same SHA-256 verification against `model_version.sha256` on load; mismatch → model rejected, inference `UNAVAILABLE` with `MODEL_ARTIFACT_INVALID` (AC-07.7, AC-08.4) |
| Access | ml-service read-only credentials; trainer write credentials; immutable objects (no overwrite; bucket versioning on) |
| Claim rule | "Uses S3/AWS" may be claimed only for MinIO as "S3-compatible, verified locally"; AWS S3 requires a recorded run with real bucket (redacted evidence). Until then documentation states "S3 API supported, verified against MinIO only" or "not implemented". |

---

## 7. Dependency, container and secret scanning

- `gitleaks` on every push (history on main, diff on PRs); pre-commit hook documented but not required.
- Dependabot (or Renovate) for Gradle, npm, uv/pip, Dockerfiles and GitHub Actions; weekly.
- Trivy image and filesystem scans (section 5.2). Findings above threshold block merge; accepted risks are recorded with expiry in `.trivyignore` with justification comments.
- `npm audit`, `pip-audit` (`uv run pip-audit`) and OWASP dependency-check (nightly).
- SBOM generation with Syft attached to releases.

---

## 8. Observability

### 8.1 Structured logs

JSON lines on stdout (Logback with `logstash-logback-encoder` in core-api; `structlog`/`python-json-logger` in ml-service; nginx `log_format json`). Mandatory fields:

| Field | Description |
|---|---|
| `timestamp` (UTC ISO-8601), `level`, `service` (`core-api`/`ml-service`/`gateway`), `version`, `logger`, `message` | Base |
| `correlation_id` | `X-Correlation-Id` (generated by SPA per user action or by gateway/core-api if absent; sanitised to `[A-Za-z0-9-]{8,64}`) |
| `request_id`, `http_method`, `http_route` (template, not raw URL), `http_status`, `duration_ms` | Request |
| `tenant_id` | Present for tenant-scoped requests (UUID only; no names) |
| `actor_id` (user UUID), `actor_type` | No email, no name |
| `expense_id`, `revision_no`, `assessment_id`, `ml_attempt_id`, `explanation_id`, `outbox_task_id` | Workflow identifiers where applicable |
| `event` | Stable event name, e.g. `ml.inference.failed`, `llm.generate.succeeded`, `outbox.task.retry`, `submission.accepted` |
| `error_code` | Same stable `code` as problem+json and `ml_inference_attempt.error_code` |
| `model_version`, `provider`, `llm_model_id`, `latency_ms` | For ML/LLM events |

Never logged: request/response bodies, expense description/merchant text, prompts, LLM outputs, evidence JSON, passwords, cookies, CSRF tokens, API keys, full IBAN/PAN-like strings (AC-11.5, AC-09.9, NFR-03). A unit test asserts redaction; a CI grep test checks logs of the e2e run for the seeded secret sentinel values and for the seeded "description" strings.

### 8.2 Correlation id propagation

```mermaid
sequenceDiagram
    participant SPA
    participant GW as Gateway
    participant API as Core API
    participant OB as Outbox worker
    participant ML as ML service
    SPA->>GW: X-Correlation-Id: c-123
    GW->>API: same header (generate if missing)
    API->>API: MDC correlation_id=c-123, stored on audit_event and outbox_task.correlation_id
    API-->>SPA: header echoed + in problem+json
    OB->>OB: restore MDC from outbox_task.correlation_id
    OB->>ML: X-Correlation-Id: c-123 + attempt id
    ML-->>OB: response / error (logged with c-123)
```

The outbox row persists the originating correlation id so asynchronous ML work remains linked to the submission request. Spring Micrometer Tracing (W3C `traceparent`) may be added; when `OTEL_EXPORTER_OTLP_ENDPOINT` is set, traces export to an optional collector (not required, no verification claimed).

### 8.3 Health and metrics

- Core API Actuator exposed on a **management port 8082** not routed through the gateway: `/actuator/health` (liveness/readiness groups: `db`, `flyway`, `outbox` indicator = oldest due task age below threshold; ML and LLM health are reported as **informational** components and never make the API unready), `/actuator/prometheus`, `/actuator/info` (build, git sha).
- ML service: `/healthz`, `/readyz`, `/metrics` (`prometheus-client`).
- Prometheus/Grafana are an **optional compose profile (`observability`)** with a provisioned dashboard JSON; not required for acceptance. Business monitoring (FR-10) does not depend on Prometheus: it is computed from the DB rows `ml_inference_attempt`, `ml_assessment`, `review_feedback` (ADR-020, reconcilable per AC-10.4).

### 8.4 Key custom metrics (Micrometer)

| Metric | Type | Tags | Purpose |
|---|---|---|---|
| `spendguard_ml_inference_seconds` | Timer (histogram, p50/p95/p99) | `model_version`, `outcome` | Inference latency (NFR-03) |
| `spendguard_ml_inference_total` | Counter | `model_version`, `outcome` (`success`/`failure`/`timeout`/`unavailable`), `error_code` | Failures vs success (AC-10.5) |
| `spendguard_llm_request_seconds` | Timer | `provider`, `outcome` | LLM latency, separated from request latency |
| `spendguard_llm_requests_total` | Counter | `provider`, `outcome` (`generated`/`withheld`/`unavailable`), `reason` | Validation failures, rate limits |
| `spendguard_outbox_pending` | Gauge | `type` | Backlog |
| `spendguard_outbox_oldest_age_seconds` | Gauge | `type` | **Outbox lag**; alert if > 60 s |
| `spendguard_outbox_attempts_total` | Counter | `type`, `outcome` | Retries |
| `spendguard_submission_seconds` | Timer | `outcome` | Submit transaction latency |
| `spendguard_conflicts_total` | Counter | `kind` (`stale_version`,`idempotent_replay`) | Concurrency behaviour |
| `spendguard_authz_denied_total` | Counter | `reason` (`unauthenticated`,`forbidden`,`tenant_suspended`,`not_found_scope`) | Security signals (no tenant ids as labels to avoid cardinality) |
| Standard | — | — | `http.server.requests`, JVM, HikariCP, `jdbc` |

### 8.6 Operational notes (D6, D15)

- **Live LLM billing and duplicate provider calls (D6).** Explanation requests have no idempotency key. Duplicates are absorbed by the snapshot-hash cache and in-process single-flight, but client retries, multiple core-api instances or a crash between provider response and persistence can cause **duplicate provider calls and therefore duplicate billing** with the live `claude` provider. Mitigations: egress allowlist (ADR-024), per-provider timeouts with no retry storms, `spendguard_llm_requests_total` and token counters for cost monitoring, a provider-side spend limit on the API key, `fake` as default. This is a documented, accepted limitation.
- **Tenant suspension and workers (D15).** Suspension blocks subsequent protected **user** operations only. Already accepted background ML work (outbox tasks and in-flight attempts) completes and writes its result; nothing is deleted; results become readable after reactivation. Operators should therefore expect `ml_assessment` and `audit_event` rows to appear for suspended tenants. In-flight LLM requests are re-checked at persistence: on suspension, revoked membership or lost permission the output is discarded and the row is stored `UNAVAILABLE` (`ACCESS_REVOKED_DURING_GENERATION`); a metric label `reason` records it.

Tenant id and expense id are **never** metric labels (cardinality, privacy); they appear in logs and DB rows.

### 8.5 Tracing a dependency failure to an expense assessment (AC-N03)

Procedure, demonstrable with the "ML unavailable" scenario (stop `ml-service`):

1. Submit an expense; response includes `correlationId` and `mlAssessment.status=PENDING`.
2. `ml_inference_attempt` rows record each try: `attempt_no`, `started_at`, `latency_ms`, `error_code` (`ML_TIMEOUT`, `ML_CONNECTION_REFUSED`, `MODEL_ARTIFACT_INVALID`, …), `correlation_id`; after max attempts `ml_assessment.status=FAILED|UNAVAILABLE`.
3. Logs: `jq 'select(.correlation_id=="c-123")'` over core-api logs shows `submission.accepted` → `outbox.task.retry` × n → `ml.inference.failed` with the `ml_assessment`/`expense_id`/`revision_no`.
4. Audit trail: `audit_event` rows (`ML_ASSESSMENT_FAILED`) with the same correlation id and the assessment reference.
5. UI: the ML panel shows the error code and Retry; monitoring dashboard counts a failed attempt (not success).
6. Metrics: `spendguard_ml_inference_total{outcome="failure"}` and `spendguard_outbox_oldest_age_seconds` spike. The same chain is automated in an integration test and an e2e test ([13](13-Testing-Strategy-and-Traceability.md)).

---

## 9. Optional Kubernetes (kind)

Location: `deploy/k8s/` (Kustomize base + `overlays/kind`): `Namespace`, `Deployment`+`Service` for core-api, ml-service, web; `StatefulSet` + PVC for SQL Server (single replica, demo only); `ConfigMap`/`Secret` from the env catalogue; `Ingress` (ingress-nginx on kind) with TLS secret for local self-signed cert; readiness/liveness probes mirroring section 2.2; resource requests/limits; `securityContext` (runAsNonRoot, readOnlyRootFilesystem, drop ALL caps); `NetworkPolicy` allowing gateway→api→(db, ml); models via PVC or init container; a `Job` for db-init/seed.

**What must be demonstrated before claiming Kubernetes** (otherwise the docs say "manifests provided, not verified"):

1. `kind create cluster` + `kubectl apply -k deploy/k8s/overlays/kind` completes from a clean machine/runner (CI job `kind-smoke` or recorded session).
2. All pods Ready; Flyway migration succeeded; `kubectl get pods` output stored.
3. The primary demo workflow works through the ingress (Playwright run against the kind URL or recorded manual run), including an ML-pending to succeeded transition.
4. Pod restart (`kubectl rollout restart deployment/core-api`) preserves data; PVC retains the DB after SQL Server pod deletion.
5. Secrets are Kubernetes `Secret`s, not in manifests; `trivy config` passes on the manifests.
6. Evidence (logs, screenshots, CI run link) filed in `doc/evidence/k8s/`. Anything not shown is listed as "not verified" in the final review (requirements section 9.9).

Production-grade items such as HA SQL Server, HPA, service mesh and managed cloud are explicitly out of scope.

---

## 10. Benchmark plan (NFR-03, AC-N03)

### 10.1 Tool decision

**k6** (Grafana k6, run as container `grafana/k6:<pinned>`). Rationale over Gatling: single static binary, JavaScript scenarios that the full-stack developer already reads, native `thresholds` (pre-declared pass/fail targets), per-scenario `executors` and tags, JSON/summary export, trivially runnable in compose/CI without a JVM build; Gatling adds a second Scala/Java build and heavier setup for no benefit at this scale. Trade-off: no built-in HTML report (we generate Markdown from `--summary-export` JSON with `scripts/benchmark/report.py`).

### 10.2 Environment and dataset

- Stated machine recorded automatically in the report: CPU model/cores, RAM, OS, Docker Desktop version and resource allocation, disk type, container versions, git sha, model version, run date. Benchmark run on the same machine as the stack (loopback) — limitation stated; `k6` container limited to 1 CPU so the load generator does not starve the SUT; no other heavy apps running.
- Dataset: `scripts/seed-benchmark.sh` loads a reproducible seed (`--seed 20261125`) of **≥ 1,000 expenses** (target 5,000 in the benchmark tenant, ≥ 1,000 in SUBMITTED status for the queue; mixed categories, with ~100 users, assessments incl. ML SUCCEEDED, plus drafts), synthetic. Dataset size and counts are recorded in the report. Warm-up of 30 s discarded.

### 10.3 Scenarios (measured separately, each with its own k6 scenario/tags/thresholds)

| ID | Scenario | Operation | Load profile | Notes |
|---|---|---|---|---|
| B1 | Review list | `GET /tenants/{t}/review/queue?status=SUBMITTED&page=…` with filters | constant arrival 20 req/s, 2 min; also 10 VUs closed model | Auth as reviewer; session reused |
| B2 | Expense detail | `GET .../expenses/{id}` (with revision + assessments + evidence summary) for random seeded ids | 20 req/s, 2 min | Excludes LLM endpoint |
| B3 | Submission | `POST .../expenses/{id}/submit` of pre-created drafts (Idempotency-Key per request) | ramping 1→10 req/s, 2 min (≥ 600 pre-created drafts) | Measures synchronous path only: validation, policy, duplicate, persist, audit, outbox insert; ML is **not** in the response path |
| B4 | ML inference | (a) direct `POST ml-service /v1/score` with realistic evidence bundle (service latency), and (b) end-to-end submit→`ml_assessment SUCCEEDED` lag (outbox worker + inference) | (a) 10 VUs 2 min; (b) 100 submissions at 2 req/s | Separate from B3; lag read from DB timestamps |
| B5 | LLM explanation | `POST .../explanations` with `provider=fake` (measures our pipeline: evidence snapshot, validation, persistence) | 5 req/s, 1 min | **Reported separately.** Live Claude latency measured only in a distinct small run (≥ 10 requests, synthetic data) with sample size stated; never merged into B1-B4 |

### 10.4 Pre-declared targets (stated before running; no production SLA)

Targets are for the stated laptop-class machine (e.g. 8 vCPU, 16 GB) and committed to git (`doc/benchmark/targets.md`) **before** the first official run; results are reported honestly even when missed.

| Scenario | p95 target | Error rate target |
|---|---|---|
| B1 Review list | ≤ 300 ms | < 0.5 % |
| B2 Expense detail | ≤ 300 ms | < 0.5 % |
| B3 Submission (synchronous) | ≤ 600 ms | < 0.5 % |
| B4a ML service direct | ≤ 150 ms | < 1 % |
| B4b submit→ML complete lag | p95 ≤ 5 s | < 1 % failed |
| B5 LLM pipeline with fake provider | ≤ 500 ms | < 1 % |

Errors counted: non-2xx (except expected 409 idempotent replay if tested), timeouts, assertion failures (`check()`), not "successful but wrong".

### 10.5 Execution

`scripts/benchmark/run.sh` (and `.ps1`): `reset-demo --full` → `seed-benchmark` → warm-up → k6 scenarios sequentially (never concurrently) → collects `docker stats` sampling (CPU/mem per container every 5 s), Actuator metrics, DB wait stats (top waits), slow-query log → `report.py` → `doc/benchmark/report-<date>.md` and raw JSON.

### 10.6 Report template

```
# Benchmark report <date>
Environment: <CPU/RAM/OS/Docker allocation/versions/git sha/model version/LLM provider>
Dataset: <N expenses, tenants, users, seed, class balance>  (synthetic)
Method: tool k6 <version>; warm-up; executor; duration; VUs/arrival rate; pre-declared targets file hash
| Scenario | Requests | Concurrency / rate | p50 | p95 | p99 | Error rate | Target (p95/err) | Met? |
Known bottlenecks (evidence: CPU/mem/DB waits/queries):
Anomalies, retries, excluded samples (with reasons):
Limitations: single machine, loopback, no production SLA claimed, fake LLM unless stated, synthetic data
Reproduce: commands + commit
```

---

## 11. Release and environment promotion (lightweight)

`main` is always deployable to the compose/demo path. Tag `vX.Y.Z` triggers publish. No environment other than local/CI is operated by this project; "prod" profile is a reference posture validated by startup guard tests, not a claim of a hosted production.

---

## 12. Open points / assumptions

1. **Internal paths** (e.g. `/internal/demo/seed`) are assumptions to align with [10](10-API-Specification.md). Ports are fixed by R14 (gateway 8080 host-published, core-api 8081, management/actuator 8082 internal, ml-service 8000 internal with bearer token `ML_SERVICE_TOKEN`); Actuator stays on 8082, off the gateway.
2. **reset-demo recreation (R13).** Drop-and-recreate needs a login with `CREATE/DROP DATABASE` rights, available only in `local`/`demo` (a dedicated demo admin login configured in those profiles); not provisioned in `prod`.
3. **Seed mechanism** (CLI runner vs. internal endpoint) is a backend design choice; the doc requires only idempotency and guards.
4. **ML service not a startup dependency of core-api** (deliberate, supports AC-08.4); e2e waits for readiness of both.
5. **Benchmark targets** are initial guesses to be committed before the first run; they are not SLAs and may be revised **before** (not after) measuring.
6. **Testcontainers SQL Server in CI** requires accepting the MSSQL EULA (`accept_eula.txt` / `withAcceptLicense()`); runner memory (7 GB on standard runners) is sufficient for one shared container.
7. **Observability stack** (Prometheus/Grafana/OTel) is optional; no claim of verified distributed tracing unless exercised.
8. **SG-002 verification pending.** The outbox claim hints are design-resolved but unverified on a real SQL Server 2022 with RCSI; the 5.2a gate is the acceptance test. The same applies to the revision lock behaviour (D1).
9. **Invitation token delivery** is by the inviting admin (trusted delivery, synthetic demo). Production email delivery is not designed.
10. The exact pinned image digests and the Claude model id are filled at implementation time and recorded in [09](09-LLM-Explanation-Design.md).

---

## Change log 1.0-rc1

| Id | Sections changed |
|---|---|
| D2 / SG-002 | 5.2 (backend job), new 5.2a required RCSI gate, required checks list, 12 open point 8 |
| D5 / SG-005 | 2.6 seeded invitations, trusted delivery, credential reset note, 12 open point 9 |
| D6 / SG-006 | new 8.6 (duplicate provider calls, billing) |
| D15 / SG-015 | new 8.6 (suspension and workers) |
| D1 / SG-001 | 5.2a (lock-protocol tests in the required gate) |
| Header | Status and version set to 1.0-rc1 (candidate baseline) |
| Consistency pass | No stale names found (checked invitations, idempotency, ML paths, monitoring names); no content change |

**1.0:** C1/C2/C3 baseline corrections. C2: gateway `/api/` timeouts 75 s / 75 s / 5 s; ML and LLM timing variables aligned to 03 16.1.
