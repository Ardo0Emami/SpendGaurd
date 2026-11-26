import { test, expect } from '@playwright/test';
import { fixtures } from '../support/env';
import { Api, createAndSubmit } from '../support/api';
import { newSession } from '../support/ui';
import { confirmButton, decide, expectDecided, openReview } from '../support/flows';

// SC09: two reviewers decide the same revision from two browser contexts; exactly one succeeds, the other sees a conflict; one final decision.
test('SC09 competing decisions: exactly one wins, the other sees a conflict', async ({ browser }) => {
  const t = fixtures().tenants['acme-demo'];
  const { id } = await createAndSubmit(await Api.as(t.users.bob), t.id, { merchant: `SC09 Competing Stay ${Date.now()}`, amount: '210.00' });
  const r1 = await newSession(browser, t.users.reviewer1);
  const r2 = await newSession(browser, t.users.reviewer2);
  for (const r of [r1, r2]) await openReview(r.page, t.id, id);

  // both dialogs are open with the same evidence before either confirms
  const d1 = await decide(r1.page, 'Reject', 'Not a business expense (reviewer 1).');
  const d2 = await decide(r2.page, 'Reject', 'Rejecting as well (reviewer 2).');
  await confirmButton(d1, 'Reject').click();
  await expectDecided(r1.page, 'reject');
  await confirmButton(d2, 'Reject').click();
  await expect(d2.getByRole('alert')).toBeVisible(); // conflict message, dialog stays open
  await expect(d2.getByRole('alert')).toContainText(/changed|already|conflict|modified|state/i);

  const decisions = await (await Api.as(t.users.auditor)).get(`/tenants/${t.id}/expenses/${id}/decisions`);
  expect((decisions.items ?? decisions).length).toBe(1);
  const e = await (await Api.as(t.users.reviewer1)).get(`/tenants/${t.id}/expenses/${id}`);
  expect(e.status).toBe('REJECTED');
  await r1.ctx.close();
  await r2.ctx.close();
});
