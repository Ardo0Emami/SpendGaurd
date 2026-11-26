import { expect, type Locator, type Page } from '@playwright/test';

/** Opens the reviewer detail page of an expense. */
export async function openReview(page: Page, tenantId: string, expenseId: string) {
  await page.goto(`/t/${tenantId}/review/${expenseId}`);
  await expect(page.getByTestId('signal-policy')).toBeVisible();
}

/** Opens the decision dialog and waits until the current evidence is loaded. */
export async function openDecision(page: Page) {
  await page.getByRole('button', { name: 'Record decision' }).click();
  const dlg = page.getByRole('dialog', { name: /decision/i });
  await expect(dlg.getByRole('radio', { name: 'Approve' })).toBeVisible();
  return dlg;
}

/** Record a decision through the dialog. `acks` are matched by checkbox label substring. */
export async function decide(page: Page, decision: 'Approve' | 'Reject' | 'Request clarification', reason: string, acks: RegExp[] = []) {
  const dlg = await openDecision(page);
  await dlg.getByRole('radio', { name: decision }).check();
  for (const a of acks) await dlg.getByRole('checkbox', { name: a }).check();
  if (decision === 'Approve') await acknowledgeAll(dlg); // approval needs every applicable acknowledgement (e.g. an ELEVATED or unavailable ML signal)
  await dlg.getByLabel('Reason / rationale').fill(reason);
  return dlg;
}

const CONFIRM = { Approve: 'Confirm approval', Reject: 'Confirm rejection', 'Request clarification': 'Send clarification request' } as const;
export const confirmButton = (dlg: Locator, d: keyof typeof CONFIRM) => dlg.getByRole('button', { name: CONFIRM[d] });

export async function waitMlSettled(page: Page) {
  await expect(page.getByTestId('signal-ml')).not.toContainText(/Scoring pending/, { timeout: 90_000 });
}

/** Waits for the success banner after a decision (the same text is also announced in a live region, hence first()). */
export async function expectDecided(page: Page, what: 'approve' | 'reject' | 'request clarification') {
  await expect(page.getByText(new RegExp(`Decision recorded: ${what}`, 'i')).first()).toBeVisible();
}

/** Ticks every acknowledgement the dialog lists (the dialog asks for exactly the applicable ones). */
export async function acknowledgeAll(dlg: Locator) {
  for (const c of await dlg.getByRole('checkbox').all()) await c.check();
}
