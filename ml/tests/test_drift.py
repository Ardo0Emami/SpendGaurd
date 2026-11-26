import numpy as np

from spendguard_features.reference import build_reference_distribution, drift, psi


def _ref(rng, n=3000):
    z = rng.normal(0, 1, n)
    return build_reference_distribution(rng.uniform(0, 1, n), {"amount_robust_z_peer": z}), z


def test_controlled_shift_changes_psi_above_documented_threshold():
    rng = np.random.default_rng(1)
    ref, _ = _ref(rng)
    control = drift(ref, {"score": rng.uniform(0, 1, 500), "amount_robust_z_peer": rng.normal(0, 1, 500)})
    assert control["state"] == "STABLE" and control["metrics"]["amount_robust_z_peer"]["psi"] < 0.10
    shifted = drift(ref, {"score": rng.uniform(0, 1, 500), "amount_robust_z_peer": rng.normal(2.5, 1, 500)})
    assert shifted["metrics"]["amount_robust_z_peer"]["psi"] > 0.25 and shifted["state"] == "SIGNIFICANT_SHIFT"


def test_insufficient_current_data_marked_not_zero():
    ref, _ = _ref(np.random.default_rng(2))
    d = drift(ref, {"score": np.zeros(199)})
    assert d["state"] == "INSUFFICIENT_DATA" and d["psi"] is None


def test_insufficient_reference_marked():
    rng = np.random.default_rng(3)
    ref, _ = _ref(rng, n=999)
    assert drift(ref, {"score": rng.uniform(0, 1, 500)})["state"] == "INSUFFICIENT_DATA"
    assert drift(None, {"score": rng.uniform(0, 1, 500)})["state"] == "INSUFFICIENT_DATA"


def test_psi_identical_distribution_is_zero_and_known_value():
    ref = {"edges": [0.0], "proportions": [0.5, 0.5]}
    assert psi(ref, [-1, 1]) < 1e-12
    expected = (0.9 - 0.5) * np.log(0.9 / 0.5) + (0.1 - 0.5) * np.log(0.1 / 0.5)  # a=(0.9,0.1) vs e=(0.5,0.5)
    assert abs(psi(ref, [-1] * 9 + [1]) - expected) < 1e-9
