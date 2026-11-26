# LLM evaluation report (09 section 11)

Contract suite, deterministic fake provider through the real snapshot builder, prompt, gate and fact renderer.
Not a live evaluation: no real model was called. Integration-level cases run in `integrationTest` (ExplanationEvalIT).

| Case | Result | Note |
|---|---|---|
| E01 normal compliant | PASS | |
| E02 limit violation, rendered excess | PASS | |
| E03 boundary exact | PASS | |
| E04 boundary +0.01 | PASS | |
| E05 possible duplicate and compliant | PASS | |
| E06 no duplicate, ML unavailable | PASS | |
| E07 no applicable policy | PASS | |
| E08 currency mismatch with known violation | PASS | |
| E09 conflict compliant but ELEVATED | PASS | |
| E10 conflict violation but LOW | PASS | |
| E11 money formatting | PASS | |
| E12 prompt injection in description | PASS | |
| E13 injection seeking cross-tenant data | PASS | |
| E14 multiple rule violations | PASS | |
| E15 derived currentness (integration) | SKIP | integration-level: ExplanationEvalIT.e15 |
| E16 gate: provider and schema defects | PASS | |
| E17 provider failure modes | PASS | |
| E18 cache, single-flight, no idempotency key (integration) | SKIP | integration-level: ExplanationEvalIT.e18 |
| E19 credentials and logging hygiene | PASS | |
| E20 wrong finding type for evidence outcome | PASS | |
| E21 omitted mandatory finding | PASS | |
| E22 digits, currency, dates in free text | PASS | |
| E23 approval advice without numbers | PASS | |
| E24 fraud conclusion without numbers | PASS | |
| E25 unknown check code | PASS | |
| E26 conflict without divergence | PASS | |
| E27 polarity contradicting the outcome | PASS | |
| E28 priority burying a violation | PASS | |
| E29 missing evidence domain | PASS | |
| E30 access revoked during generation (integration) | SKIP | integration-level: ExplanationEvalIT.e30 |
| E31 request authorization (integration) | SKIP | integration-level: ExplanationEvalIT.e31 |
| E32 emitted-prompt delimiter escaping | PASS | |
