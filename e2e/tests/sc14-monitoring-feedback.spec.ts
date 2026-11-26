import { test, expect } from '@playwright/test';
import { fixtures } from '../support/env';
import { Api, createAndSubmit, newTenant, waitMl } from '../support/api';
import { newSession } from '../support/ui';
import { openReview, waitMlSettled } from '../support/flows';

// SC14: monitoring shows counts, latency, risk distribution, drift status and feedback with explicit denominators; reviewer feedback is recorded
// against the model version and moves the numerator; a tenant with no feedback shows "Unavailable", never 0%.
test('SC14 monitoring and feedback', async ({ browser }) => {
  const f = fixtures();
  const t = f.tenants['acme-demo'];
  const rev = await newSession(browser, t.users.reviewer1);
  const ra = await Api.as(t.users.reviewer1);

  const fb = async () => (await ra.get(`/tenants/${t.id}/monitoring/summary`)).feedback;
  const before = await fb();

  const { id } = await createAndSubmit(await Api.as(t.users.alice), t.id, { merchant: `SC14 Feedback Stay ${Date.now()}`, amount: '175.00' });
  const m = await waitMl(ra, t.id, id);
  expect(m.status).toBe('SUCCEEDED');
  await openReview(rev.page, t.id, id);
  await waitMlSettled(rev.page);
  const panel = rev.page.locator('section', { has: rev.page.getByRole('heading', { name: 'Reviewer feedback' }) });
  await panel.getByRole('radio', { name: 'Useful' }).first().check();
  await panel.getByRole('button', { name: 'Record feedback' }).click();
  await expect(panel.getByText(/Feedback recorded|Recorded: Useful/).first()).toBeVisible();
  await expect(panel.getByText(new RegExp(`model ${m.modelVersion}`)).first()).toBeVisible();

  await rev.page.goto(`/t/${t.id}/monitoring`);
  await expect(rev.page.getByRole('heading', { name: /Monitoring/i }).first()).toBeVisible();
  await expect(rev.page.getByText(/Attempted \d+ · Succeeded \d+/)).toBeVisible();
  await expect(rev.page.getByText(/Latency/i).first()).toBeVisible();
  await expect(rev.page.getByRole('table', { name: /Score distribution/ })).toBeAttached();
  await expect(rev.page.getByText(/Drift|PSI/i).first()).toBeVisible();
  await expect(rev.page.getByText(/rated/).first()).toBeVisible(); // feedback denominators
  await rev.page.screenshot({ path: 'test-results/sc14-monitoring.png', fullPage: true });
  const after = await fb();
  expect(JSON.stringify(after)).not.toBe(JSON.stringify(before)); // the new feedback record is counted

  // zero feedback: explicit unavailable
  const z = await newTenant();
  const zrev = await newSession(browser, z.users.reviewer1);
  await zrev.page.goto(`/t/${z.tenantId}/monitoring`);
  await expect(zrev.page.getByText(/Unavailable/i).first()).toBeVisible();
  await expect(zrev.page.locator('main')).not.toContainText(/\b0%/);
  await rev.ctx.close();
  await zrev.ctx.close();
});
