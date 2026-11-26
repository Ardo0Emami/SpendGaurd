import copy
import json
import logging
import shutil

import numpy as np
import pytest
from fastapi.testclient import TestClient

from service.app import create_app
from spendguard_features import FEATURE_NAMES

from conftest import H, TOKEN, score_body

I = 18000


def body(stream, trained, kind="hgb", i=I):
    return score_body(stream, trained, i, kind)


def test_score_returns_required_fields(client, trained, stream):
    r = client.post("/v1/score", json=body(stream, trained), headers={**H, "X-Correlation-Id": "cid-1"})
    assert r.status_code == 200 and r.headers["x-correlation-id"] == "cid-1"
    j = r.json()
    assert set(j) == {"requestId", "modelVersion", "featureSchema", "score", "threshold", "riskLevel", "scoreSemantics",
                      "qualified", "qualifiers", "features", "signals", "evidenceHash", "serviceLatencyMs"}
    assert j["featureSchema"] == "fs-v1" and 0 <= j["score"] <= 1 and list(j["features"]) == list(FEATURE_NAMES)
    assert j["riskLevel"] == ("ELEVATED" if j["score"] >= j["threshold"] else "LOW")
    assert j["scoreSemantics"] == "CLASSIFIER_SCORE_UNCALIBRATED" and len(j["evidenceHash"]) == 64
    for s in j["signals"]:
        assert {"group", "contribution", "direction", "observations", "inference"} <= set(s)


def test_signals_for_a_clear_outlier(client, trained, stream):
    b = body(stream, trained)
    b["bundle"]["expense"]["amount"] = "99999.00"
    j = client.post("/v1/score", json=b, headers=H).json()
    assert j["riskLevel"] == "ELEVATED" and j["signals"][0]["group"] == "AMOUNT_VS_PEERS"
    assert "peerMedian" in j["signals"][0]["observations"]


def test_missing_history_qualified_result(client, trained, stream):
    b = body(stream, trained)
    b["bundle"]["peerSample"]["amounts"] = b["bundle"]["peerSample"]["amounts"][:15]
    b["bundle"]["employeeHistory"]["rows"] = []
    j = client.post("/v1/score", json=b, headers=H).json()
    assert j["qualified"] is True and {"LOW_PEER_HISTORY", "LOW_EMPLOYEE_HISTORY"} <= set(j["qualifiers"])


def test_unseen_category_documented_behavior(client, trained, stream):
    b = body(stream, trained)
    b["bundle"]["expense"]["category"] = b["bundle"]["peerSample"]["category"] = "CATERING"
    j = client.post("/v1/score", json=b, headers=H).json()
    assert "UNSEEN_CATEGORY" in j["qualifiers"] and j["features"]["cat_UNSEEN"] == 1


def test_insufficient_history_422_never_zero(client, trained, stream):
    b = body(stream, trained)
    b["bundle"]["peerSample"]["amounts"] = b["bundle"]["peerSample"]["amounts"][:9]
    r = client.post("/v1/score", json=b, headers=H)
    assert r.status_code == 422 and r.headers["content-type"].startswith("application/problem+json")
    assert r.json()["code"] == "INSUFFICIENT_HISTORY" and "score" not in r.json()


@pytest.mark.parametrize("mutate", [
    lambda b: b["bundle"].update(extraField=1),
    lambda b: b["bundle"]["expense"].update(amount="-5.00"),
    lambda b: b["bundle"]["expense"].update(amount=12.5),
    lambda b: b["bundle"]["employeeHistory"]["rows"].append({**b["bundle"]["employeeHistory"]["rows"][0], "submittedAt": "2099-01-01T00:00:00Z"}),
    lambda b: b["bundle"].pop("peerSample"),
    lambda b: b["bundle"].update(featureSchema="fs-v9"),
    lambda b: b.update(modelVersion="../../etc/passwd"),
    lambda b: b.update(expectedSha256="xyz"),
])
def test_invalid_bundle_422_never_zero(client, trained, stream, mutate):
    b = copy.deepcopy(body(stream, trained))
    b["bundle"]["employeeHistory"]["rows"] = b["bundle"]["employeeHistory"]["rows"] or [
        {"transactionDate": "2020-01-01", "submittedAt": "2020-01-02T00:00:00Z", "category": "MEALS",
         "merchantNormalized": "x", "amount": "1.00", "currency": "CAD"}]
    mutate(b)
    r = client.post("/v1/score", json=b, headers=H)
    assert r.status_code == 422 and r.json()["code"] == "INVALID_BUNDLE" and "score" not in r.json()


