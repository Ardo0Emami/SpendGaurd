import copy
import math
import random

import pytest

from service.fixtures import smoke_bundle
from spendguard_features import FEATURE_NAMES, C
from spendguard_features.bundle import BundleError, BundleStream, parse_bundle, select_bundle
from spendguard_features.features import InsufficientHistory, compute_features


def rec(i, tenant="t1", emp="e1", cat="HOTEL", m="m", amt="100.00", td="2026-01-10", sub="2026-01-10T10:00:00Z", cur="CAD"):
    return {"record_id": f"{i:032x}", "tenant_id": tenant, "employee_id": emp, "category": cat, "merchant_normalized": m,
            "amount": amt, "currency": cur, "country": "CA", "transaction_date": td, "submitted_at": sub}


def _tiny():
    r = [
        rec(1, sub="2026-01-05T10:00:00Z", td="2026-01-05"),                          # valid history
        rec(2, sub="2026-01-06T10:00:00Z", td="2026-01-12"),                          # later transaction date -> excluded
        rec(3, tenant="t2", sub="2026-01-07T10:00:00Z", td="2026-01-07"),             # other tenant -> excluded
        rec(4, sub="2026-01-08T10:00:00Z", td="2026-01-08", emp="e2"),                # peer, other employee
        rec(5, sub="2026-01-10T10:00:00Z", td="2026-01-10"),                          # the record under test
        rec(6, sub="2026-01-10T10:00:00Z", td="2026-01-10"),                          # same submitted_at -> excluded
        rec(7, sub="2026-01-11T10:00:00Z", td="2026-01-09"),                          # future submission -> excluded
    ]
    return sorted(r, key=lambda x: (x["submitted_at"], x["record_id"]))


def test_historical_aggregates_exclude_current_record_and_future():
    recs = _tiny()
    i = next(k for k, r in enumerate(recs) if r["record_id"].endswith("5"))
    b = select_bundle(recs, i)
    assert [r["submittedAt"][:10] for r in b["employeeHistory"]["rows"]] == ["2026-01-05"]
    assert len(b["peerSample"]["amounts"]) == 2          # records 1 and 4 only
    assert b["tenantMerchantStats"] == {"windowDays": 180, "merchantCount": 2, "totalCount": 2}
    assert BundleStream(recs).bundle(i) == b


def test_prior_revision_of_same_expense_is_excluded():
    recs = _tiny()
    prior = dict(rec(5, sub="2026-01-09T10:00:00Z", td="2026-01-10"))   # same record_id/expense, earlier revision
    allr = sorted(recs + [prior], key=lambda x: (x["submitted_at"], x["record_id"]))
    i = [k for k, r in enumerate(allr) if r["record_id"].endswith("5") and r["submitted_at"].startswith("2026-01-10")][0]
    assert len(select_bundle(allr, i)["employeeHistory"]["rows"]) == 1


def test_caps_and_truncation_flags():
    recs = [rec(i, sub=f"2025-12-{1 + i // 24:02d}T{i % 24:02d}:00:00Z", td="2025-12-01") for i in range(0, 505)]
    recs.append(rec(9999, sub="2026-01-10T10:00:00Z", td="2026-01-10"))
    recs.sort(key=lambda x: (x["submitted_at"], x["record_id"]))
    b = BundleStream(recs).bundle(len(recs) - 1)
    assert len(b["employeeHistory"]["rows"]) == C.EMP_CAP and b["employeeHistory"]["truncated"] is True
    assert len(b["peerSample"]["amounts"]) == C.PEER_CAP and b["peerSample"]["truncated"] is True


def test_stream_equals_reference_selector_on_dataset(records):
    recs = records[0]
    stream = BundleStream(recs)
    for i in random.Random(1).sample(range(len(recs)), 150):
        assert stream.bundle(i) == select_bundle(recs, i)


def test_feature_values_on_fixture():
    r = compute_features(parse_bundle(smoke_bundle()))
    v = r.values
    assert list(v) == list(FEATURE_NAMES) and len(v) == 27
    assert math.isclose(v["log_amount"], math.log(260))
    assert math.isclose(v["amount_peer_percentile"], 28 / 40)
    assert (v["emp_cnt_3d"], v["emp_cnt_7d"], v["emp_cnt_30d"]) == (0, 1, 8)
    assert v["days_since_last_emp_record"] == 6 and v["day_of_week"] == 2 and v["cat_HOTEL"] == 1
    assert v["merchant_new_for_employee"] == 0 and v["emp_merchant_count"] == 3
    assert math.isclose(v["merchant_tenant_log_rarity"], -math.log(4 / 252))
    assert r.qualifiers == [] and all(v[k] == 1 for k in ("peer_sufficient", "emp_history_sufficient", "emp_cat_sufficient", "tenant_stats_sufficient"))


def test_no_label_columns_in_inference_features():
    assert not any("anomal" in n or "label" in n for n in FEATURE_NAMES)


def test_insufficient_peers_raises_and_low_history_qualifies():
    b = smoke_bundle()
    b["peerSample"]["amounts"] = b["peerSample"]["amounts"][:C.MIN_PEER - 1]
    with pytest.raises(InsufficientHistory):
        compute_features(parse_bundle(b))
    b["peerSample"]["amounts"] = smoke_bundle()["peerSample"]["amounts"][:15]
    assert "LOW_PEER_HISTORY" in compute_features(parse_bundle(b)).qualifiers


def test_unseen_category_and_empty_employee_history():
    b = smoke_bundle()
    b["employeeHistory"]["rows"] = []
    res = compute_features(parse_bundle(b), categories=("MEALS",))
    assert {"UNSEEN_CATEGORY", "LOW_EMPLOYEE_HISTORY"} <= set(res.qualifiers)
    assert res.values["cat_UNSEEN"] == 1 and res.values["cat_HOTEL"] == 0
    assert res.values["days_since_last_emp_record"] == 90 and res.values["merchant_new_for_employee"] == 1


@pytest.mark.parametrize("mutate", [
    lambda b: b["expense"].update(amount="0.00"),
    lambda b: b["expense"].update(amount="abc"),
    lambda b: b["expense"].update(currency="cad"),
    lambda b: b["employeeHistory"]["rows"][0].update(submittedAt="2026-01-15T12:00:00Z"),
    lambda b: b["employeeHistory"]["rows"][0].update(transactionDate="2026-02-01"),
    lambda b: b["peerSample"].update(category="MEALS"),
    lambda b: b["peerSample"]["amounts"].append("-1"),
    lambda b: b.update(featureSchema="fs-v2"),
    lambda b: b.update(asOf="2026-01-15"),
    lambda b: b["tenantMerchantStats"].update(merchantCount=999),
])
def test_invalid_bundles_rejected(mutate):
    b = copy.deepcopy(smoke_bundle())
    mutate(b)
    with pytest.raises(BundleError):
        parse_bundle(b)
