import joblib
import numpy as np
import pytest
from fastapi.testclient import TestClient

from service.app import create_app
from spendguard_features import FEATURE_NAMES
from spendguard_features.model import ScoringModel

from conftest import H, TOKEN, score_body

KINDS = ("zbase", "iforest", "hgb")


def _indices(arrays, n, start=18000):
    return [i for i in range(start, len(arrays["scorable"])) if arrays["scorable"][i]][:n]


@pytest.mark.parity
@pytest.mark.parametrize("kind", KINDS)
def test_training_vs_serving_feature_vectors_identical(kind, client, trained, arrays, stream):
    model = ScoringModel(joblib.load(trained["models"] / f"{kind}-2026.11.1" / "model.joblib"))
    for i in _indices(arrays, 60):
        r = client.post("/v1/score", json=score_body(stream, trained, i, kind), headers=H)
        assert r.status_code == 200, r.text
        j = r.json()
        for k, name in enumerate(FEATURE_NAMES):
            a, b = arrays["X"][i, k], j["features"][name]
            assert abs(a - b) <= 1e-9 * max(1.0, abs(a)), (i, name)
        assert abs(j["score"] - model.score(arrays["X"][i])) <= 1e-9   # training-time score == service score


def test_scores_reproducible_within_tolerance(client, trained, arrays, stream):
    i = _indices(arrays, 1)[0]
    body = score_body(stream, trained, i)
    scores = {client.post("/v1/score", json=body, headers=H).json()["score"] for _ in range(100)}
    assert max(scores) - min(scores) <= 1e-6


def test_scores_stable_across_restart_and_lru_reload(trained, arrays, stream):
    i = _indices(arrays, 1)[0]
    a = score_body(stream, trained, i, "hgb")
    b = score_body(stream, trained, i, "zbase")
    app = create_app(str(trained["models"]), TOKEN)
    app.state.store.capacity = 1
    c = TestClient(app)
    s1 = c.post("/v1/score", json=a, headers=H).json()["score"]
    c.post("/v1/score", json=b, headers=H)                       # evicts hgb
    assert list(app.state.store.loaded_versions()) == [b["modelVersion"]]
    assert abs(c.post("/v1/score", json=a, headers=H).json()["score"] - s1) <= 1e-9
    restarted = TestClient(create_app(str(trained["models"]), TOKEN))   # new process-equivalent
    assert abs(restarted.post("/v1/score", json=a, headers=H).json()["score"] - s1) <= 1e-9
