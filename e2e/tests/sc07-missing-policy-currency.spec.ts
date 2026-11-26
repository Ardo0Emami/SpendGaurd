import { test, expect } from '@playwright/test';
import { fixtures } from '../support/env';
import { Api, createAndSubmit, newTenant } from '../support/api';
import { newSession } from '../support/ui';
import { openReview } from '../support/flows';

// SC07: no policy / no matching rule / currency mismatch: "Not evaluated" with the reason, never "Within limits", and no conversion.
test('SC07 missing policy and currency mismatch are Not evaluated', async ({ browser }) => {
  // tenant without any policy
  const t = await newTenant({ policy: false });
  const e1 = await createAndSubmit(await Api.as(t.users.alice), t.tenantId, { merchant: 'SC07 No Policy Stay', amount: '120.00' });
  const rev = await newSession(browser, t.users.reviewer1);
  await openReview(rev.page, t.tenantId, e1.id);
  const pol = rev.page.getByTestId('signal-policy');
  await expect(pol).toContainText('Not evaluated');
  await expect(pol).not.toContainText('Within limits');
  await rev.page.screenshot({ path: 'test-results/sc07-no-policy.png', fullPage: true });
  await rev.ctx.close();

  // seeded tenant: CAD-only rules vs a USD expense (no conversion), and a category without a rule
  const f = fixtures();
  const acme = f.tenants['acme-demo'];
  const r2 = await newSession(browser, acme.users.reviewer1);
  await openReview(r2.page, acme.id, f.scenarios['SCN-07-currency-mismatch']);
  await expect(r2.page.getByTestId('signal-policy')).toContainText('Not evaluated');
  await expect(r2.page.getByTestId('signal-policy')).not.toContainText('Within limits');
  await expect(r2.page.getByTestId('signal-policy')).not.toContainText(/converted|exchange/i);
  await expect(r2.page.getByTestId('signal-policy')).toContainText(/Reason|No applicable/i);
  await openReview(r2.page, acme.id, f.scenarios['SCN-07-no-rule-category']);
  await expect(r2.page.getByTestId('signal-policy')).toContainText('Not evaluated');
  await expect(r2.page.getByTestId('signal-policy')).not.toContainText('Within limits');
  await r2.ctx.close();
});
