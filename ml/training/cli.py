"""`python -m training run|export` (08 section 4.1)."""
from __future__ import annotations

import argparse
import hashlib
import json
import platform
import sys
import time
from pathlib import Path

import joblib
import numpy as np

import spendguard_features as sf
from spendguard_features.schema import C

from . import pipeline as P
from .artifact import export_artifact, git_commit, pip_freeze, sha256_file
from .report import render


def _dump(path: Path, obj) -> str:
    path.write_text(json.dumps(obj, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    return sha256_file(path)


def run(a) -> None:
    t0 = time.perf_counter()
    out = Path(a.out)
    (out / "models").mkdir(parents=True, exist_ok=True)
    recs, labels, dm = P.load_dataset(Path(a.dataset))
    d, t_feat = P.timed(P.build_arrays, recs, labels, dm)
    print(f"features: {len(recs)} rows in {t_feat:.1f}s, scorable {int(d['scorable'].sum())}")
    test_mask = (d["split"] == 2) & d["eligible"]
    frozen = P.FrozenSplit({"mask": test_mask})          # test arrays unreachable until selection.json is written
    cands, t_fit = P.timed(P.fit_candidates, d, a.seed)
    print(f"fit candidates in {t_fit:.1f}s")
    vs = P.validate_and_select(d, cands)
    selection = vs["selection"]
    sel_sha = _dump(out / "selection.json", selection)   # FREEZE
    frozen.unlock(out / "selection.json", sel_sha)
    test = P.evaluate_test(d, frozen, cands, vs, a.seed)
    chosen = selection["selected"]
    ea = P.error_analysis(d, chosen, vs, cands, test_mask, a.seed)
    leak = P.leakage_checks(d, a.seed)

    cj, report_c = {}, {}
    for k in P.SIMPLICITY:
        r = vs["results"][k]
        ref = P.reference_for(d, cands[k]["payload"], r["scores"])
        base = {"threshold": r["threshold"], "thresholdQuality": r["thresholdQuality"], "validation": r["validation"],
                "test": test[k]["test"], "perType": test[k]["perType"], "referenceDistribution": ref}
        cj[k] = base
        report_c[k] = {**base, "operatingPoints": r["operatingPoints"], "ci": test[k]["ci"], "coldStart": test[k]["coldStart"],
                       "fprByTenant": test[k]["fprByTenant"], "fprByCategory": test[k]["fprByCategory"],
                       "config": cands[k]["config"]}
        report_c[k].pop("referenceDistribution")
        joblib.dump(cands[k]["payload"], out / "models" / f"{k}.joblib")
    _dump(out / "candidates.json", cj)

    repro = (f"python -m datagen.generate --seed {dm['seed']} --rows {dm['params']['rows']} --out <dataset dir>\n"
             f"python -m training run --dataset <dataset dir> --seed {a.seed} --out <run dir> --artifacts <models dir> "
             f"--version-tag {a.version_tag}")
    report = {"synthetic": True, "dataset": {"datasetId": dm["datasetId"], "contentSha256": dm["contentSha256"], "seed": dm["seed"],
                                             "rows": dm["rows"], "anomalies": dm["anomalies"], "prevalence": dm["prevalence"]},
              "split": P.split_summary(d), "featureSchema": sf.FEATURE_SCHEMA_VERSION, "featureNames": list(sf.FEATURE_NAMES),
              "candidates": report_c, "selection": selection, "selectionSha256": sel_sha, "errorAnalysis": ea,
              "leakage": leak, "trainingSeed": a.seed, "reproduction": repro}
    _dump(out / "report.json", report)
    (out / "report.md").write_text(render(report), encoding="utf-8")

    freeze = pip_freeze()
    manifest = {"runId": out.name, "gitCommit": git_commit(), "datasetId": dm["datasetId"],
                "datasetContentSha256": dm["contentSha256"], "datasetSeed": dm["seed"], "generatorVersion": dm["generatorVersion"],
                "datasetFiles": dm["files"], "split": report["split"], "featureSchema": sf.FEATURE_SCHEMA_VERSION,
                "featureNames": list(sf.FEATURE_NAMES), "constants": C.as_dict(),
                "candidateConfigs": {k: v["config"] for k, v in report_c.items()}, "seed": a.seed,
                "python": platform.python_version(), "platform": platform.platform(), "pipFreeze": freeze,
                "selectionSha256": sel_sha, "reportJsonSha256": sha256_file(out / "report.json"),
                "durationsSeconds": {"features": round(t_feat, 1), "fit": round(t_fit, 1), "total": round(time.perf_counter() - t0, 1)}}
    version = f"{chosen}-{a.version_tag}"
    _dump(out / "run_manifest.json", manifest)  # export reads it; rewritten below with artifact hashes
    art = export_artifact(out, chosen, version, Path(a.artifacts))
    manifest["artifacts"] = {version: {"modelSha256": sha256_file(art / "model.joblib"), "metadataSha256": sha256_file(art / "metadata.json")}}
    _dump(out / "run_manifest.json", manifest)
    print(f"selected {chosen}; artifact {art} sha256 {manifest['artifacts'][version]['modelSha256']}")


def export(a) -> None:
    art = export_artifact(Path(a.run), a.model, a.version, Path(a.out))
    print(art)


def main(argv=None) -> None:
    ap = argparse.ArgumentParser(prog="training")
    sub = ap.add_subparsers(dest="cmd", required=True)
    r = sub.add_parser("run")
    r.add_argument("--dataset", required=True)
    r.add_argument("--seed", type=int, default=7)
    r.add_argument("--out", required=True)
    r.add_argument("--artifacts", default="artifacts", help="root for exported artifacts (the selected model)")
    r.add_argument("--version-tag", default="2026.11.1", help="<yyyy>.<m>.<n>; version = <kind>-<tag>")
    e = sub.add_parser("export")
    e.add_argument("--run", required=True)
    e.add_argument("--model", required=True, choices=("zbase", "iforest", "hgb"))
    e.add_argument("--version", required=True)
    e.add_argument("--out", default="artifacts")
    a = ap.parse_args(argv)
    (run if a.cmd == "run" else export)(a)


if __name__ == "__main__":
    main()
