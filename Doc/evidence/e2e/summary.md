# End-to-end run summary (Playwright, chromium, through the gateway)

Run: 2026-11-26T23:09:56.659Z - 18/18 passed, 0 failed, 0 skipped.

| Result | Spec | Test | Seconds |
|---|---|---|---|
| PASS | a11y.spec.ts | A11Y axe scans of key screens: no serious/critical violations | 25.2 |
| PASS | a11y.spec.ts | A11Y keyboard-only decision flow | 5.4 |
| PASS | sc00-setup.spec.ts | SC00 setup: tenant lifecycle, invitations, org unit, policy publish, first expense | 14.9 |
| PASS | sc01-ordinary-expense.spec.ts | SC01 ordinary expense: submit, review evidence, approve, audit journey @AC-12 @AC-06 | 8.7 |
| PASS | sc02-boundary.spec.ts | SC02 boundary: 350.00 within limits, 350.01 violation with excess 0.01 | 2.9 |
| PASS | sc03-policy-violation.spec.ts | SC03 policy violation: excess 330.00, explanation agrees, approval needs acknowledgement and reason | 4.8 |
| PASS | sc04-possible-duplicate.spec.ts | SC04 possible duplicate: flagged with reference, stays SUBMITTED, normalisation variant | 3.3 |
| PASS | sc05-independent-ml-risk.spec.ts | SC05 independent ML risk: compliant+ELEVATED and violation+LOW from the recorded selection | 2.4 |
| PASS | sc06-policy-versioning.spec.ts | SC06 versioning: transaction date picks the version; earlier results stay unchanged | 6.4 |
| PASS | sc07-missing-policy-currency.spec.ts | SC07 missing policy and currency mismatch are Not evaluated | 6.4 |
| PASS | sc08-clarification.spec.ts | SC08 clarification: request, edit, resubmit as revision 2, history intact | 7.8 |
| PASS | sc09-competing-decisions.spec.ts | SC09 competing decisions: exactly one wins, the other sees a conflict | 6.7 |
| PASS | sc10-tenant-isolation.spec.ts | SC10 tenant isolation: URL and API guessing, no cross-tenant duplicate, suspension blocks sessions | 8.4 |
| PASS | sc11-ml-unavailable.spec.ts | SC11 ML unavailable: explicit unavailable, manual review works, retry recovers | 265.4 |
| PASS | sc12-llm-unavailable.spec.ts | SC12 LLM unavailable: explanation UNAVAILABLE, evidence summary present, decision possible | 37.2 |
| PASS | sc13-prompt-injection.spec.ts | SC13 prompt injection: stays SUBMITTED, policy facts unchanged, explanation safe or withheld | 41.2 |
| PASS | sc14-monitoring-feedback.spec.ts | SC14 monitoring and feedback | 16.2 |
| PASS | sc15-persistence.spec.ts | SC15 persistence across docker compose restart | 90.1 |

Full HTML report: `e2e/playwright-report/` (git-ignored; regenerate with `npx playwright test`). Screenshots of the demo screens: `e2e/test-results/*.png`.
