import { describe, expect, it } from 'vitest';
import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { server } from '@/test/server';
import { problem } from '@/test/handlers';
import { renderIn } from '@/test/render';
import { EXP, T, bundle, dupFound, dupNone, expense, mlElevated, mlLow, mlPending, policyOk, policyViolation } from '@/test/fixtures';
import { DecisionDialog } from './DecisionDialog';

const URL = `*/api/v1/tenants/${T}/expenses/${EXP}/revisions/1/assessments`;
const DECISIONS = `*/api/v1/tenants/${T}/expenses/${EXP}/decisions`;
const decisionResult = { id: 'd1', expenseId: EXP, revisionNo: 1, decision: 'APPROVE', reason: 'ok', acknowledgedSignals: [], decidedAt: '2026-11-25T14:12:03.004Z', expense: { status: 'APPROVED', version: 'v9' } };

function open(props: Partial<React.ComponentProps<typeof DecisionDialog>> = {}) {
  const onDecided = (() => undefined) as never;
  return renderIn(<DecisionDialog tenantId={T} expense={expense()} revisionNo={1} onClose={() => undefined} onDecided={onDecided} {...props} />);
}

const confirmBtn = () => screen.getByRole('button', { name: /Confirm approval|Confirm rejection|Send clarification request|^Confirm$/ });

describe('DecisionDialog acknowledgement logic', () => {
  it('lists only the signals present, none checked, and gates Confirm on reason + every acknowledgement (approve)', async () => {
    server.use(http.get(URL, () => HttpResponse.json(bundle({ policy: policyViolation, duplicate: dupFound, ml: mlPending }))));
    const user = userEvent.setup();
    open();
    await user.click(await screen.findByRole('radio', { name: 'Approve' }));
    const boxes = screen.getAllByRole('checkbox');
    expect(boxes).toHaveLength(3);
    expect(screen.getByLabelText(/policy VIOLATION \(excess CAD 330\.00\)/)).not.toBeChecked();
    expect(screen.getByLabelText(/POSSIBLE DUPLICATE/)).toBeInTheDocument();
    expect(screen.getByLabelText(/UNAVAILABLE assessment: ML scoring is PENDING/)).toBeInTheDocument();
    expect(screen.queryByLabelText(/ELEVATED ML risk/)).toBeNull();

    expect(confirmBtn()).toBeDisabled();
    expect(screen.getByText('Enter a reason.')).toBeInTheDocument();
    await user.type(screen.getByLabelText(/Reason \/ rationale/), '   ');
    expect(confirmBtn()).toBeDisabled(); // blank (whitespace) reason is not a reason
    await user.type(screen.getByLabelText(/Reason \/ rationale/), 'Pre-authorised by VP');
    expect(confirmBtn()).toBeDisabled();
    expect(screen.getByText('Acknowledge every listed signal to approve.')).toBeInTheDocument();
    for (const b of boxes.slice(0, 2)) await user.click(b);
    expect(confirmBtn()).toBeDisabled();
    await user.click(boxes[2] as HTMLElement);
    expect(confirmBtn()).toBeEnabled();
  });

  it('sends evidenceToken, expectedVersion, acknowledged codes and viewedExplanationId; trims the reason', async () => {
    server.use(http.get(URL, () => HttpResponse.json(bundle({ policy: policyViolation, duplicate: dupNone, ml: mlLow, evidenceToken: 'sha256:tok1' }))));
    let body: Record<string, unknown> | undefined;
    server.use(http.post(DECISIONS, async ({ request }) => { body = (await request.json()) as Record<string, unknown>; return HttpResponse.json(decisionResult, { status: 201 }); }));
    let decided = false;
    const user = userEvent.setup();
    open({ viewedExplanationId: 'ex-1', onDecided: (() => { decided = true; }) as never });
    await user.click(await screen.findByRole('radio', { name: 'Approve' }));
    await user.click(screen.getByLabelText(/policy VIOLATION/));
    await user.type(screen.getByLabelText(/Reason \/ rationale/), '  Approved by exception  ');
    await user.click(confirmBtn());
    await waitFor(() => expect(decided).toBe(true));
    expect(body).toEqual({
      decision: 'APPROVE', revisionNo: 1, expectedVersion: 'AAAAAAAAB9E=', evidenceToken: 'sha256:tok1', reason: 'Approved by exception',
      viewedExplanationId: 'ex-1', acknowledgedSignals: ['POLICY_VIOLATION'],
    });
  });

  it('requires no acknowledgement to reject or request clarification, only a reason', async () => {
    server.use(http.get(URL, () => HttpResponse.json(bundle({ policy: policyViolation, duplicate: dupFound, ml: mlElevated }))));
    let body: Record<string, unknown> | undefined;
    server.use(http.post(DECISIONS, async ({ request }) => { body = (await request.json()) as Record<string, unknown>; return HttpResponse.json({ ...decisionResult, decision: 'REJECT' }, { status: 201 }); }));
    const user = userEvent.setup();
    open();
    await user.click(await screen.findByRole('radio', { name: 'Reject' }));
    expect(confirmBtn()).toBeDisabled();
    await user.type(screen.getByLabelText(/Reason \/ rationale/), 'Not a business expense');
    expect(confirmBtn()).toBeEnabled();
    await user.click(confirmBtn());
    await waitFor(() => expect(body).toBeDefined());
    expect(body).not.toHaveProperty('acknowledgedSignals');
    expect(body).not.toHaveProperty('viewedExplanationId');
    expect(body?.decision).toBe('REJECT');
  });

  it('adopts the server requiredAcknowledgements set on 422 ACKNOWLEDGEMENT_REQUIRED', async () => {
    server.use(http.get(URL, () => HttpResponse.json(bundle({ policy: policyOk, duplicate: dupNone, ml: mlLow }))));
    server.use(http.post(DECISIONS, () => problem(422, 'ACKNOWLEDGEMENT_REQUIRED', { requiredAcknowledgements: ['POLICY_VIOLATION'], missingAcknowledgements: ['POLICY_VIOLATION'] })));
    const user = userEvent.setup();
    open();
    await user.click(await screen.findByRole('radio', { name: 'Approve' }));
    expect(screen.queryAllByRole('checkbox')).toHaveLength(0);
    await user.type(screen.getByLabelText(/Reason \/ rationale/), 'Looks fine');
    await user.click(confirmBtn());
    expect(await screen.findByLabelText(/policy VIOLATION/)).not.toBeChecked();
    expect(confirmBtn()).toBeDisabled();
    expect(screen.getByRole('alert', {})).toBeInTheDocument();
  });
});

