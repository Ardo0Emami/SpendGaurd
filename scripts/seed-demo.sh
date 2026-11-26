#!/usr/bin/env bash
# Idempotent demo seed through the gateway (Doc/12 2.6). Needs the stack up (docker compose ... up -d --wait) and scripts/train-model.sh done.
set -euo pipefail
cd "$(dirname "$0")/.."
PY=python3; command -v "$PY" >/dev/null 2>&1 || PY=python
exec "$PY" scripts/seed_demo.py "$@"
