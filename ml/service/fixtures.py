"""Built-in smoke-score fixture used by POST /v1/models/{version}/verify (deterministic, synthetic)."""


def smoke_bundle() -> dict:
    rows = [{"transactionDate": f"2026-01-{d:02d}", "submittedAt": f"2026-01-{d + 1:02d}T10:00:00Z",
             "category": "HOTEL" if d % 2 else "MEALS", "merchantNormalized": f"smoke merchant {d % 3}",
             "amount": f"{120 + 11 * d}.50", "currency": "CAD"} for d in range(1, 9)]
    return {
        "schema": "evidence-v1", "featureSchema": "fs-v1", "asOf": "2026-01-15T12:00:00Z",
        "expense": {"transactionDate": "2026-01-14", "category": "HOTEL", "merchantNormalized": "smoke merchant 1",
                    "amount": "260.00", "currency": "CAD", "country": "CA"},
        "employeeHistory": {"windowDays": 180, "cap": 300, "truncated": False, "rows": rows},
        "peerSample": {"category": "HOTEL", "currency": "CAD", "windowDays": 365, "cap": 500, "truncated": False,
                       "amounts": [f"{150 + 4 * i}.00" for i in range(40)]},
        "tenantMerchantStats": {"windowDays": 180, "merchantCount": 3, "totalCount": 250},
    }
