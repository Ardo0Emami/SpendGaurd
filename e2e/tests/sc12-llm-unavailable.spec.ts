import { test, expect } from '@playwright/test';
import { fixtures } from '../support/env';
import { recreateCoreApi } from '../support/docker';
import { Api, createAndSubmit } from '../support/api';
import { newSession } from '../support/ui';
import { confirmButton, expectDecided, openDecision, openReview, waitMlSettled } from '../support/flows';

// SC12: LLM provider disabled (core-api restarted with SPENDGUARD_LLM_PROVIDER=disabled): the explanation is UNAVAILABLE, the deterministic
// evidence summary stays visible, no fabricated text, and the decision is still possible.
test.describe.configure({ mode: 'serial' });
test.afterAll(async () => { await recreateCoreApi({ SPENDGUARD_LLM_PROVIDER: 'fake' }); });

test('SC12 LLM unavailable: explanation UNAVAILABLE, evidence summary present, decision possible', async ({ browser }) => {
  test.setTimeout(300_000);
  await recreateCoreApi({ SPENDGUARD_LLM_PROVIDER: 'disabled' });
  const t = fixtures().tenants['acme-demo'];
  const { id } = await createAndSubmit(await Api.as(t.users.alice), t.id, { merchant: `SC12 LLM Off Stay ${Date.now()}`, amount: '640.00' });

  const rev = await newSession(browser, t.users.reviewer1);
  await openReview(rev.page, t.id, id);
  await waitMlSettled(rev.page);
  await expect(rev.page.getByText(/Evidence summary/i).first()).toBeVisible();
  await expect(rev.page.locator('main')).toContainText('290.00'); // deterministic fact: excess over the 350 limit

  await rev.page.getByRole('button', { name: 'Generate explanation' }).click();
  const ai = rev.page.getByTestId('signal-ai');
  await expect(ai).toContainText(/unavailable/i, { timeout: 60_000 });
  await expect(ai).toContainText(/provider disabled/i);
  await expect(ai).not.toContainText(/Test provider|template output/i); // nothing fabricated
  await expect(rev.page.getByText(/The deterministic evidence summary above is still available|evidence summary above remains/i).first()).toBeVisible();
  await rev.page.screenshot({ path: 'test-results/sc12-llm-unavailable.png', fullPage: true });

  const dlg = await openDecision(rev.page);
  await dlg.getByRole('radio', { name: 'Reject' }).check();
  await dlg.getByLabel('Reason / rationale').fill('Over the hotel limit; decided without an AI explanation.');
  await confirmButton(dlg, 'Reject').click();
  await expectDecided(rev.page, 'reject');
  await rev.ctx.close();
});
