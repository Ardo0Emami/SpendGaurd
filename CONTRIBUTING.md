# SpendGuard AI — Engineering Conventions

Design authority: `Doc/` (Design Baseline 1.0). Requirements (`Doc/SpendGuard_AI_Requirements.md`) win; then `Doc/01-Architecture-Overview.md` §12; then the owning document per 01 §12.1. Implementation checklist: `Doc/15-Implementation-Checklist.md`.

## Layout

| Path | Content |
|---|---|
| `backend/` | Core API — Java 21, Spring Boot 3.3, Gradle (Kotlin DSL, wrapper, version catalog `gradle/libs.versions.toml`), package root `ai.spendguard` with one package per module (`platform`, `identity`, `policy`, `expense`, `assessment`, `review`, `explanation`, `modelregistry`, `monitoring`, `audit`, `shared`) |
| `frontend/` | React 18 + TypeScript + Vite + Redux Toolkit/RTK Query + MUI; `package-lock.json` committed |
| `ml/` | Python 3.12 (container) / ≥3.12 locally; `spendguard_features/`, `datagen/`, `training/`, `service/`; pinned `requirements*.txt` (generated lock) |
| `deploy/` | `docker-compose.yml`, nginx config, Dockerfiles live next to their component |
| `e2e/` | Playwright end-to-end tests (run against the Compose stack through the gateway) |
| `scripts/` | seed, reset-demo, benchmark helpers |
| `Doc/evidence/` | Generated reports committed at milestones (test summaries, ML report, benchmark) |

## Fixed technical choices

- Ports: gateway 8080 (host), core-api 8081, actuator 8082 (internal), ml-service 8000 (internal, `Authorization: Bearer $ML_SERVICE_TOKEN`).
- Database: SQL Server 2022 (`mcr.microsoft.com/mssql/server:2022-latest`), `READ_COMMITTED_SNAPSHOT ON`. Integration tests use **Testcontainers with the real image**; never H2/SQLite. Every DB integration test suite asserts `is_read_committed_snapshot_on = 1`.
- Migrations: Flyway (`backend/src/main/resources/db/migration`), naming per 04 §9.
- Money: `DECIMAL(19,4)` / `BigDecimal` / JSON strings. IDs: UUIDv7 generated in the app.
- Errors: RFC 9457 `application/problem+json` with `code` from Doc/10 §2.
- LLM provider default `fake` (deterministic, labelled); `claude` adapter via Anthropic Java SDK, model configurable; `disabled`.
- Secrets only via environment (`.env` is git-ignored; `.env.example` documents keys).

## Working rules

- Tests accompany behaviour; no mocked business behaviour in the finished app; no hard-coded scores.
- Never weaken or skip a required test to get green; fix the cause or report it.
- Local network: npm may need `--registry=https://registry.npmjs.org/ --proxy=null --https-proxy=null` on this workstation (a global npm proxy is configured).
- Commits: coherent milestones with conventional-commit subjects.
