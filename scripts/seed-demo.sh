#!/usr/bin/env bash
# Idempotent demo seed through the gateway (Doc/12 2.6). Needs the stack up (docker compose ... up -d --wait) and scripts/train-model.sh done.
set -euo pipefail
cd "$(dirname "$0")/.."
PY=; for c in python3 python py; do "$c" -c "" >/dev/null 2>&1 && PY=$c && break; done  # a Windows Store stub can exist without working
[ -n "$PY" ] || { echo "Python 3 not found"; exit 1; }
exec "$PY" scripts/seed_demo.py "$@"
