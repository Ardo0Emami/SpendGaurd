import { test, expect } from '@playwright/test';
import { fixtures } from '../support/env';
import { compose } from '../support/docker';
import { Api, createAndSubmit, waitMl } from '../support/api';
import { login } from '../support/ui';

// Persistence: data, the registered/active model and the login all survive `docker compose restart` of the whole stack.
test('SC15 persistence across docker compose restart', async ({ page }) => {
  test.setTimeout(420_000);
  const f = fixtures();
  const t = f.tenants['acme-demo'];
  const ra = await Api.as(t.users.reviewer1);
  const queue = async () => (await ra.get(`/tenants/${t.id}/review-queue?size=1&status=SUBMITTED,APPROVED,REJECTED,NEEDS_CLARIFICATION`)).totalItems as number;
  const marker = await createAndSubmit(await Api.as(t.users.alice), t.id, { merchant: `SC15 Persist Stay ${Date.now()}`, amount: '131.00' });
  const nBefore = await queue();
  const g = f.tenants['globex-demo'];
  const gAll = (await (await Api.as(g.users.reviewer1)).get(`/tenants/${g.id}/review-queue?size=1&status=SUBMITTED,APPROVED,REJECTED,NEEDS_CLARIFICATION`)).totalItems as number;
  expect(nBefore + gAll).toBeGreaterThan(1000); // >= 1,000 seeded expenses across the two tenants

  compose(['restart']);

  const end = Date.now() + 360_000;
  let up = false;
  while (Date.now() < end && !up) {
    try {
      const r = await fetch('http://localhost:8080/api/v1/auth/csrf');
      if (r.status === 204) up = true;
    } catch { /* gateway restarting */ }
    if (!up) await new Promise((r) => setTimeout(r, 3000));
  }
  expect(up, 'stack back up after restart').toBeTruthy();

  await login(page, t.users.reviewer1); // accounts persisted
  const rb = await Api.as(t.users.reviewer1);
  expect((await rb.get(`/tenants/${t.id}/review-queue?size=1&status=SUBMITTED,APPROVED,REJECTED,NEEDS_CLARIFICATION`)).totalItems).toBe(nBefore);
  const e = await rb.get(`/tenants/${t.id}/expenses/${marker.id}`);
  expect(e.status).toBe('SUBMITTED');
  const models = await (await Api.as('admin@example.test')).get('/platform/models');
  expect((models.items ?? models).some((m: any) => m.status === 'ACTIVE')).toBeTruthy();
  // ML orchestration resumes: a new expense is scored by the real model after the restart
  const fresh = await createAndSubmit(await Api.as(t.users.alice), t.id, { merchant: `SC15 After Restart ${Date.now()}`, amount: '142.00' });
  const m = await waitMl(rb, t.id, fresh.id, 1, 180_000);
  expect(m.status).toBe('SUCCEEDED');
});
