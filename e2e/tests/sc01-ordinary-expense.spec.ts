import { test, expect } from '@playwright/test';
import { fixtures } from '../support/env';
import { newSession, submitViaUi } from '../support/ui';
import { confirmButton, decide, openReview, waitMlSettled } from '../support/flows';
import { isoDaysAgo } from '../support/api';

// SC01 (Doc/13 section 8): ordinary CAD 120 hotel expense, within limits, real ML assessment, approved, auditor journey.
test('SC01 ordinary expense: submit, review evidence, approve, audit journey @AC-12 @AC-06', async ({ browser }) => {
  const f = fixtures();
  const t = f.tenants['acme-demo'];
  const label = `SC01 Ordinary Stay ${Date.now()}`;

  const emp = await newSession(browser, t.users.alice);
  const id = await submitViaUi(emp.page, t.id, { merchant: label, amount: '120.00', category: 'HOTEL', date: isoDaysAgo(2) });
  await expect(emp.page.getByText(label).first()).toBeVisible();

  const rev = await newSession(browser, t.users.reviewer1);
  await openReview(rev.page, t.id, id);
  await expect(rev.page.getByTestId('signal-policy')).toContainText('Within limits');
  await expect(rev.page.getByTestId('signal-duplicate')).toContainText('No match');
  await waitMlSettled(rev.page);
  // an actual assessment from the real model (value not asserted): a risk label, never a bare "Scoring pending"
  await expect(rev.page.getByTestId('signal-ml')).toContainText(/Low risk|Elevated risk|Unavailable/);
  await rev.page.screenshot({ path: 'test-results/sc01-review.png', fullPage: true });

  const dlg = await decide(rev.page, 'Approve', 'Ordinary stay within the hotel limit.');
  await confirmButton(dlg, 'Approve').click();
  await expect(rev.page.getByText(/approved/i).first()).toBeVisible();

  const aud = await newSession(browser, t.users.auditor);
  await aud.page.goto(`/t/${t.id}/audit/expenses/${id}`);
  await expect(aud.page.getByRole('heading', { level: 1 })).toBeVisible();
  await expect(aud.page.getByText(/EXPENSE_APPROVED|Approved/).first()).toBeVisible();
  await expect(aud.page.getByText(/EXPENSE_SUBMITTED|Submitted|REVISION_SUBMITTED/).first()).toBeVisible();
  for (const s of [emp, rev, aud]) await s.ctx.close();
});
