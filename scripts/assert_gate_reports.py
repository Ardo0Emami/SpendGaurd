#!/usr/bin/env python3
"""Fail unless the required SQL Server concurrency suites ran, with zero skips and zero failures (12 section 5.2a).

A skipped or excluded gate class must fail the job, not pass silently.
Usage: assert_gate_reports.py [results_dir]   (default backend/build/test-results/integrationTest)
"""
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

REQUIRED = [
    "ai.spendguard.db.OutboxClaimIT",
    "ai.spendguard.db.RevisionLockIT",
    "ai.spendguard.db.BootstrapConcurrencyIT",
    "ai.spendguard.db.DuplicateApplockIT",
    "ai.spendguard.db.MigrationIT",
]


def main() -> int:
    results = Path(sys.argv[1] if len(sys.argv) > 1 else "backend/build/test-results/integrationTest")
    bad = []
    for cls in REQUIRED:
        report = results / f"TEST-{cls}.xml"
        if not report.exists():
            bad.append(f"{cls}: no report (class did not run)")
            continue
        suite = ET.parse(report).getroot()
        tests, skipped = int(suite.get("tests", 0)), int(suite.get("skipped", 0))
        failed = int(suite.get("failures", 0)) + int(suite.get("errors", 0))
        print(f"{cls}: tests={tests} skipped={skipped} failed={failed}")
        if tests == 0 or skipped or failed:
            bad.append(f"{cls}: tests={tests} skipped={skipped} failed={failed}")
    if bad:
        print("GATE FAILED:\n  " + "\n  ".join(bad), file=sys.stderr)
        return 1
    print("gate ok: all required concurrency suites ran, 0 skipped, 0 failed")
    return 0


if __name__ == "__main__":
    sys.exit(main())
