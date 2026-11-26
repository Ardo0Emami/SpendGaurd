import { test, expect, type Locator, type Page } from '@playwright/test';
import { fixtures, PLATFORM_ADMIN } from '../support/env';
import { Api, createAndSubmit } from '../support/api';
import { axeScan, login, newSession } from '../support/ui';
import { expectDecided, openReview, waitMlSettled } from '../support/flows';

// Accessibility: axe (WCAG 2.1 A/AA) on the key screens, no serious or critical violations; and a decision recorded with the keyboard only.
async function focusByTab(page: Page, target: Locator, max = 200) {
  const h = await target.elementHandle();
  if (!h) throw new Error('target not found');
  for (let i = 0; i < max; i++) {
    if (await h.evaluate((el) => el === document.activeElement)) return;
    await page.keyboard.press('Tab');
  }
  throw new Error('could not reach the element with Tab');
}

test('A11Y axe scans of key screens: no serious/critical violations', async ({ browser }) => {
  test.setTimeout(240_000);
  const f = fixtures();
  const t = f.tenants['acme-demo'];

  const anon = await (await browser.newContext()).newPage();
  await anon.goto('/login');
  await expect(anon.getByRole('button', { name: 'Sign in' })).toBeVisible();
  await axeScan(anon, 'login');
  await anon.close();

  const rev = await newSession(browser, t.users.reviewer1);
  await rev.page.goto(`/t/${t.id}/review`);
  await expect(rev.page.getByRole('table').first()).toBeVisible();
  await axeScan(rev.page, 'review queue');
  await openReview(rev.page, t.id, f.scenarios['SCN-03-violation-680']);
  await waitMlSettled(rev.page);
  await axeScan(rev.page, 'review detail');
  await rev.page.getByRole('button', { name: 'Record decision' }).click();
  await expect(rev.page.getByRole('radio', { name: 'Approve' })).toBeVisible();
  await rev.page.waitForTimeout(600); // let the dialog's fade-in finish: axe must not measure contrast mid-transition
  await axeScan(rev.page, 'decision dialog');
  await rev.page.keyboard.press('Escape');
  await rev.page.goto(`/t/${t.id}/monitoring`);
  await expect(rev.page.getByText(/Attempted \d+/)).toBeVisible();
  await axeScan(rev.page, 'monitoring');
  await rev.ctx.close();

  const emp = await newSession(browser, t.users.alice);
  await emp.page.goto(`/t/${t.id}/expenses`);
  await expect(emp.page.getByRole('heading', { name: 'My expenses' })).toBeVisible();
  await axeScan(emp.page, 'my expenses');
  await emp.page.goto(`/t/${t.id}/expenses/new`);
  await expect(emp.page.getByLabel('Merchant')).toBeVisible();
  await axeScan(emp.page, 'expense form');
  await emp.ctx.close();

  const adm = await newSession(browser, t.users.admin);
  for (const [label, p] of [['members', 'admin/members'], ['policies', 'admin/policies'], ['policy editor', `admin/policies/${t.policyId}`], ['org units', 'admin/org-units']] as const) {
    await adm.page.goto(`/t/${t.id}/${p}`);
    await expect(adm.page.getByRole('heading', { level: 1 })).toBeVisible();
    await axeScan(adm.page, label);
  }
  await adm.ctx.close();

  const aud = await newSession(browser, t.users.auditor);
  await aud.page.goto(`/t/${t.id}/audit/events`);
  await expect(aud.page.getByRole('heading', { level: 1 })).toBeVisible();
  await axeScan(aud.page, 'audit events');
  await aud.ctx.close();

  const pa = await newSession(browser, PLATFORM_ADMIN);
  await pa.page.goto('/platform/tenants');
  await expect(pa.page.getByRole('table', { name: 'Tenants' })).toBeVisible();
  await axeScan(pa.page, 'platform tenants');
  await pa.ctx.close();
});

test('A11Y keyboard-only decision flow', async ({ page }) => {
  const t = fixtures().tenants['acme-demo'];
  const { id } = await createAndSubmit(await Api.as(t.users.alice), t.id, { merchant: `A11Y Keyboard Stay ${Date.now()}`, amount: '455.00' });
  await login(page, t.users.reviewer1);
  await openReview(page, t.id, id);
  await waitMlSettled(page);

  await focusByTab(page, page.getByRole('button', { name: 'Record decision' }));
  await page.keyboard.press('Enter');
  const dlg = page.getByRole('dialog', { name: /decision/i });
  await expect(dlg.getByRole('radio', { name: 'Approve' })).toBeVisible();
  await focusByTab(page, dlg.getByRole('radio', { name: 'Approve' }));
  await page.keyboard.press('Space');
  await expect(dlg.getByRole('radio', { name: 'Approve' })).toBeChecked();
  for (const cb of await dlg.getByRole('checkbox').all()) {
    await focusByTab(page, cb);
    await page.keyboard.press('Space');
  }
  await focusByTab(page, dlg.getByLabel('Reason / rationale'));
  await page.keyboard.type('Keyboard-only approval after review of the evidence.');
  const confirm = dlg.getByRole('button', { name: 'Confirm approval' });
  await expect(confirm).toBeEnabled();
  await focusByTab(page, confirm);
  await page.keyboard.press('Enter');
  await expectDecided(page, 'approve');
  // focus moves to the status banner after a decision (Doc/11)
  await expect(page.locator(':focus')).toContainText(/Decision recorded/);
});
