import { test, expect, type Browser, type Page } from '@playwright/test';
import { PASSWORD, PLATFORM_ADMIN } from '../support/env';
import { login, newSession, submitViaUi } from '../support/ui';
import { isoDaysAgo } from '../support/api';
import { openReview } from '../support/flows';

// SC00 (AC-12.1): the whole tenant setup through the real UI: platform admin creates a tenant, the first admin redeems the invitation, then
// configures org units, invites an employee and a reviewer (each redeems), publishes a policy; an expense then flows through it.
const slug = 'ui-' + Date.now().toString(36);

async function readInvitationLink(page: Page): Promise<string> {
  const link = page.getByLabel(/Invitation link/);
  await expect(link).toBeVisible();
  return link.inputValue();
}

async function redeem(browser: Browser, link: string, name: string) {
  const ctx = await browser.newContext();
  const page = await ctx.newPage();
  await page.goto(link);
  await expect(page.getByRole('heading', { name: 'Accept invitation' })).toBeVisible();
  await expect(page).not.toHaveURL(/token=/); // the fragment token is removed from the address bar
  await page.getByLabel('Your name').fill(name);
  await page.getByLabel('Password', { exact: false }).first().fill(PASSWORD);
  await page.getByRole('button', { name: 'Create account and join' }).click();
  await expect(page).not.toHaveURL(/invitations\/accept/);
  return { ctx, page };
}

test('SC00 setup: tenant lifecycle, invitations, org unit, policy publish, first expense', async ({ browser }) => {
  test.setTimeout(240_000);
  const email = (who: string) => `${who}@${slug}.example.test`;

  // --- platform admin creates the tenant
  const pa = await newSession(browser, PLATFORM_ADMIN);
  await pa.page.goto('/platform/tenants');
  await pa.page.getByRole('button', { name: 'Create tenant' }).click();
  const dlg = pa.page.getByRole('dialog', { name: 'Create tenant' });
  await dlg.getByLabel('Slug').fill(slug);
  await dlg.getByLabel('Display name').fill('UI Setup ' + slug);
  await dlg.getByLabel('First administrator email').fill(email('admin'));
  await dlg.getByLabel('First administrator name').fill('UI Admin');
  await dlg.getByRole('button', { name: 'Create tenant' }).click();
  const adminLink = await readInvitationLink(pa.page);
  await pa.page.getByRole('button', { name: 'Done' }).click();
  await expect(pa.page.getByRole('table', { name: 'Tenants' })).toContainText(slug);
  await pa.ctx.close();

  // --- first tenant admin redeems the invitation and is signed in
  const admin = await redeem(browser, adminLink, 'UI Admin');
  const page = admin.page;
  const tenantId = (await page.evaluate(() => fetch('/api/v1/me').then((r) => r.json()))).memberships[0].tenantId as string;

  // --- org unit
  await page.goto(`/t/${tenantId}/admin/org-units`);
  await page.getByRole('button', { name: 'Add org unit' }).click();
  await page.getByRole('dialog').getByLabel('Name').fill('Finance');
  await page.getByRole('dialog').getByRole('button', { name: 'Save' }).click();
  await expect(page.getByRole('list', { name: 'Organisation units' })).toContainText('Finance');

  // --- invite employee and reviewer, each redeems
  const invite = async (who: string, name: string, role: 'Employee' | 'Reviewer') => {
    await page.goto(`/t/${tenantId}/admin/members`);
    await page.getByRole('button', { name: 'Invite member' }).click();
    const d = page.getByRole('dialog', { name: 'Invite member' });
    await d.getByLabel('Email').fill(email(who));
    await d.getByLabel('Name').fill(name);
    await d.getByLabel('Grade').selectOption({ index: 1 });
    await d.getByLabel('Org unit').selectOption({ label: 'Finance' });
    if (role === 'Reviewer') {
      await d.getByRole('checkbox', { name: /Employee/i }).uncheck();
      await d.getByRole('checkbox', { name: /Reviewer/i }).check();
    }
    await d.getByRole('button', { name: 'Create invitation' }).click();
    const link = await readInvitationLink(page);
    await page.keyboard.press('Escape');
    return link;
  };
  const empLink = await invite('employee', 'UI Employee', 'Employee');
  const revLink = await invite('reviewer', 'UI Reviewer', 'Reviewer');
  await page.goto(`/t/${tenantId}/admin/members`);
  await expect(page.getByRole('table', { name: 'Members' })).toContainText(/Invited|INVITED/i);
  const emp = await redeem(browser, empLink, 'UI Employee');
  const rev = await redeem(browser, revLink, 'UI Reviewer');
  await page.reload();
  await expect(page.getByRole('table', { name: 'Members' })).toContainText(email('employee'));

  // --- policy: create, draft, rule, publish
  await page.goto(`/t/${tenantId}/admin/policies`);
  await page.getByRole('button', { name: 'Create policy' }).click();
  await page.getByRole('dialog').getByLabel('Name').fill('Travel policy');
  await page.getByRole('dialog').getByRole('button', { name: 'Create' }).click();
  await page.getByRole('link', { name: 'Travel policy' }).click();
  await page.getByRole('button', { name: 'New draft', exact: true }).click();
  await page.getByRole('dialog').getByLabel('Effective from').fill('2024-11-01');
  await page.getByRole('dialog').getByRole('button', { name: 'Create draft' }).click();
  await page.getByRole('button', { name: 'Add rule' }).click();
  const rd = page.getByRole('dialog', { name: 'Add rule' });
  await rd.getByLabel('Category').selectOption('HOTEL');
  await rd.getByLabel('Limit amount').fill('350.00');
  await rd.getByRole('button', { name: 'Save rule' }).click();
  await page.getByRole('button', { name: 'Save draft' }).click();
  await page.getByRole('button', { name: 'Publish' }).click();
  await page.getByRole('dialog', { name: 'Publish this version?' }).getByRole('button', { name: 'Publish' }).click();
  await expect(page.getByRole('navigation', { name: 'Version timeline' })).toContainText(/Published/i);

  // --- the configured tenant works: employee submits through the UI, reviewer sees the policy result
  const id = await submitViaUi(emp.page, tenantId, { merchant: 'UI Setup Hotel', amount: '120.00', category: 'HOTEL', date: isoDaysAgo(2) });
  await openReview(rev.page, tenantId, id);
  await expect(rev.page.getByTestId('signal-policy')).toContainText('Within limits');
  for (const s of [admin, emp, rev]) await s.ctx.close();
  // the platform admin's new tenant is also listed with its slug
  void login;
});
