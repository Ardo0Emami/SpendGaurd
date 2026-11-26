import { expect, type Page, type BrowserContext, type Browser } from '@playwright/test';
import AxeBuilder from '@axe-core/playwright';
import { PASSWORD } from './env';

export async function login(page: Page, email: string, password = PASSWORD) {
  await page.goto('/login');
  await page.getByLabel('Email').fill(email);
  await page.getByLabel('Password').fill(password);
  await page.getByRole('button', { name: 'Sign in' }).click();
  await expect(page).not.toHaveURL(/\/login/);
}

export async function newSession(browser: Browser, email: string): Promise<{ ctx: BrowserContext; page: Page }> {
  const ctx = await browser.newContext();
  const page = await ctx.newPage();
  await login(page, email);
  return { ctx, page };
}

export async function axeScan(page: Page, label: string) {
  const r = await new AxeBuilder({ page }).withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa']).analyze();
  const bad = r.violations.filter((v) => v.impact === 'serious' || v.impact === 'critical');
  expect(bad.map((v) => `${label}: ${v.id} (${v.impact}) ${v.nodes.length} node(s) ${v.nodes[0]?.target}`), `axe ${label}`).toEqual([]);
}

/** Employee creates and submits an expense through the real form. Returns the expense id taken from the URL. */
export async function submitViaUi(page: Page, tenantId: string, e: { merchant: string; amount: string; category: string; date: string; currency?: string; country?: string; description?: string }) {
  await page.goto(`/t/${tenantId}/expenses/new`);
  await page.getByLabel('Transaction date').fill(e.date);
  await page.getByLabel('Category').selectOption(e.category);
  await page.getByLabel('Merchant').fill(e.merchant);
  await page.getByLabel('Amount', { exact: true }).fill(e.amount);
  if (e.currency) await page.getByLabel('Currency').selectOption(e.currency);
  await page.getByLabel('Country (ISO 2-letter)').fill(e.country ?? 'CA');
  if (e.description) await page.getByLabel('Description').fill(e.description);
  await page.getByRole('button', { name: 'Submit', exact: true }).first().click();
  const dlg = page.getByRole('dialog');
  await dlg.getByRole('button', { name: 'Submit', exact: true }).click();
  await expect(dlg.getByText(/Submitted\./)).toBeVisible();
  await dlg.getByRole('button', { name: 'Close' }).click();
  await expect(page).toHaveURL(/\/expenses\/[0-9a-f-]{36}/);
  return page.url().match(/expenses\/([0-9a-f-]{36})/)![1];
}
