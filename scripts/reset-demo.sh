#!/usr/bin/env bash
# Drops and recreates the demo database, re-runs Flyway (core-api start) and reseeds (Doc/12 2.6, R13).
# Refuses unless: SPENDGUARD_DEMO_RESET_ENABLED=true, profile is local|demo, DB_NAME is the configured demo DB, and you type RESET (or pass --yes).
# The model artifacts (ml/artifacts) and the sqldata volume layout are untouched; --full also wipes the sqldata volume.
set -euo pipefail
export MSYS_NO_PATHCONV=1   # Git Bash on Windows must not rewrite the container paths below
cd "$(dirname "$0")/.."
ENV_FILE=".env"; [ -f "$ENV_FILE" ] || { echo "no .env (copy .env.example)"; exit 1; }
set -a; . "$ENV_FILE"; set +a
YES=0; FULL=0
for a in "$@"; do case "$a" in --yes) YES=1;; --full) FULL=1;; esac; done
DC="docker compose --env-file $ENV_FILE -f deploy/docker-compose.yml"
PROFILE="${SPRING_PROFILES_ACTIVE:-demo}"; DB="${DB_NAME:-spendguard}"
[ "${SPENDGUARD_DEMO_RESET_ENABLED:-false}" = "true" ] || { echo "REFUSED: set SPENDGUARD_DEMO_RESET_ENABLED=true in .env to allow a reset"; exit 2; }
case "$PROFILE" in local|demo) ;; *) echo "REFUSED: profile '$PROFILE' is not local or demo"; exit 2;; esac
[ "$DB" = "spendguard" ] || { echo "REFUSED: DB_NAME '$DB' is not the demo database 'spendguard'"; exit 2; }
if [ "$YES" != 1 ]; then read -r -p "This DROPS database '$DB' and all its data. Type RESET to continue: " ans; [ "$ans" = "RESET" ] || { echo "aborted"; exit 1; }; fi
echo "[reset] $(date -u +%FT%TZ) reset of '$DB' requested (profile $PROFILE)"   # the reset itself leaves no audit row: it is logged here
if [ "$FULL" = 1 ]; then
  $DC down -v
  $DC up -d --build --wait
else
  $DC stop gateway core-api
  $DC up -d --wait sqlserver
  $DC exec -T sqlserver /opt/mssql-tools18/bin/sqlcmd -C -S localhost -U sa -P "$MSSQL_SA_PASSWORD" -b \
    -Q "IF DB_ID(N'$DB') IS NOT NULL BEGIN ALTER DATABASE [$DB] SET SINGLE_USER WITH ROLLBACK IMMEDIATE; DROP DATABASE [$DB]; END"
  $DC up -d --force-recreate db-init
  $DC up -d --wait core-api gateway
fi
bash scripts/seed-demo.sh
