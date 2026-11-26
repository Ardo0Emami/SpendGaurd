import { describe, expect, it } from 'vitest';
import { screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { server } from '@/test/server';
import { problem } from '@/test/handlers';
import { renderIn } from '@/test/render';
import { EXP, T, expense } from '@/test/fixtures';
import { SubmitDialog } from './SubmitDialog';

const SUBMIT = `*/api/v1/tenants/${T}/expenses/${EXP}/submit`;
const ok = {
  expense: { id: EXP, status: 'SUBMITTED', version: 'v2', currentRevisionNo: 1 }, revisionNo: 1, submittedAt: '2026-11-25T14:05:40.120Z',
  assessments: { policy: { overall: 'COMPLIANT', incomplete: false, reasons: [] }, duplicate: { status: 'NO_MATCH', matchType: null, matches: [] }, ml: { id: 'ml', status: 'PENDING', score: null } },
};

describe('SubmitDialog idempotency', () => {
  it('reuses the same Idempotency-Key when the same submit is retried after a transport failure', async () => {
    const seen: { key: string | null; csrf: string | null; body: unknown }[] = [];
    server.use(http.post(SUBMIT, async ({ request }) => {
      seen.push({ key: request.headers.get('Idempotency-Key'), csrf: request.headers.get('X-XSRF-TOKEN'), body: await request.json() });
      return seen.length === 1 ? problem(503, 'SERVICE_UNAVAILABLE') : HttpResponse.json(ok, { headers: { 'Idempotent-Replayed': 'true' } });
    }));
    const user = userEvent.setup();
    renderIn(<SubmitDialog tenantId={T} expense={expense({ status: 'DRAFT' })} onClose={() => undefined} />, { roles: ['EMPLOYEE'] });

    await user.click(screen.getByRole('button', { name: 'Submit' }));
    expect(await screen.findByText(/The service is temporarily unavailable/)).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Retry submit' }));
    expect(await screen.findByText(/Risk assessment pending/)).toBeInTheDocument();

    expect(seen).toHaveLength(2);
    expect(seen[0]?.key).toMatch(/^[0-9a-f-]{16,64}$/i);
    expect(seen[1]?.key).toBe(seen[0]?.key);
    expect(seen[0]?.csrf).toBe('test-csrf-token');
    expect(seen[0]?.body).toEqual({ expectedVersion: 'AAAAAAAAB9E=' });
    expect(screen.queryByText(/low risk/i)).toBeNull(); // pending never implies an outcome
  });

  it('generates a new key for a new dialog open (a new submit is a new request)', async () => {
    const keys: (string | null)[] = [];
    server.use(http.post(SUBMIT, ({ request }) => { keys.push(request.headers.get('Idempotency-Key')); return problem(503, 'SERVICE_UNAVAILABLE'); }));
    const user = userEvent.setup();
    const first = renderIn(<SubmitDialog tenantId={T} expense={expense({ status: 'DRAFT' })} onClose={() => undefined} />, { roles: ['EMPLOYEE'] });
    await user.click(screen.getByRole('button', { name: 'Submit' }));
    await waitFor(() => expect(keys).toHaveLength(1));
    first.unmount();
    renderIn(<SubmitDialog tenantId={T} expense={expense({ status: 'DRAFT' })} onClose={() => undefined} />, { roles: ['EMPLOYEE'] });
    await user.click(screen.getByRole('button', { name: 'Submit' }));
    await waitFor(() => expect(keys).toHaveLength(2));
    expect(keys[1]).not.toBe(keys[0]);
  });

  it('waits and retries with the same key on 409 IDEMPOTENCY_IN_PROGRESS', async () => {
    const keys: (string | null)[] = [];
    server.use(http.post(SUBMIT, ({ request }) => {
      keys.push(request.headers.get('Idempotency-Key'));
      return keys.length === 1 ? problem(409, 'IDEMPOTENCY_IN_PROGRESS') : HttpResponse.json(ok);
    }));
    const user = userEvent.setup();
    renderIn(<SubmitDialog tenantId={T} expense={expense({ status: 'DRAFT' })} onClose={() => undefined} />, { roles: ['EMPLOYEE'] });
    await user.click(screen.getByRole('button', { name: 'Submit' }));
    expect(await screen.findByText(/Risk assessment pending/, {}, { timeout: 5000 })).toBeInTheDocument();
    expect(keys).toHaveLength(2);
    expect(keys[1]).toBe(keys[0]);
  });

  it('takes a fresh key after STALE_VERSION so the changed request is not a replay', async () => {
    const keys: (string | null)[] = [];
    server.use(http.post(SUBMIT, ({ request }) => { keys.push(request.headers.get('Idempotency-Key')); return problem(409, 'STALE_VERSION', { currentVersion: 'v3' }); }));
    const user = userEvent.setup();
    renderIn(<SubmitDialog tenantId={T} expense={expense({ status: 'DRAFT' })} onClose={() => undefined} />, { roles: ['EMPLOYEE'] });
    await user.click(screen.getByRole('button', { name: 'Submit' }));
    await screen.findByText(/Someone else changed this item/);
    await user.click(screen.getByRole('button', { name: 'Retry submit' }));
    await waitFor(() => expect(keys).toHaveLength(2));
    expect(keys[1]).not.toBe(keys[0]);
  });
});
