import { test, expect } from '@playwright/test';
import { fixtures } from '../support/env';
import { Api, createAndSubmit, newTenant, publishPolicy } from '../support/api';
import { newSession } from '../support/ui';
import { openReview } from '../support/flows';

const torontoDate = (offsetDays: number) => new Date(Date.now() + offsetDays * 86400_000).toLocaleDateString('en-CA', { timeZone: 'America/Toronto' });

// SC06: a version is selected by transaction date. The seeded tenants carry v1 (HOTEL 350, from 2024-11-01) and a FUTURE v2 (HOTEL 400, from 2027-01-01).
// Transaction dates cannot be in the future, so the "newer version applies" half uses a fresh tenant whose v2 takes effect today.
test('SC06 versioning: transaction date picks the version; earlier results stay unchanged', async ({ browser }) => {
  // seeded tenant: the future v2 is visible but does not apply to today's expenses
  const f = fixtures();
  const acme = f.tenants['acme-demo'];
  const admin = await newSession(browser, acme.users.admin);
  await admin.page.goto(`/t/${acme.id}/admin/policies/${acme.policyId}`);
  await expect(admin.page.getByRole('navigation', { name: 'Version timeline' })).toContainText('2027-01-01');
  await expect(admin.page.getByRole('navigation', { name: 'Version timeline' })).toContainText('2024-11-01');
  await admin.page.screenshot({ path: 'test-results/sc06-policy-timeline.png', fullPage: true });
  await admin.ctx.close();

  const t = await newTenant({ hotel: '350.00' }); // v1 350 from 2024-11-01
  const alice = await Api.as(t.users.alice);
  const yesterday = torontoDate(-1);
  const today = torontoDate(0);
  const early = await createAndSubmit(alice, t.tenantId, { merchant: 'SC06 Early Stay', amount: '360.00', date: yesterday });
  expect(early.submit.assessments.policy.overall).toBe('VIOLATION'); // 360 > 350

  await publishPolicy(t.adminApi, t.tenantId, '400.00', today, t.policyId); // v2 effective today
  const late = await createAndSubmit(alice, t.tenantId, { merchant: 'SC06 Late Stay', amount: '360.00', date: today });
  expect(late.submit.assessments.policy.overall).toBe('COMPLIANT'); // 360 <= 400
  const old = await createAndSubmit(alice, t.tenantId, { merchant: 'SC06 Old Date Stay', amount: '360.00', date: yesterday });
  expect(old.submit.assessments.policy.overall).toBe('VIOLATION'); // yesterday still resolves to v1

  const rev = await newSession(browser, t.users.reviewer1);
  await openReview(rev.page, t.tenantId, late.id);
  await expect(rev.page.getByTestId('signal-policy')).toContainText('Within limits');
  await expect(rev.page.getByTestId('signal-policy')).toContainText('Limit CAD 400.00');
  await expect(rev.page.getByTestId('signal-policy')).toContainText(`effective ${today}`);
  await openReview(rev.page, t.tenantId, early.id); // submitted before v2 existed: result unchanged
  await expect(rev.page.getByTestId('signal-policy')).toContainText('Violation');
  await expect(rev.page.getByTestId('signal-policy')).toContainText('Limit CAD 350.00');
  await expect(rev.page.getByTestId('signal-policy')).toContainText('Excess CAD 10.00');
  await rev.ctx.close();
});
