import { test, expect } from '@playwright/test';
import { fixtures } from '../support/env';
import { compose, waitHealthy } from '../support/docker';
import { Api, createAndSubmit, mlOf, waitMl } from '../support/api';
import { newSession } from '../support/ui';
import { confirmButton, expectDecided, openDecision, openReview } from '../support/flows';

// SC11: ml-service stopped. Submission still works; the ML panel says unavailable with no score; the reviewer can still decide (with the
// "assessment unavailable" acknowledgement); after the service is back, Retry scoring yields SUCCEEDED and the failed attempts stay listed.
test.describe.configure({ mode: 'serial' });
test.afterAll(() => { try { compose(['start', 'ml-service']); } catch { /* best effort */ } });

test('SC11 ML unavailable: explicit unavailable, manual review works, retry recovers', async ({ browser }) => {
  test.setTimeout(660_000);
  const t = fixtures().tenants['acme-demo'];
  compose(['stop', 'ml-service']);

  const alice = await Api.as(t.users.alice);
  const down = await createAndSubmit(alice, t.id, { merchant: `SC11 ML Down Stay ${Date.now()}`, amount: '188.00' });
  expect(down.submit.expense.status).toBe('SUBMITTED'); // ML never gates submission

  const other = await createAndSubmit(alice, t.id, { merchant: `SC11 Manual Review Stay ${Date.now()}`, amount: '95.00' });
  const rev = await newSession(browser, t.users.reviewer1);
  const ra = await Api.as(t.users.reviewer1);
  await openReview(rev.page, t.id, down.id);
  // the outbox retries with backoff (about 4 minutes), then the assessment becomes UNAVAILABLE with an error code; never a score
  const [m] = await Promise.all([waitMl(ra, t.id, down.id, 1, 420_000), waitMl(ra, t.id, other.id, 1, 420_000)]);
  expect(['UNAVAILABLE', 'FAILED']).toContain(m.status);
  expect(m.score).toBeNull();
  expect(m.errorCode).toBeTruthy();
  await rev.page.reload();
  await expect(rev.page.getByTestId('signal-ml')).toContainText('Unavailable');
  await expect(rev.page.getByTestId('signal-ml')).not.toContainText(/Low risk|Elevated risk/);
  await rev.page.screenshot({ path: 'test-results/sc11-ml-unavailable.png', fullPage: true });

  // manual review still works: an approval needs the "unavailable" acknowledgement
  await openReview(rev.page, t.id, other.id);
  const dlg = await openDecision(rev.page);
  await dlg.getByRole('radio', { name: 'Approve' }).check();
  await dlg.getByLabel('Reason / rationale').fill('Reviewed manually while ML is unavailable.');
  await expect(confirmButton(dlg, 'Approve')).toBeDisabled();
  await dlg.getByRole('checkbox', { name: /UNAVAILABLE|INCOMPLETE/i }).first().check();
  await confirmButton(dlg, 'Approve').click();
  await expectDecided(rev.page, 'approve');

  // service back: Retry scoring on the first expense
  compose(['start', 'ml-service']);
  await waitHealthy('http://localhost:8080/healthz');
  for (let i = 0; i < 40; i++) { // wait for the container healthcheck
    if (compose(['ps', '--format', '{{.Health}}', 'ml-service']).includes('healthy')) break;
    await new Promise((r) => setTimeout(r, 3000));
  }
  await openReview(rev.page, t.id, down.id);
  const gen = (await mlOf(ra, t.id, down.id)).generation;
  await rev.page.getByRole('button', { name: 'Retry scoring' }).click();
  await rev.page.getByRole('dialog', { name: 'Retry ML scoring?' }).getByRole('button', { name: 'Retry scoring' }).click();
  await expect.poll(async () => (await mlOf(ra, t.id, down.id)).generation, { timeout: 30_000 }).toBeGreaterThan(gen); // re-queued
  const ok = await waitMl(ra, t.id, down.id, 1, 120_000);
  expect(ok.status).toBe('SUCCEEDED');
  const list = await ra.get(`/tenants/${t.id}/expenses/${down.id}/revisions/1/assessments/ml?includeAttempts=true`);
  const row = (list as any[]).find((x) => x.isActive);
  expect(row.attempts.length).toBeGreaterThanOrEqual(2); // earlier failed attempts remain listed
  expect(row.attempts.some((a: any) => a.status !== 'SUCCEEDED')).toBeTruthy();
  await rev.page.reload();
  await expect(rev.page.getByTestId('signal-ml')).toContainText(/Low risk|Elevated risk/);
  await rev.ctx.close();
  expect((await mlOf(ra, t.id, down.id)).status).toBe('SUCCEEDED');
});
