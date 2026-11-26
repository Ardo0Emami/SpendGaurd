import { test, expect } from '@playwright/test';
import { fixtures, PLATFORM_ADMIN } from '../support/env';
import { Api, createAndSubmit, newTenant } from '../support/api';
import { newSession } from '../support/ui';

// SC10: similar records exist in tenants A and B. A user of A guessing B's ids (URL or API) gets the same "not found" as for a nonexistent id; no
// cross-tenant duplicate match; suspending a tenant blocks its active sessions.
test('SC10 tenant isolation: URL and API guessing, no cross-tenant duplicate, suspension blocks sessions', async ({ browser }) => {
  const f = fixtures();
  const A = f.tenants['acme-demo'];
  const B = f.tenants['globex-demo'];
  const aId = f.scenarios['SCN-10-isolation-acme'];
  const bId = f.scenarios['SCN-10-isolation-globex'];
  const ghost = '01a218ee-0000-7000-8000-000000000000';

  const rev = await newSession(browser, A.users.reviewer1);
  // B's tenant path
  await rev.page.goto(`/t/${B.id}/review/${bId}`);
  await expect(rev.page.getByText(/does not exist, or you do not have access/i)).toBeVisible();
  // B's expense id under A's tenant path
  await rev.page.goto(`/t/${A.id}/review/${bId}`);
  await expect(rev.page.getByText(/Not found, or you do not have access|does not exist, or you do not have access/i).first()).toBeVisible();
  await expect(rev.page.locator('main')).not.toContainText('SCN-10-isolation-twin');
  // a nonexistent id looks identical
  await rev.page.goto(`/t/${A.id}/review/${ghost}`);
  await expect(rev.page.getByText(/Not found, or you do not have access|does not exist, or you do not have access/i).first()).toBeVisible();

  // API helper: identical 404 bodies (apart from instance/correlation) for foreign and nonexistent
  const api = await Api.as(A.users.reviewer1);
  const foreignTenant = await api.raw('GET', `/tenants/${B.id}/expenses/${bId}`);
  const foreignExpense = await api.raw('GET', `/tenants/${A.id}/expenses/${bId}`);
  const missing = await api.raw('GET', `/tenants/${A.id}/expenses/${ghost}`);
  for (const r of [foreignTenant, foreignExpense, missing]) expect(r.status).toBe(404);
  expect(foreignExpense.body.code).toBe(missing.body.code);
  expect(foreignExpense.body.title).toBe(missing.body.title);
  expect((await api.raw('GET', `/tenants/${A.id}/expenses/${bId}/revisions/1/assessments`)).status).toBe(404);
  expect((await api.raw('GET', `/tenants/${B.id}/review-queue`)).status).toBe(404);

  // same merchant, amount and date in both tenants: neither is flagged against the other
  for (const [t, id, who] of [[A, aId, A.users.reviewer1], [B, bId, B.users.reviewer1]] as const) {
    const a = await (await Api.as(who)).get(`/tenants/${t.id}/expenses/${id}/revisions/1/assessments/duplicate`);
    expect(a.status).toBe('NO_MATCH');
  }
  await rev.ctx.close();

  // suspension blocks an already-active session
  const t = await newTenant();
  const emp = await newSession(browser, t.users.alice);
  await emp.page.goto(`/t/${t.tenantId}/expenses`);
  await expect(emp.page.getByRole('heading', { name: 'My expenses' })).toBeVisible();
  const pa = await Api.as(PLATFORM_ADMIN);
  const td = await pa.get(`/platform/tenants/${t.tenantId}`);
  await pa.call('POST', `/platform/tenants/${t.tenantId}/suspend`, { reason: 'e2e isolation check', expectedVersion: td.version });
  const blocked = await (await Api.as(t.users.alice).catch(() => null))?.raw('GET', `/tenants/${t.tenantId}/expenses`);
  if (blocked) expect([401, 403, 404]).toContain(blocked.status);
  await emp.page.reload();
  await expect(emp.page.getByRole('alert').filter({ hasText: /suspended/i })).toBeVisible();
  const again = await pa.get(`/platform/tenants/${t.tenantId}`);
  await pa.call('POST', `/platform/tenants/${t.tenantId}/activate`, { expectedVersion: again.version });
  await emp.ctx.close();
});
