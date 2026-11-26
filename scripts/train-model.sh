#!/usr/bin/env bash
# Generates the synthetic dataset and trains the demo model into ml/artifacts/ IF the artifact is missing (idempotent).
# Needs Python >= 3.12 (uses ml/.venv when present, else creates it). Usage: scripts/train-model.sh [--force]
set -euo pipefail
cd "$(dirname "$0")/../ml"
VERSION_TAG=2026.11.1; ART="artifacts/hgb-$VERSION_TAG/model.joblib"
if [ -f "$ART" ] && [ "${1:-}" != "--force" ]; then echo "model artifact present: ml/$ART (use --force to retrain)"; exit 0; fi
if [ ! -d .venv ]; then python -m venv .venv; fi
PY=.venv/Scripts/python; [ -x "$PY" ] || PY=.venv/bin/python
"$PY" -m pip install -q -r requirements-dev.txt && "$PY" -m pip install -q -e .
"$PY" -m datagen.generate --seed 42 --out data/generated/sg-synth-1-s42
"$PY" -m training run --dataset data/generated/sg-synth-1-s42 --seed 7 --out runs/sg-synth-1-s42-r7 --artifacts artifacts --version-tag "$VERSION_TAG"
test -f "$ART" && echo "trained: ml/$ART"
