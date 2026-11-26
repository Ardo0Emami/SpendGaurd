import { test, expect } from '@playwright/test';
import fs from 'node:fs';
import path from 'node:path';
import { fixtures, ROOT } from '../support/env';
import { newSession } from '../support/ui';
import { openReview } from '../support/flows';

// SC05 (AC-08.8): the two fixtures were selected from REAL model scores by the seed (Doc/evidence/ml-demo-selection.json), never hard-coded:
// a compliant expense with ELEVATED model risk and a violating expense with LOW model risk, shown independently in distinct panels.
test('SC05 independent ML risk: compliant+ELEVATED and violation+LOW from the recorded selection', async ({ browser }) => {
  const sel = JSON.parse(fs.readFileSync(path.join(ROOT, 'Doc', 'evidence', 'ml-demo-selection.json'), 'utf8'));
  expect(sel.compliantElevated, 'selection must exist (seed-demo)').toBeTruthy();
  expect(sel.violationLow, 'selection must exist (seed-demo)').toBeTruthy();
  const t = fixtures().tenants['acme-demo'];
  const rev = await newSession(browser, t.users.reviewer1);

  await openReview(rev.page, t.id, sel.compliantElevated.expenseId);
  await expect(rev.page.getByTestId('signal-policy')).toContainText('Within limits');
  await expect(rev.page.getByTestId('signal-ml')).toContainText('Elevated risk');
  await rev.page.screenshot({ path: 'test-results/sc05-compliant-elevated.png', fullPage: true });

  await openReview(rev.page, t.id, sel.violationLow.expenseId);
  await expect(rev.page.getByTestId('signal-policy')).toContainText('Violation');
  await expect(rev.page.getByTestId('signal-ml')).toContainText('Low risk');
  await rev.page.screenshot({ path: 'test-results/sc05-violation-low.png', fullPage: true });
  await rev.ctx.close();
});
