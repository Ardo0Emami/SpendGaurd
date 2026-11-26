import { test, expect } from '@playwright/test';
import { fixtures } from '../support/env';
import { Api, createAndSubmit, isoDaysAgo } from '../support/api';
import { newSession } from '../support/ui';
import { openReview } from '../support/flows';

// SC04: a second matching submission (also under a normalisation variant of the merchant name) is flagged POSSIBLE_DUPLICATE with a reference
// to the first; the status stays SUBMITTED (no automatic rejection).
test('SC04 possible duplicate: flagged with reference, stays SUBMITTED, normalisation variant', async ({ browser }) => {
  const t = fixtures().tenants['acme-demo'];
  const bob = await Api.as(t.users.bob);
  const key = Date.now();
  const date = isoDaysAgo(4);
  const first = await createAndSubmit(bob, t.id, { merchant: `SC04 Bistro ${key}`, amount: '47.35', category: 'MEALS', date });
  const second = await createAndSubmit(bob, t.id, { merchant: `  sc04   BISTRO   ${key} `, amount: '47.35', category: 'MEALS', date });
  expect(second.submit.assessments.duplicate.status).toBe('POSSIBLE_DUPLICATE');

  const rev = await newSession(browser, t.users.reviewer1);
  await openReview(rev.page, t.id, second.id);
  const dup = rev.page.getByTestId('signal-duplicate');
  await expect(dup).toContainText('Possible duplicate');
  await expect(dup.locator(`a[href$="${first.id}"]`)).toBeVisible(); // reference to the first expense
  const e = await (await Api.as(t.users.reviewer1)).get(`/tenants/${t.id}/expenses/${second.id}`);
  expect(e.status).toBe('SUBMITTED');
  // the queue (read model) carries the same flag
  const q = await (await Api.as(t.users.reviewer1)).get(`/tenants/${t.id}/review-queue?possibleDuplicate=true&size=100&sort=submittedAt,desc`);
  expect(q.items.map((i: any) => i.id)).toContain(second.id);
  await rev.ctx.close();
});
