import { describe, expect, it, vi } from 'vitest';
import { http, HttpResponse } from 'msw';
import { server } from '@/test/server';
import { problem } from '@/test/handlers';
import { baseQuery } from './baseApi';
import { messageFor } from './problems';
import type { ApiError } from './types';

// eslint-disable-next-line @typescript-eslint/no-explicit-any
const run = (req: Parameters<typeof baseQuery>[0]) => baseQuery(req, { dispatch: vi.fn(), signal: new AbortController().signal, abort: () => undefined, getState: () => ({}), endpoint: 'x', type: 'query', extra: undefined } as any, {});

describe('baseQuery', () => {
  it('sends the CSRF header and a correlation id on non-safe methods only', async () => {
    const seen: Record<string, string | null> = {};
    server.use(
      http.post('*/api/v1/x', ({ request }) => { seen.postCsrf = request.headers.get('X-XSRF-TOKEN'); seen.corr = request.headers.get('X-Correlation-Id'); seen.idem = request.headers.get('Idempotency-Key'); return new HttpResponse(null, { status: 204 }); }),
      http.get('*/api/v1/x', ({ request }) => { seen.getCsrf = request.headers.get('X-XSRF-TOKEN'); return HttpResponse.json({ ok: true }); }),
    );
    await run({ url: '/x', method: 'POST', body: {}, idempotencyKey: 'key-0123456789abcdef' });
    await run({ url: '/x' });
    expect(seen.postCsrf).toBe('test-csrf-token');
    expect(seen.corr).toMatch(/^[A-Za-z0-9-]{8,64}$/);
    expect(seen.idem).toBe('key-0123456789abcdef');
    expect(seen.getCsrf).toBeNull();
  });

  it('normalises problem+json into ApiError and keeps extensions', async () => {
    server.use(http.post('*/api/v1/x', () => problem(409, 'EVIDENCE_CHANGED', { currentEvidenceToken: 'sha256:new', detail: 'changed' })));
    const r = await run({ url: '/x', method: 'POST', body: {} });
    const e = r.error as ApiError;
    expect(e).toMatchObject({ status: 409, code: 'EVIDENCE_CHANGED', correlationId: 'corr-12345678', detail: 'changed' });
    expect(e.extra.currentEvidenceToken).toBe('sha256:new');
  });

  it('re-primes CSRF once and retries only commands that carry their Idempotency-Key', async () => {
    let calls = 0;
    server.use(http.post('*/api/v1/x', () => { calls += 1; return calls === 1 ? problem(403, 'CSRF_TOKEN_INVALID') : HttpResponse.json({ ok: true }); }));
    expect((await run({ url: '/x', method: 'POST', body: {}, idempotencyKey: 'key-0123456789abcdef' })).data).toEqual({ ok: true });
    expect(calls).toBe(2);
    calls = 0;
    const r = await run({ url: '/x', method: 'POST', body: {} }); // a decision-like command without a key is never auto-retried
    expect((r.error as ApiError).code).toBe('CSRF_TOKEN_INVALID');
    expect(calls).toBe(1);
  });

  it('maps non-JSON gateway errors to readable codes and keeps Retry-After', async () => {
    server.use(http.get('*/api/v1/x', () => new HttpResponse('<html>bad gateway</html>', { status: 504, headers: { 'Content-Type': 'text/html' } })));
    expect(((await run({ url: '/x' })).error as ApiError).code).toBe('GATEWAY_TIMEOUT');
    server.use(http.get('*/api/v1/x', () => HttpResponse.json({ code: 'EXPLANATION_RATE_LIMITED', title: 't', status: 429 }, { status: 429, headers: { 'Retry-After': '12', 'Content-Type': 'application/problem+json' } })));
    const e = (await run({ url: '/x' })).error as ApiError;
    expect(e.retryAfter).toBe(12);
    expect(messageFor(e)).toMatch(/Retry in 12 s/);
  });

  it('reports a client timeout distinctly from a network failure', async () => {
    server.use(http.get('*/api/v1/slow', async () => { await new Promise((r) => setTimeout(r, 300)); return HttpResponse.json({}); }));
    expect(((await run({ url: '/slow', timeoutMs: 20 })).error as ApiError).code).toBe('REQUEST_TIMEOUT');
    server.use(http.get('*/api/v1/down', () => HttpResponse.error()));
    expect(((await run({ url: '/down' })).error as ApiError).code).toBe('NETWORK_ERROR');
  });
});

describe('problem messages', () => {
  it('turns catalogue codes into readable sentences and falls back to title and detail for unknown codes', () => {
    expect(messageFor({ status: 409, code: 'STALE_VERSION', title: 't', extra: {} })).toMatch(/Someone else changed/);
    expect(messageFor({ status: 400, code: 'SOMETHING_NEW', title: 'Odd', detail: 'detail text', extra: {} })).toBe('Odd: detail text');
  });
});
