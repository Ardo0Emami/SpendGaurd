import { test, expect } from '@playwright/test';
import { fixtures } from '../support/env';
import { newSession } from '../support/ui';
import { openReview } from '../support/flows';

// SC02: exactly at the limit is within limits; one cent above is a violation with an excess of CAD 0.01 (seeded fixtures SCN-02-*).
test('SC02 boundary: 350.00 within limits, 350.01 violation with excess 0.01', async ({ browser }) => {
  const f = fixtures();
  const t = f.tenants['acme-demo'];
  const rev = await newSession(browser, t.users.reviewer1);

  await openReview(rev.page, t.id, f.scenarios['SCN-02-boundary-35000']);
  await expect(rev.page.getByTestId('signal-policy')).toContainText('Within limits');
  await expect(rev.page.getByTestId('signal-policy')).toContainText('Limit CAD 350.00');

  await openReview(rev.page, t.id, f.scenarios['SCN-02-boundary-35001']);
  const p = rev.page.getByTestId('signal-policy');
  await expect(p).toContainText('Violation');
  await expect(p).toContainText('Excess CAD 0.01');
  await expect(p).toContainText('Amount CAD 350.01');
  await rev.ctx.close();
});
