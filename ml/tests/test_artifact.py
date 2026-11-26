import hashlib
import json
import shutil

import numpy as np
import pytest
import sklearn
from fastapi.testclient import TestClient

from service.app import create_app
from training.artifact import VERSION_RE, export_artifact

from conftest import H, TOKEN, score_body


def test_metadata_and_sha256_written(trained):
    for kind, m in trained["meta"].items():
        d = trained["models"] / f"{kind}-2026.11.1"
        assert hashlib.sha256((d / "model.joblib").read_bytes()).hexdigest() == m["modelSha256"]
        assert VERSION_RE.match(m["modelVersion"])
        for k in ("artifactFormat", "featureSchemaVersion", "featureNames", "constants", "threshold", "thresholdCriterion",
                  "metrics", "dataset", "libraries", "referenceDistribution", "scoreSemantics", "synthetic", "preprocessing"):
            assert k in m
        assert m["libraries"]["scikit-learn"] == sklearn.__version__ and 0 < m["threshold"] < 1
        assert m["isProbability"] is False and m["referenceDistribution"]["n"] >= 1000
        assert (d / "report.json").exists()


def test_export_rejects_bad_version(trained, tmp_path):
    with pytest.raises(ValueError):
        export_artifact(trained["run"], "hgb", "hgb-../x", tmp_path)
    with pytest.raises(ValueError):
        export_artifact(trained["run"], "hgb", "iforest-2026.11.1", tmp_path)


def _copy(trained, tmp_path):
    dst = tmp_path / "models"
    shutil.copytree(trained["models"], dst)
    return dst


def _client(dst):
    return TestClient(create_app(str(dst), TOKEN))


def test_service_rejects_missing_incompatible_or_hash_mismatch_artifact(trained, tmp_path, stream):
    dst = _copy(trained, tmp_path)
    ver = trained["meta"]["hgb"]["modelVersion"]
    body = score_body(stream, trained, 18000, "hgb")

    # tampered model bytes -> hash mismatch
    p = dst / ver / "model.joblib"
    p.write_bytes(p.read_bytes() + b"\0")
    r = _client(dst).post("/v1/score", json=body, headers=H)
    assert r.status_code == 409 and r.json()["code"] == "MODEL_HASH_MISMATCH"

    # metadata declares a different hash than the registry value
    v2 = trained["meta"]["zbase"]["modelVersion"]
    mp = dst / v2 / "metadata.json"
    m = json.loads(mp.read_text())
    m["modelSha256"] = "f" * 64
    mp.write_text(json.dumps(m))
    r = _client(dst).post("/v1/score", json=score_body(stream, trained, 18000, "zbase"), headers=H)
    assert r.status_code == 409 and r.json()["code"] == "MODEL_HASH_MISMATCH"

    # incompatible feature schema (hash still right)
    v3 = trained["meta"]["iforest"]["modelVersion"]
    mp = dst / v3 / "metadata.json"
    m = json.loads(mp.read_text())
    m["featureSchemaVersion"] = "fs-v2"
    mp.write_text(json.dumps(m))
    r = _client(dst).post("/v1/score", json=score_body(stream, trained, 18000, "iforest"), headers=H)
    assert r.status_code == 409 and r.json()["code"] == "MODEL_INCOMPATIBLE"

    # unreadable metadata
    mp.write_text("{broken")
    assert _client(dst).post("/v1/score", json=score_body(stream, trained, 18000, "iforest"), headers=H).json()["code"] == "MODEL_INCOMPATIBLE"

    # missing artifact
    shutil.rmtree(dst / v2)
    assert _client(dst).post("/v1/score", json=score_body(stream, trained, 18000, "zbase"), headers=H).status_code == 404


def test_unloadable_pickle_is_503_and_failure_is_negative_cached(trained, tmp_path, stream):
    dst = _copy(trained, tmp_path)
    ver = trained["meta"]["hgb"]["modelVersion"]
    garbage = b"not a pickle"
    (dst / ver / "model.joblib").write_bytes(garbage)
    m = json.loads((dst / ver / "metadata.json").read_text())
    m["modelSha256"] = hashlib.sha256(garbage).hexdigest()
    (dst / ver / "metadata.json").write_text(json.dumps(m))
    body = score_body(stream, trained, 18000, "hgb")
    body["expectedSha256"] = m["modelSha256"]
    c = _client(dst)
    r = c.post("/v1/score", json=body, headers=H)
    assert r.status_code == 503 and r.json()["code"] == "MODEL_LOAD_FAILED"
    assert c.post("/v1/score", json=body, headers=H).json()["code"] == "MODEL_LOAD_FAILED"   # replayed from negative cache
