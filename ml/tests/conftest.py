import argparse
import json
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from datagen.generate import generate
from service.app import create_app
from spendguard_features.bundle import BundleStream
from training import cli, pipeline as P
from training.artifact import export_artifact

TOKEN = "test-token-123"
H = {"Authorization": f"Bearer {TOKEN}"}


@pytest.fixture(scope="session")
def dataset(tmp_path_factory):
    out = tmp_path_factory.mktemp("ds") / "sg"
    manifest = generate(42, out, rows=24000)
    return out, manifest


@pytest.fixture(scope="session")
def records(dataset):
    recs, labels, manifest = P.load_dataset(dataset[0])
    return recs, labels, manifest


@pytest.fixture(scope="session")
def stream(records):
    return BundleStream(records[0])


@pytest.fixture(scope="session")
def trained(dataset, tmp_path_factory):
    """One real end-to-end training run (reduced HGB grid for speed); all three candidates exported."""
    old = P.HGB_GRID
    P.HGB_GRID = old[:2]
    try:
        root = tmp_path_factory.mktemp("run")
        cli.run(argparse.Namespace(dataset=str(dataset[0]), seed=7, out=str(root / "run"), artifacts=str(root / "models"),
                                   version_tag="2026.11.1"))
    finally:
        P.HGB_GRID = old
    models = root / "models"
    for kind in ("zbase", "iforest", "hgb"):
        if not (models / f"{kind}-2026.11.1").exists():
            export_artifact(root / "run", kind, f"{kind}-2026.11.1", models)
    metas = {k: json.loads((models / f"{k}-2026.11.1" / "metadata.json").read_text()) for k in ("zbase", "iforest", "hgb")}
    return {"run": root / "run", "models": models, "meta": metas,
            "selected": json.loads((root / "run" / "selection.json").read_text())["selected"]}


@pytest.fixture(scope="session")
def arrays(records):
    recs, labels, manifest = records
    return P.build_arrays(recs, labels, manifest)


@pytest.fixture()
def client(trained):
    return TestClient(create_app(str(trained["models"]), TOKEN))


def score_body(stream, trained, i, kind="hgb"):
    m = trained["meta"][kind]
    return {"requestId": f"req-{i}", "modelVersion": m["modelVersion"], "expectedSha256": m["modelSha256"],
            "bundle": stream.bundle(i)}


def pick(stream, records, n=1, start=18000):
    """Indices late in the dataset with ample peer history."""
    return list(range(start, start + n))
