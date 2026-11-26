# Local CI-equivalent run (2026-11-26)

Every job of `.github/workflows/ci.yml` was run locally with the same commands (Windows 11 host, Docker Desktop). **No GitHub run happened: this repository has no git remote.** These are local results, not CI results.

| CI job | Commands run locally | Result | Log |
|---|---|---|---|
| backend | `./gradlew clean build --no-daemon`; `./gradlew integrationTest --no-daemon --rerun-tasks`; `python scripts/assert_gate_reports.py backend/build/test-results/integrationTest` | unit 58/58, integration 204/204 (0 skipped), gate OK (OutboxClaimIT, RevisionLockIT, BootstrapConcurrencyIT, DuplicateApplockIT, MigrationIT all ran, 0 skipped) | `backend-build.log`, `backend-integrationTest.log`, `backend-gate.log`, `junit-summary.md` |
| llm-eval | `./gradlew llmEval --no-daemon` | 32 cases, 28 executed and passed, 4 integration-level cases marked skipped (run in `ExplanationEvalIT`) | `backend-llmEval.log`, `llm-eval-report.md` |
| frontend | `npm ci`, `run lint`, `run typecheck`, `test`, `run build`, `npm audit --omit=dev --audit-level=high` | all exit 0; 83 tests; 0 vulnerabilities (audit run with the npm proxy settings disabled because the audit endpoint is unreachable through the configured proxy) | `frontend.log` |
| ml | venv, `pip install -r requirements-dev.txt -r requirements-lint.txt`, `pip install -e .`, `ruff check .`, `pytest -q --junitxml=pytest.xml` | ruff clean; 69 passed | `ml.log`, `ml-pytest.xml` |
| images | `docker compose -f deploy/docker-compose.yml build` (core-api, ml-service, gateway), Trivy 0.58.1 `--severity CRITICAL,HIGH --ignore-unfixed` | all three images 0 findings after the fixes below | `docker-build*.log`, `trivy-image-*.txt` |
| trivy (fs/config) | Trivy `fs --scanners vuln,secret,misconfig` over the tracked and untracked-not-ignored files | exit 0 after the fixes below | `trivy-fs.txt` |
| secret-scan | gitleaks 8.21.2 `detect` over the git history | no leaks after allow-listing 7 reviewed test constants | `gitleaks.log` |
| e2e | `npx playwright test` against the rebuilt compose stack | see `e2e.log` and `../e2e/summary.md` | `e2e.log` |
| workflow lint (extra) | actionlint 1.7.4 | exit 0 | `actionlint.txt` |

## What was fixed to make the jobs pass
- Workflows: `ml/service/Dockerfile` and the `web` image did not exist; the ml job ran non-existent commands; `npm test -- --coverage` had no coverage provider; the e2e job did not train or seed. All corrected.
- Trivy core-api: 49 findings (12 critical) on Spring Boot 3.3.5 -> Spring Boot 3.5.16 plus Tomcat 10.1.62 and Jackson 2.21.7 pins; remaining exceptions are in `.trivyignore` with reasons (one Trivy version-compare false positive, one Spring Framework 7-only fix for XSLT views that core-api does not use).
- Trivy gateway/ml-service: stale OS packages (`apk upgrade`, `apt-get upgrade`); gateway now runs as non-root on port 8080 (compose maps host 8080 to container 8080); `frontend/Dockerfile` asset stage got a `USER`.
- Frontend `npm audit` high (zod): zod 3 -> 4, `@hookform/resolvers` 5, `react-router-dom` 7 (moderate advisories).
- gitleaks: seven false positives (test passwords, idempotency keys, an API-spec heading) allow-listed in `.gitleaks.toml`.
- Trivy 0.58 could not read the base layers of the gateway and ml-service images through `docker save` (`invalid tar header`, base images were loaded with crane); those two were scanned with `trivy rootfs` on the exported container filesystem instead. Same vulnerability data, different input.

## Release workflow
`.github/workflows/release.yml`: permissions `contents: read`, `packages: write` only; the only secret is the automatic `GITHUB_TOKEN`; this is stated in the file header. Publishing is **BLOCKED**: no remote, no tag push, nothing was published.
