"""Version constants, feature names/order and tunables of fs-v1 (08 sections 3.1, 3.3)."""
FEATURE_SCHEMA_VERSION = "fs-v1"
EVIDENCE_SCHEMA_VERSION = "evidence-v1"

CATEGORIES = ("HOTEL", "MEALS", "AIRFARE", "GROUND_TRANSPORT", "OFFICE_SUPPLIES", "OTHER")

FEATURE_NAMES = (
    "log_amount", "amount_robust_z_peer", "amount_peer_percentile", "peer_n_log",
    "emp_cat_amount_ratio", "emp_cnt_3d", "emp_cnt_7d", "emp_cnt_30d",
    "days_since_last_emp_record", "merchant_new_for_employee", "emp_merchant_count",
    "merchant_tenant_log_rarity", "same_amount_repeat_30d", "same_amount_merchant_repeat_30d",
    "day_of_week", "is_weekend",
    *(f"cat_{c}" for c in CATEGORIES), "cat_UNSEEN",
    "peer_sufficient", "emp_history_sufficient", "emp_cat_sufficient", "tenant_stats_sufficient",
)

# Group -> feature names (08 5.6). Flags stay fixed during ablation.
FEATURE_GROUPS = {
    "AMOUNT_VS_PEERS": FEATURE_NAMES[0:4],
    "EMPLOYEE_AMOUNT_HISTORY": FEATURE_NAMES[4:5],
    "ACTIVITY_FREQUENCY": FEATURE_NAMES[5:9],
    "MERCHANT_NOVELTY": FEATURE_NAMES[9:12],
    "REPEATED_AMOUNT": FEATURE_NAMES[12:14],
    "TIMING": FEATURE_NAMES[14:16],
    "CATEGORY": FEATURE_NAMES[16:23],
}

DRIFT_FEATURES = ("amount_robust_z_peer", "emp_cat_amount_ratio", "emp_cnt_7d", "merchant_tenant_log_rarity")

class C:
    """fs-v1 constants (08 3.1)."""
    EMP_WINDOW_DAYS = 180
    EMP_CAP = 300
    PEER_WINDOW_DAYS = 365
    PEER_CAP = 500
    MIN_PEER = 10
    SUFF_PEER = 30
    SUFF_EMP = 5
    SUFF_EMP_CAT = 3
    TENANT_MERCHANT_WINDOW_DAYS = 180
    SUFF_TENANT_STATS = 200
    MAD_FLOOR = 0.05
    Z_CLIP = 10.0

    @classmethod
    def as_dict(cls):
        return {k: v for k, v in vars(cls).items() if k.isupper()}

QUALIFIERS = ("LOW_PEER_HISTORY", "LOW_EMPLOYEE_HISTORY", "LOW_EMPLOYEE_CATEGORY_HISTORY",
              "LOW_TENANT_MERCHANT_STATS", "UNSEEN_CATEGORY")
