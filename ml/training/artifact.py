"""Model artifact export: model.joblib + metadata.json (+ report.json) per 08 section 5.1."""
from __future__ import annotations

import hashlib
import json
import platform
import re
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path

import joblib
import numpy as np
import sklearn

import spendguard_features as sf
from spendguard_features.model import SEMANTICS
from spendguard_features.schema import C

VERSION_RE = re.compile(r"^(zbase|iforest|hgb)-\d{4}\.\d{1,2}\.\d{1,3}$")


def sha256_file(p: Path) -> str:
    return hashlib.sha256(Path(p).read_bytes()).hexdigest()


def libraries() -> dict:
    return {"python": platform.python_version(), "numpy": np.__version__, "scikit-learn": sklearn.__version__,
            "joblib": joblib.__version__, "spendguard_features": sf.__version__}


def git_commit() -> str:
    try:
        return subprocess.run(["git", "rev-parse", "HEAD"], capture_output=True, text=True, timeout=10,
                              cwd=Path(__file__).parent).stdout.strip() or "unknown"
    except Exception:
        return "unknown"


def export_artifact(run_dir: Path, kind: str, version: str, out_root: Path) -> Path:
    if not VERSION_RE.match(version) or not version.startswith(kind + "-"):
        raise ValueError(f"version {version!r} must match {VERSION_RE.pattern} and start with '{kind}-'")
    run_dir = Path(run_dir)
    cand = json.loads((run_dir / "candidates.json").read_text(encoding="utf-8"))[kind]
    manifest = json.loads((run_dir / "run_manifest.json").read_text(encoding="utf-8"))
    out = Path(out_root) / version
    out.mkdir(parents=True, exist_ok=True)
    joblib.dump(joblib.load(run_dir / "models" / f"{kind}.joblib"), out / "model.joblib")
    meta = {
        "artifactFormat": "sgm-1", "modelVersion": version, "modelType": kind,
        "createdAt": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"), "gitCommit": manifest["gitCommit"],
        "synthetic": True, "featureSchemaVersion": sf.FEATURE_SCHEMA_VERSION, "featureNames": list(sf.FEATURE_NAMES),
        "categories": list(sf.CATEGORIES), "constants": C.as_dict(),
        "preprocessing": {"missingHistory": "documented defaults in 08 3.3; flags features carry evidence quality",
                          "zClip": C.Z_CLIP, "madFloor": C.MAD_FLOOR,
                          "scoreNormalizer": {"zbase": "min(|z|/10, 1)", "iforest": "empirical CDF of training raw scores (1001-point quantile table)",
                                              "hgb": "none (uncalibrated classifier score)"}[kind]},
        "scoreSemantics": SEMANTICS[kind], "isProbability": False,
        "threshold": cand["threshold"], "thresholdCriterion": "MAX_F1_FPR_LE_0.05", "thresholdQuality": cand["thresholdQuality"],
        "riskLevels": {"ELEVATED": "score >= threshold", "LOW": "score < threshold"},
        "metrics": {"label": "SYNTHETIC data", "validation": cand["validation"], "test": cand["test"],
                    "perTypeRecallTest": cand["perType"]},
        "dataset": {"datasetId": manifest["datasetId"], "contentSha256": manifest["datasetContentSha256"],
                    "generatorVersion": manifest["generatorVersion"], "seed": manifest["datasetSeed"],
                    "runId": manifest["runId"], "selectionSha256": manifest["selectionSha256"]},
        "libraries": libraries(), "referenceDistribution": cand["referenceDistribution"],
        "modelSha256": sha256_file(out / "model.joblib"),
    }
    (out / "metadata.json").write_text(json.dumps(meta, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    if (run_dir / "report.json").exists():
        (out / "report.json").write_bytes((run_dir / "report.json").read_bytes())
    return out


def pip_freeze() -> str:
    return subprocess.run([sys.executable, "-m", "pip", "freeze"], capture_output=True, text=True).stdout
