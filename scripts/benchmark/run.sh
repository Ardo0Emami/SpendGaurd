#!/usr/bin/env bash
# Benchmark runner (12 section 10.5). Needs the stack up + seeded, core-api started with deploy/docker-compose.bench.yml, grafana/k6 image loaded.
# Usage: bash scripts/benchmark/run.sh <out_dir>
set -euo pipefail
cd "$(dirname "$0")/../.."
OUT=${1:-Doc/evidence/benchmark}; mkdir -p "$OUT"
export MSYS_NO_PATHCONV=1
read -r PW TENANT EMPS < <(python - <<'P'
import json,sys,os
sys.path.insert(0,"scripts"); import seed_demo as s
fx=json.load(open("e2e/.generated/demo-fixtures.json")); t=fx["tenants"]["acme-demo"]
a=s.Api("http://localhost:8080"); a.login(t["users"]["admin"],fx["password"])
e=sorted(m["email"] for m in a.items(f"/tenants/{t['id']}/memberships",size=500,status="ACTIVE") if m["email"].startswith("employee-"))[:10]
print(fx["password"],t["id"],",".join(e))
P
)
RUN_ID=$(date +%s)
echo "$RUN_ID" > "$OUT/run_id.txt"; date -u +%Y-%m-%dT%H:%M:%SZ > "$OUT/run_started_utc.txt"
( while true; do date -u +%H:%M:%S; docker stats --no-stream --format '{{.Name}} cpu={{.CPUPerc}} mem={{.MemUsage}}' | grep spendguard; sleep 5; done ) > "$OUT/docker-stats.log" 2>&1 &
SP=$!
trap 'kill $SP 2>/dev/null || true' EXIT
docker run --rm --cpus=1 -v "$PWD/scripts/benchmark:/s:ro" -v "$PWD/$OUT:/out" \
  -e BASE=http://host.docker.internal:8080 -e TENANT_ID="$TENANT" -e PASSWORD="$PW" -e EMPS="$EMPS" -e RUN_ID="$RUN_ID" -e ONLY="${ONLY:-}" \
  grafana/k6:0.54.0 run --summary-export=/out/k6-summary.json /s/bench.js 2>&1 | tee "$OUT/k6-console.txt" || true
date -u +%Y-%m-%dT%H:%M:%SZ > "$OUT/run_finished_utc.txt"
