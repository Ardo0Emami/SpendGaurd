import { test, expect } from '@playwright/test';
import { fixtures } from '../support/env';
import { Api, createAndSubmit } from '../support/api';
import { newSession } from '../support/ui';
import { acknowledgeAll, confirmButton, expectDecided, openDecision, openReview, waitMlSettled } from '../support/flows';

// SC03: CAD 680 hotel violates the 350 limit by 330.00; the explanation (fake provider) agrees; approval is blocked until acknowledged and reasoned.
test('SC03 policy violation: excess 330.00, explanation agrees, approval needs acknowledgement and reason', async ({ browser }) => {
  const t = fixtures().tenants['acme-demo'];
  const alice = await Api.as(t.users.alice);
  const { id } = await createAndSubmit(alice, t.id, { merchant: `SC03 Violation Stay ${Date.now()}`, amount: '680.00' });

  const rev = await newSession(browser, t.users.reviewer1);
  const page = rev.page;
  await openReview(page, t.id, id);
  const pol = page.getByTestId('signal-policy');
  await expect(pol).toContainText('Violation');
  await expect(pol).toContainText('Limit CAD 350.00');
  await expect(pol).toContainText('Excess CAD 330.00');

  // deterministic evidence summary first, then the (fake provider) AI explanation; numbers must agree with the policy panel
  await page.getByRole('button', { name: 'Generate explanation' }).click();
  const ai = page.getByTestId('signal-ai');
  await expect(ai).toContainText(/Test provider|template output/i, { timeout: 60_000 });
  await expect(ai).toContainText('330.00');

  await waitMlSettled(page); // a late ML completion would legitimately reset acknowledgements (evidence changed)
  const dlg = await openDecision(page);
  await dlg.getByRole('radio', { name: 'Approve' }).check();
  const confirm = confirmButton(dlg, 'Approve');
  await expect(confirm).toBeDisabled(); // no reason, no acknowledgement
  await dlg.getByLabel('Reason / rationale').fill('Pre-authorised client workshop, ticket 4471.');
  await expect(confirm).toBeDisabled(); // reason but the violation is not acknowledged
  await dlg.getByRole('checkbox', { name: /policy VIOLATION/i }).check();
  await acknowledgeAll(dlg); // plus any other applicable signal (e.g. unavailable ML)
  await expect(confirm).toBeEnabled();
  await confirm.click();
  await expectDecided(page, 'approve');

  const decisions = await (await Api.as(t.users.reviewer1)).get(`/tenants/${t.id}/expenses/${id}/decisions`);
  const d = (decisions.items ?? decisions)[0];
  expect(d.acknowledgedSignals).toContain('POLICY_VIOLATION');
  await rev.ctx.close();
});