describe('DecisionDialog 409 EVIDENCE_CHANGED refresh flow', () => {
  it('keeps the reason, clears acknowledgements, refetches evidence, re-asks the refreshed set and sends the new token', async () => {
    let changed = false;
    server.use(http.get(URL, () => HttpResponse.json(changed
      ? bundle({ policy: policyViolation, duplicate: dupNone, ml: mlLow, evidenceToken: 'sha256:tok2' })
      : bundle({ policy: policyViolation, duplicate: dupNone, ml: mlPending, evidenceToken: 'sha256:tok1' }))));
    const bodies: Record<string, unknown>[] = [];
    server.use(http.post(DECISIONS, async ({ request }) => {
      bodies.push((await request.json()) as Record<string, unknown>);
      if (bodies.length === 1) { changed = true; return problem(409, 'EVIDENCE_CHANGED', { currentEvidenceToken: 'sha256:tok2' }); }
      return HttpResponse.json(decisionResult, { status: 201 });
    }));
    let decided = false;
    const user = userEvent.setup();
    open({ onDecided: (() => { decided = true; }) as never });

    await user.click(await screen.findByRole('radio', { name: 'Approve' }));
    await user.type(screen.getByLabelText(/Reason \/ rationale/), 'Approved by exception');
    for (const b of screen.getAllByRole('checkbox')) await user.click(b); // policy violation + ML unavailable
    expect(screen.getAllByRole('checkbox')).toHaveLength(2);
    await user.click(confirmBtn());

    const banner = await screen.findByTestId('evidence-changed');
    expect(within(banner).getByText(/Evidence changed while you were deciding\. Review the updated evidence and confirm again/)).toBeInTheDocument();
    expect(within(banner).getByText(/ML risk: Scoring pending changed to Low risk/)).toBeInTheDocument();
    // reason kept, acknowledgements cleared, requirement set refreshed (ML now low: only the violation remains)
    expect(screen.getByLabelText(/Reason \/ rationale/)).toHaveValue('Approved by exception');
    await waitFor(() => expect(screen.getAllByRole('checkbox')).toHaveLength(1));
    expect(screen.getByLabelText(/policy VIOLATION/)).not.toBeChecked();
    expect(confirmBtn()).toBeDisabled();

    await user.click(screen.getByLabelText(/policy VIOLATION/));
    expect(confirmBtn()).toBeEnabled();
    await user.click(confirmBtn());
    await waitFor(() => expect(decided).toBe(true));
    expect(bodies).toHaveLength(2);
    expect(bodies[0]?.evidenceToken).toBe('sha256:tok1');
    expect(bodies[1]?.evidenceToken).toBe('sha256:tok2');
    expect(bodies[1]?.acknowledgedSignals).toEqual(['POLICY_VIOLATION']);
  });

  it('shows a readable message on STALE_VERSION and keeps the typed reason', async () => {
    server.use(http.get(URL, () => HttpResponse.json(bundle({ policy: policyOk, duplicate: dupNone, ml: mlLow }))));
    server.use(http.post(DECISIONS, () => problem(409, 'STALE_VERSION', { currentVersion: 'v-new' })));
    const user = userEvent.setup();
    open();
    await user.click(await screen.findByRole('radio', { name: 'Reject' }));
    await user.type(screen.getByLabelText(/Reason \/ rationale/), 'Duplicate claim');
    await user.click(confirmBtn());
    expect(await screen.findByText(/Someone else changed this item/)).toBeInTheDocument();
    expect(screen.getByLabelText(/Reason \/ rationale/)).toHaveValue('Duplicate claim');
  });

  it('maps a blank-reason VALIDATION_FAILED to the reason field', async () => {
    server.use(http.get(URL, () => HttpResponse.json(bundle({ policy: policyOk, duplicate: dupNone, ml: mlLow }))));
    server.use(http.post(DECISIONS, () => problem(422, 'VALIDATION_FAILED', { errors: [{ field: 'reason', code: 'REQUIRED', message: 'Reason is required.' }] })));
    const user = userEvent.setup();
    open();
    await user.click(await screen.findByRole('radio', { name: 'Reject' }));
    await user.type(screen.getByLabelText(/Reason \/ rationale/), 'x');
    await user.click(confirmBtn());
    expect(await screen.findByText(/Reason is required\./)).toBeInTheDocument();
  });
});
