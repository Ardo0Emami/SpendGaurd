import { test, expect } from '@playwright/test';
import { fixtures } from '../support/env';
import { Api, createAndSubmit } from '../support/api';
import { newSession } from '../support/ui';
import { confirmButton, decide, expectDecided, openReview } from '../support/flows';

// SC08: the reviewer requests clarification, the employee edits and resubmits (revision 2, new assessments); revision 1 evidence and the
// decision history stay accessible.
test('SC08 clarification: request, edit, resubmit as revision 2, history intact', async ({ browser }) => {
  const t = fixtures().tenants['acme-demo'];
  const merchant = `SC08 Clarify Stay ${Date.now()}`;
  const { id } = await createAndSubmit(await Api.as(t.users.alice), t.id, { merchant, amount: '215.50' });

  const rev = await newSession(browser, t.users.reviewer1);
  await openReview(rev.page, t.id, id);
  const dlg = await decide(rev.page, 'Request clarification', 'Please state the business purpose of this stay.');
  await confirmButton(dlg, 'Request clarification').click();
  await expectDecided(rev.page, 'request clarification');

  const emp = await newSession(browser, t.users.alice);
  await emp.page.goto(`/t/${t.id}/expenses/${id}`);
  await expect(emp.page.getByText('Please state the business purpose of this stay.').first()).toBeVisible();
  await emp.page.getByLabel('Description').fill('Client onboarding workshop, two nights (clarified).');
  await emp.page.getByRole('button', { name: 'Save and resubmit' }).click();
  const sub = emp.page.getByRole('dialog');
  await sub.getByLabel(/Response to the reviewer/).fill('Business purpose: client onboarding workshop.');
  await sub.getByRole('button', { name: 'Resubmit', exact: true }).click();
  await expect(sub.getByText(/Submitted\./)).toBeVisible();
  await sub.getByRole('button', { name: 'Close' }).click();

  // revision 2 is the current one, with its own assessments; revision 1 and its evidence remain reachable
  await openReview(rev.page, t.id, id);
  await expect(rev.page.getByRole('tab', { name: /Revision 2 \(current\)/ })).toBeVisible();
  await expect(rev.page.getByText('Business purpose: client onboarding workshop.').first()).toBeVisible();
  await expect(rev.page.getByTestId('signal-policy')).toContainText('Within limits');
  await rev.page.getByRole('tab', { name: /Revision 1 \(superseded\)/ }).click();
  await expect(rev.page.getByText(/superseded and read-only/i)).toBeVisible();
  await expect(rev.page.getByTestId('signal-policy')).toBeVisible();
  await expect(rev.page.getByText(/clarification/i).first()).toBeVisible(); // decision history entry

  const a = await Api.as(t.users.reviewer1);
  const revs = await a.get(`/tenants/${t.id}/expenses/${id}/revisions`);
  expect((revs.items ?? revs).length).toBe(2);
  await rev.ctx.close();
  await emp.ctx.close();
});
