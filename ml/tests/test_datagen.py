import csv
import hashlib

import pytest

from datagen.generate import ANOMALY_TYPES, generate, verify


def _files(d):
    return {p.relative_to(d).as_posix(): hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(d.rglob("*")) if p.is_file()}


def test_generates_at_least_10000_records_3_tenants_4_categories(dataset):
    out, m = dataset
    rows = list(csv.DictReader(open(out / "expenses.csv", encoding="utf-8")))
    assert len(rows) >= 10000
    assert len({r["tenant_id"] for r in rows}) >= 3
    assert "CAD" in {r["currency"] for r in rows}
    assert len({r["category"] for r in rows}) >= 4
    assert m["synthetic"] is True and m["seed"] == 42
    for k in ("generatorVersion", "params", "files", "contentSha256", "countsByTenantCurrencyType", "prevalence"):
        assert k in m
    assert verify(out)


def test_cad_hotel_and_meals_ranges_are_realistic(dataset):
    out, _ = dataset
    rows = [r for r in csv.DictReader(open(out / "expenses.csv", encoding="utf-8")) if r["currency"] == "CAD"]
    for cat, lo, hi in (("HOTEL", 120, 400), ("MEALS", 25, 70)):
        a = sorted(float(r["amount"]) for r in rows if r["category"] == cat)
        assert lo < a[len(a) // 2] < hi


def test_class_balance_documented_and_anomaly_types_mixed(dataset):
    out, m = dataset
    labels = list(csv.DictReader(open(out / "labels.csv", encoding="utf-8")))
    assert 0.035 <= sum(int(r["is_anomaly"]) for r in labels) / len(labels) <= 0.045
    types = {r["anomaly_type"] for r in labels} - {"NONE"}
    assert types == set(ANOMALY_TYPES)
    for t, seg in m["anomaliesPerSegmentTrainValTest"].items():
        assert min(seg) >= 10, t
    assert "|" in next(iter(m["countsByTenantCurrencyType"]))


def test_no_marker_columns_in_expenses(dataset):
    cols = next(csv.reader(open(dataset[0] / "expenses.csv", encoding="utf-8")))
    assert not {"is_anomaly", "anomaly_type", "label", "burst_id"} & set(cols)


def test_same_seed_byte_identical_and_different_seed_differs(tmp_path):
    a = generate(5, tmp_path / "a", rows=3000, seed_expenses=1000, min_per_segment=0)
    b = generate(5, tmp_path / "b", rows=3000, seed_expenses=1000, min_per_segment=0)
    c = generate(6, tmp_path / "c", rows=3000, seed_expenses=1000, min_per_segment=0)
    assert _files(tmp_path / "a") == _files(tmp_path / "b")
    assert a["contentSha256"] == b["contentSha256"] != c["contentSha256"]


def test_tampered_dataset_fails_verify(tmp_path):
    generate(5, tmp_path / "a", rows=3000, seed_expenses=1000, min_per_segment=0)
    p = tmp_path / "a" / "labels.csv"
    p.write_text(p.read_text().replace(",1,", ",0,", 1))
    assert not verify(tmp_path / "a")


def test_app_seed_fixture(dataset):
    import json
    d = json.loads((dataset[0] / "seed" / "app_seed_fixture.json").read_text())
    assert len(d["expenses"]) >= 1000 and d["synthetic"] is True
    assert {"tenants", "orgUnits", "members", "categories", "policies", "expenses"} <= set(d)
    assert "is_anomaly" not in d["expenses"][0] and "label" not in d["expenses"][0]
    assert all("password" not in m for m in d["members"])
