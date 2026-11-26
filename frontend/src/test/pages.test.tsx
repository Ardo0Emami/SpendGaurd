import { describe, expect, it } from 'vitest';
import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { axe } from 'vitest-axe';
import { server } from '@/test/server';
import { page, problem } from '@/test/handlers';
import { renderApp } from '@/test/render';
import { EXP, T, expense, explanationGenerated, meWith, mlFailed, mlLow, mlPending, MEMBERSHIP } from '@/test/fixtures';

const noContrast = { rules: { 'color-contrast': { enabled: false } } };
const ML = `*/api/v1/tenants/${T}/expenses/${EXP}/revisions/1/assessments/ml`;
const EXPL = `*/api/v1/tenants/${T}/expenses/${EXP}/revisions/1/explanations`;
const me = (roles: string[]) => http.get('*/api/v1/me', () => HttpResponse.json(meWith(roles)));
const DETAIL = `/t/${T}/review/${EXP}`;

describe('review detail page', () => {
  it('shows the five evidence regions in order, each separately headed', async () => {
    server.use(http.get(ML, () => HttpResponse.json([mlFailed])));
    renderApp(DETAIL);
    await screen.findByTestId('signal-policy');
    await screen.findByTestId('signal-duplicate');
    await screen.findByTestId('signal-ml');
    await screen.findByTestId('evidence-summary');
    await screen.findByTestId('signal-ai');
    const order = ['signal-policy', 'signal-duplicate', 'signal-ml', 'signal-evidence', 'signal-ai'].map((id) => screen.getByTestId(id));
    for (let i = 1; i < order.length; i++) expect(order[i - 1]?.compareDocumentPosition(order[i] as Node) ?? 0).toBe(Node.DOCUMENT_POSITION_FOLLOWING);
    const ml = screen.getByTestId('signal-ml');
    expect(within(ml).getByText('Scoring failed')).toBeInTheDocument();
    expect(ml.textContent).not.toMatch(/Low risk|\b0\.00\b/);
    // the deterministic summary is shown even though the AI panel exists, and is separate from it
    expect(within(screen.getByTestId('evidence-summary')).getByText(/HOTEL expense of CAD 680\.00 exceeds/)).toBeInTheDocument();
  });

  it('one failing dependency does not blank the other panels', async () => {
    server.use(http.get(`*/api/v1/tenants/${T}/expenses/${EXP}/revisions/1/evidence-summary`, () => problem(500, 'INTERNAL_ERROR')));
    renderApp(DETAIL);
    expect(await screen.findByText('The evidence summary could not be loaded')).toBeInTheDocument();
    expect(await screen.findByTestId('signal-policy')).toBeInTheDocument();
    expect(await screen.findByTestId('signal-ml')).toBeInTheDocument();
  });

  it('offers retry for FAILED ML, sends an Idempotency-Key and reuses it for a retried click', async () => {
    server.use(http.get(ML, () => HttpResponse.json([mlFailed])));
    const keys: (string | null)[] = [];
    server.use(http.post(`${ML}/${mlFailed.id}/retry`, ({ request }) => {
      keys.push(request.headers.get('Idempotency-Key'));
      return keys.length === 1 ? problem(503, 'SERVICE_UNAVAILABLE') : HttpResponse.json({ ...mlFailed, status: 'PENDING', generation: 2 });
    }));
    const user = userEvent.setup();
    renderApp(DETAIL);
    await user.click(await screen.findByRole('button', { name: 'Retry scoring' }));
    const dlg = await screen.findByRole('dialog');
    await user.click(within(dlg).getByRole('button', { name: 'Retry scoring' }));
    await within(dlg).findByText(/temporarily unavailable/);
    await user.click(within(dlg).getByRole('button', { name: 'Retry scoring' }));
    await waitFor(() => expect(keys).toHaveLength(2));
    expect(keys[0]).toBeTruthy();
    expect(keys[1]).toBe(keys[0]);
  });

  it('disables retry and reassess while PENDING, offers only reassess when SUCCEEDED', async () => {
    server.use(http.get(ML, () => HttpResponse.json([mlPending])));
    const a = renderApp(DETAIL);
    expect(await screen.findByRole('button', { name: 'Retry scoring' })).toBeDisabled();
    expect(screen.getByRole('button', { name: 'Reassess' })).toBeDisabled();
    expect(screen.getByText('Scoring in progress', { selector: 'span' })).toBeInTheDocument();
    a.unmount();
    server.use(http.get(ML, () => HttpResponse.json([mlLow])));
    renderApp(DETAIL);
    expect(await screen.findByRole('button', { name: 'Reassess' })).toBeEnabled();
    expect(screen.queryByRole('button', { name: 'Retry scoring' })).toBeNull();
  });

  it('hides retry/reassess and blocks the decision on the reviewer\'s own expense', async () => {
    server.use(http.get(`*/api/v1/tenants/${T}/expenses/${EXP}`, () => HttpResponse.json(expense({ employeeMembershipId: MEMBERSHIP }))));
    server.use(http.get(ML, () => HttpResponse.json([mlFailed])));
    renderApp(DETAIL);
    expect(await screen.findByText('You cannot decide your own expense.')).toBeInTheDocument();
    await screen.findByTestId('signal-ml');
    expect(screen.queryByRole('button', { name: 'Retry scoring' })).toBeNull();
    expect(screen.queryByRole('button', { name: 'Reassess' })).toBeNull();
    expect(screen.queryByRole('button', { name: 'Record decision' })).toBeNull();
    expect(screen.queryByRole('button', { name: 'Generate explanation' })).toBeNull();
  });

  it('requests an explanation without an Idempotency-Key, disables the button in flight and never auto-retries', async () => {
    server.use(http.get(EXPL, () => HttpResponse.json({ items: [] })));
    let calls = 0; let key: string | null = 'unset';
    server.use(http.post(EXPL, async ({ request }) => {
      calls += 1; key = request.headers.get('Idempotency-Key');
      await new Promise((r) => setTimeout(r, 150));
      return problem(429, 'EXPLANATION_RATE_LIMITED');
    }));
    const user = userEvent.setup();
    renderApp(DETAIL);
    const btn = await screen.findByRole('button', { name: 'Generate explanation' });
    await user.click(btn);
    await waitFor(() => expect(screen.getByRole('button', { name: 'Generate explanation' })).toBeDisabled());
    expect(await screen.findByText(/Too many explanation requests/)).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Generate explanation' })).toBeDisabled(); // rate limited: disabled
    expect(screen.getByText(/deterministic evidence summary above is still available/i)).toBeInTheDocument();
    expect(calls).toBe(1);
    expect(key).toBeNull();
  });

  it('marks a stale explanation as out of date with Regenerate, and lists the AI content as AI-generated', async () => {
    server.use(http.get(EXPL, () => HttpResponse.json({ items: [{ ...explanationGenerated, current: false, stale: true, staleReason: 'EVIDENCE_CHANGED' }] })));
    renderApp(DETAIL);
    expect(await screen.findByText('Out of date')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Regenerate' })).toBeEnabled();
    expect(screen.getByText('AI-generated summary')).toBeInTheDocument();
  });

  it('opens the decision dialog and returns the decision to the status banner', async () => {
    server.use(http.get(`*/api/v1/tenants/${T}/expenses/${EXP}/revisions/1/assessments`, () => HttpResponse.json({
      policy: { overall: 'COMPLIANT', incomplete: false, reasons: [] }, duplicate: { status: 'NO_MATCH', matchType: null, matches: [] }, ml: mlLow, evidenceToken: 'sha256:t',
    })));
    server.use(http.post(`*/api/v1/tenants/${T}/expenses/${EXP}/decisions`, () => HttpResponse.json({
      id: 'd', expenseId: EXP, revisionNo: 1, decision: 'REJECT', reason: 'no', acknowledgedSignals: [], decidedAt: '2026-11-25T14:12:03.004Z', expense: { status: 'REJECTED', version: 'v' },
    }, { status: 201 })));
    const user = userEvent.setup();
    renderApp(DETAIL);
    await user.click(await screen.findByRole('button', { name: 'Record decision' }));
    await user.click(await screen.findByRole('radio', { name: 'Reject' }));
    await user.type(screen.getByLabelText(/Reason \/ rationale/), 'Not business related');
    await user.click(screen.getByRole('button', { name: 'Confirm rejection' }));
    expect((await screen.findAllByText(/Decision recorded: reject/)).length).toBeGreaterThan(0);
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  });

  it('has no axe violations', async () => {
    const { container } = renderApp(DETAIL);
    await screen.findByTestId('signal-ai');
    await screen.findByText('Reviewer feedback');
    expect(await axe(container, noContrast)).toHaveNoViolations();
  });
});

describe('page-level accessibility', () => {
  it('login', async () => {
    server.use(http.get('*/api/v1/me', () => problem(401, 'AUTHENTICATION_REQUIRED')));
    const { container } = renderApp('/login');
    await screen.findByRole('heading', { name: 'Sign in' });
    expect(await axe(container, noContrast)).toHaveNoViolations();
  });

  it('review queue (with unavailable ML in the list)', async () => {
    const { container } = renderApp(`/t/${T}/review`);
    expect(await screen.findByText('ML: Scoring pending')).toBeInTheDocument();
    expect(screen.queryByText(/ML: Low/)).toBeNull();
    expect(await axe(container, noContrast)).toHaveNoViolations();
  });

  it('employee expense list and empty state', async () => {
    server.use(me(['EMPLOYEE']));
    const { container } = renderApp(`/t/${T}/expenses`);
    expect(await screen.findByText('You have no expenses yet')).toBeInTheDocument();
    expect(await axe(container, noContrast)).toHaveNoViolations();
  });

  it('expense editor form', async () => {
    server.use(me(['EMPLOYEE']));
    const { container } = renderApp(`/t/${T}/expenses/new`);
    expect(await screen.findByRole('heading', { name: 'New expense' })).toBeInTheDocument();
    await screen.findByLabelText(/Category/);
    expect(await axe(container, noContrast)).toHaveNoViolations();
  });

  it('monitoring dashboard', async () => {
    const { container } = renderApp(`/t/${T}/monitoring`);
    await screen.findByText(/Feedback recorded up to/);
    expect(await axe(container, noContrast)).toHaveNoViolations();
  });

  it('review queue empty-state filtering offers to clear filters', async () => {
    server.use(http.get(`*/api/v1/tenants/${T}/review-queue`, () => HttpResponse.json(page([]))));
    renderApp(`/t/${T}/review?category=HOTEL`);
    expect(await screen.findByText('No expenses match these filters')).toBeInTheDocument();
    expect(screen.getAllByRole('button', { name: 'Clear filters' }).length).toBeGreaterThan(0);
  });
});