def test_malformed_and_oversized_body_422(client):
    assert client.post("/v1/score", content=b"{not json", headers=H).status_code == 422
    assert client.post("/v1/score", content=b"x" * 1_000_001, headers=H).json()["code"] == "INVALID_BUNDLE"


def test_unknown_model_404(client, trained, stream):
    b = body(stream, trained)
    b["modelVersion"] = "hgb-2099.1.1"
    r = client.post("/v1/score", json=b, headers=H)
    assert r.status_code == 404 and r.json()["code"] == "MODEL_NOT_FOUND"


def test_expected_sha_mismatch_409(client, trained, stream):
    b = body(stream, trained)
    b["expectedSha256"] = "0" * 64
    r = client.post("/v1/score", json=b, headers=H)
    assert r.status_code == 409 and r.json()["code"] == "MODEL_HASH_MISMATCH"


def test_bad_token_401_403(client, trained, stream):
    b = body(stream, trained)
    assert client.post("/v1/score", json=b).status_code == 401
    assert client.post("/v1/score", json=b, headers={"Authorization": "Basic abc"}).status_code == 401
    r = client.post("/v1/score", json=b, headers={"Authorization": "Bearer wrong"})
    assert r.status_code == 403 and r.json()["code"] == "UNAUTHORIZED"
    assert client.get("/v1/models").status_code == 401
    assert client.post("/v1/models/hgb-2026.11.1/verify", json={"expectedSha256": "0" * 64}).status_code == 401


def test_service_refuses_to_start_without_token(trained):
    with pytest.raises(RuntimeError):
        create_app(str(trained["models"]), "")


def test_health_ready_models_verify(client, trained):
    assert client.get("/healthz").json()["status"] == "UP"
    assert client.get("/readyz").status_code == 200
    ms = client.get("/v1/models", headers=H).json()["models"]
    assert {m["version"] for m in ms} == {f"{k}-2026.11.1" for k in ("zbase", "iforest", "hgb")}
    assert all(set(m) >= {"version", "sha256", "featureSchemaVersion", "threshold", "loaded", "verified"} for m in ms)
    m = trained["meta"]["hgb"]
    r = client.post(f"/v1/models/{m['modelVersion']}/verify", json={"expectedSha256": m["modelSha256"]}, headers=H)
    assert r.status_code == 200 and r.json()["status"] == "OK" and r.json()["metadata"]["sha256"] == m["modelSha256"]
    r = client.post(f"/v1/models/{m['modelVersion']}/verify", json={"expectedSha256": "1" * 64}, headers=H)
    assert r.status_code == 409 and r.json()["code"] == "MODEL_HASH_MISMATCH"
    assert client.post("/v1/models/hgb-2099.1.1/verify", json={"expectedSha256": "1" * 64}, headers=H).status_code == 404


def test_readyz_503_when_store_missing(tmp_path):
    c = TestClient(create_app(str(tmp_path / "nope"), TOKEN))
    assert c.get("/readyz").status_code == 503 and c.get("/healthz").status_code == 200


def test_json_logs_carry_no_payload(client, trained, stream, caplog):
    b = body(stream, trained)
    with caplog.at_level(logging.INFO, logger="spendguard.ml"):
        client.post("/v1/score", json=b, headers=H)
    from service.app import JsonFormatter
    text = "\n".join(JsonFormatter().format(r) for r in caplog.records)
    assert "scored" in text and "correlationId" in text
    assert b["bundle"]["expense"]["merchantNormalized"] not in text and b["bundle"]["expense"]["amount"] not in text


def test_service_has_no_db_or_tenant_fields():
    from service.app import Bundle
    fields = set(Bundle.model_fields) | set(Bundle.model_fields["expense"].annotation.model_fields)
    assert not {"tenantId", "employeeId", "tenant_id", "employee_id", "email"} & fields
