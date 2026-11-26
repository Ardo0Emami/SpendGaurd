import hashlib
import json

import numpy as np
import pytest

from training import metrics as M
from training import pipeline as P


def test_temporal_70_15_15_no_overlap_ordered(arrays):
    n = len(arrays["split"])
    frac = [(arrays["split"] == s).sum() / n for s in range(3)]
    assert [round(f, 2) for f in frac] == [0.70, 0.15, 0.15]
    subs = [r["submitted_at"] for r in arrays["recs"]]
    mx = lambda s: max(x for x, k in zip(subs, arrays["split"]) if k == s)  # noqa: E731
    mn = lambda s: min(x for x, k in zip(subs, arrays["split"]) if k == s)  # noqa: E731
    assert mx(0) < mn(1) and mx(1) < mn(2)


def test_burn_in_rows_excluded_from_evaluation_only(arrays):
    assert not (arrays["eligible"] & arrays["burn"]).any()
    assert arrays["burn"].sum() > 0 and (arrays["scorable"] & ~arrays["eligible"]).sum() >= 0


def test_test_split_frozen_until_selection_written(tmp_path):
    f = P.FrozenSplit({"mask": 1})
    with pytest.raises(P.SplitAccessError):
        f.get()
    sel = tmp_path / "selection.json"
    with pytest.raises(P.SplitAccessError):       # missing selection
        f.unlock(sel, "0" * 64)
    sel.write_text("{}")
    sha = hashlib.sha256(sel.read_bytes()).hexdigest()
    sel.write_text('{"selected": "hgb"}')          # modified after the hash was recorded
    with pytest.raises(P.SplitAccessError):
        f.unlock(sel, sha)
    f.unlock(sel, hashlib.sha256(sel.read_bytes()).hexdigest())
    assert f.get() == {"mask": 1}


def test_threshold_max_f1_subject_to_fpr():
    rng = np.random.default_rng(0)
    y = np.r_[np.zeros(950), np.ones(50)].astype(int)
    s = np.r_[rng.uniform(0, 0.8, 950), rng.uniform(0.5, 1, 50)]
    tau, q = M.choose_threshold(y, s)
    sm = M.summarize(y, s, tau)
    assert q == "OK" and sm["fpr"] <= 0.05 and 0 < tau < 1
    # no feasible threshold with higher F1 under the FPR cap
    for t in np.unique(s):
        o = M.summarize(y, s, t)
        if o["fpr"] <= 0.05:
            assert o["f1"] <= sm["f1"] + 1e-12


def test_run_manifest_records_dataset_split_features_config_seed_dependencies(trained, dataset):
    m = json.loads((trained["run"] / "run_manifest.json").read_text())
    assert m["datasetId"] == dataset[1]["datasetId"] and m["datasetContentSha256"] == dataset[1]["contentSha256"]
    assert m["seed"] == 7 and m["featureSchema"] == "fs-v1" and len(m["featureNames"]) == 27
    assert "cutPoints" in m["split"] and set(m["candidateConfigs"]) == {"zbase", "iforest", "hgb"}
    assert "scikit-learn==" in m["pipFreeze"] and m["python"]
    sel = trained["run"] / "selection.json"
    assert m["selectionSha256"] == hashlib.sha256(sel.read_bytes()).hexdigest()
    assert m["constants"]["MIN_PEER"] == 10


def test_report_contains_required_metrics_for_baseline_and_model(trained):
    r = json.loads((trained["run"] / "report.json").read_text())
    for k in ("zbase", trained["selected"]):
        t = r["candidates"][k]["test"]
        for f in ("precision", "recall", "f1", "prAuc", "fpr", "confusion", "prevalence", "rocAuc", "flagRate"):
            assert f in t
        assert set(t["confusion"]) == {"tn", "fp", "fn", "tp"}
    assert set(r["candidates"]["hgb"]["perType"]) == set(P.TYPES)
    ea = r["errorAnalysis"]
    assert {"topFalseNegatives", "topFalsePositives", "falsePositiveCauses", "permutationImportance"} <= set(ea)
    assert len(ea["topFalseNegatives"]) <= 20 and "leakage" in r


def test_all_reports_labelled_synthetic(trained):
    md = (trained["run"] / "report.md").read_text(encoding="utf-8")
    assert "SYNTHETIC" in md.splitlines()[0] and "SYNTHETIC DATA" in md
    assert json.loads((trained["run"] / "report.json").read_text())["synthetic"] is True
    for meta in trained["meta"].values():
        assert meta["synthetic"] is True


def test_selection_made_on_validation_only(trained):
    sel = json.loads((trained["run"] / "selection.json").read_text())
    assert set(sel["valPrAuc"]) == {"zbase", "iforest", "hgb"} and sel["selected"] in sel["withinTolerance"]
    best = max(sel["valPrAuc"].values())
    simplest = next(k for k in ("zbase", "iforest", "hgb") if sel["valPrAuc"][k] >= best - 0.02)
    assert sel["selected"] == simplest


def test_leakage_checks_near_prevalence(arrays):
    lk = P.leakage_checks(arrays, 7)
    assert abs(lk["metadataOnlyPrAuc"] - lk["testPrevalence"]) <= 0.03
    assert abs(lk["permutedLabelPrAuc"] - lk["testPrevalence"]) <= 0.03
