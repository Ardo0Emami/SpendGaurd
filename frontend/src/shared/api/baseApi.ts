import { createApi } from '@reduxjs/toolkit/query/react';
import type { BaseQueryFn } from '@reduxjs/toolkit/query';
import type { ApiError, FieldError } from './types';
import { newCorrelationId } from '@/shared/lib/ids';

export const API_BASE = '/api/v1';
export const DEFAULT_TIMEOUT_MS = 30_000; // Doc 03 section 16.1
export const EXPLANATION_TIMEOUT_MS = 90_000; // longer than the gateway's 75 s so the gateway 504 arrives first

export interface ApiRequest {
  url: string;
  method?: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
  body?: unknown;
  params?: Record<string, unknown>;
  timeoutMs?: number;
  idempotencyKey?: string;
}

const SAFE = new Set(['GET', 'HEAD', 'OPTIONS']);
// Endpoints where a 401 is an answer, not a lost session.
const PUBLIC_PATHS = ['/auth/login', '/auth/bootstrap', '/auth/invitations/redeem', '/auth/credential-reset', '/auth/csrf', '/me'];

export function readCsrfCookie(): string | undefined {
  const m = /(?:^|;\s*)XSRF-TOKEN=([^;]*)/.exec(document.cookie);
  return m?.[1] ? decodeURIComponent(m[1]) : undefined;
}

function absolute(path: string): string {
  return `${typeof location === 'undefined' ? 'http://localhost' : location.origin}${API_BASE}${path}`;
}

function query(params?: Record<string, unknown>): string {
  if (!params) return '';
  const sp = new URLSearchParams();
  for (const [k, v] of Object.entries(params)) {
    if (v === undefined || v === null || v === '' || (Array.isArray(v) && v.length === 0)) continue;
    sp.set(k, Array.isArray(v) ? v.join(',') : String(v));
  }
  const s = sp.toString();
  return s ? `?${s}` : '';
}

export async function primeCsrf(): Promise<void> {
  try {
    await fetch(absolute('/auth/csrf'), { credentials: 'same-origin', headers: { Accept: 'application/json' } });
  } catch { /* surfaced by the real request */ }
}

const CODE_BY_STATUS: Record<number, string> = {
  400: 'MALFORMED_REQUEST', 401: 'AUTHENTICATION_REQUIRED', 403: 'ACCESS_DENIED', 404: 'RESOURCE_NOT_FOUND', 502: 'SERVICE_UNAVAILABLE',
  503: 'SERVICE_UNAVAILABLE', 504: 'GATEWAY_TIMEOUT',
};

export async function toApiError(res: Response): Promise<ApiError> {
  const retryAfterHeader = Number(res.headers.get('Retry-After'));
  const retryAfter = Number.isFinite(retryAfterHeader) && retryAfterHeader > 0 ? retryAfterHeader : undefined;
  let body: Record<string, unknown> | null = null;
  try {
    const ct = res.headers.get('Content-Type') ?? '';
    if (ct.includes('json')) body = (await res.json()) as Record<string, unknown>;
  } catch { /* not JSON */ }
  const { type: _t, title, status: _s, code, detail, correlationId, errors, instance: _i, timestamp: _ts, ...extra } = body ?? {};
  return {
    status: res.status,
    code: typeof code === 'string' ? code : (CODE_BY_STATUS[res.status] ?? 'INTERNAL_ERROR'),
    title: typeof title === 'string' ? title : res.statusText || 'Request failed',
    detail: typeof detail === 'string' ? detail : undefined,
    correlationId: typeof correlationId === 'string' ? correlationId : (res.headers.get('X-Correlation-Id') ?? undefined),
    errors: Array.isArray(errors) ? (errors as FieldError[]) : undefined,
    retryAfter,
    extra,
  };
}

async function send(req: ApiRequest, correlationId: string): Promise<{ data?: unknown; error?: ApiError }> {
  const method = req.method ?? 'GET';
  const headers: Record<string, string> = {
    Accept: 'application/json, application/problem+json',
    'X-Correlation-Id': correlationId,
  };
  if (!SAFE.has(method)) {
    if (!readCsrfCookie()) await primeCsrf();
    const token = readCsrfCookie();
    if (token) headers['X-XSRF-TOKEN'] = token;
  }
  if (req.body !== undefined) headers['Content-Type'] = 'application/json';
  if (req.idempotencyKey) headers['Idempotency-Key'] = req.idempotencyKey;

  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), req.timeoutMs ?? DEFAULT_TIMEOUT_MS);
  try {
    const res = await fetch(absolute(req.url + query(req.params)), {
      method,
      headers,
      credentials: 'same-origin',
      body: req.body === undefined ? undefined : JSON.stringify(req.body),
      signal: ctrl.signal,
    });
    if (!res.ok) return { error: await toApiError(res) };
    if (res.status === 204) return { data: null };
    const text = await res.text();
    return { data: text ? JSON.parse(text) : null };
  } catch (e) {
    const aborted = ctrl.signal.aborted || (e instanceof DOMException && e.name === 'AbortError');
    return {
      error: {
        status: aborted ? -1 : 0,
        code: aborted ? 'REQUEST_TIMEOUT' : 'NETWORK_ERROR',
        title: aborted ? 'The request timed out' : 'Network error',
        correlationId,
        extra: {},
      },
    };
  } finally {
    clearTimeout(timer);
  }
}

export const baseQuery: BaseQueryFn<ApiRequest, unknown, ApiError> = async (req, api) => {
  const correlationId = newCorrelationId();
  let out = await send(req, correlationId);
  const method = req.method ?? 'GET';
  // One automatic CSRF re-prime; never for commands without their original Idempotency-Key (doc 11 section 5.6).
  if (out.error?.code === 'CSRF_TOKEN_INVALID' && (SAFE.has(method) || req.idempotencyKey)) {
    await primeCsrf();
    out = await send(req, correlationId);
  }
  const err = out.error;
  if (err) {
    if (err.status === 401 && !PUBLIC_PATHS.some((p) => req.url.startsWith(p))) api.dispatch(baseApi.util.invalidateTags(['Session']));
    else if (err.status === 403 && !['CSRF_TOKEN_INVALID', 'SELF_REVIEW_FORBIDDEN'].includes(err.code)) api.dispatch(baseApi.util.invalidateTags(['Session']));
    return { error: err };
  }
  return { data: out.data };
};

export const tenantPath = (tenantId: string): string => `/tenants/${tenantId}`;
export const itemsOf = <T>(d: T[] | { items: T[] } | null | undefined): T[] => (Array.isArray(d) ? d : (d?.items ?? []));

export const baseApi = createApi({
  reducerPath: 'api',
  baseQuery,
  tagTypes: [
    'Session', 'Tenant', 'ModelVersion', 'PlatformAdmin', 'OrgUnit', 'Member', 'Category', 'Policy', 'PolicyVersion', 'Expense', 'Revision',
    'Assessment', 'ReviewQueue', 'Explanation', 'History', 'Feedback', 'Audit', 'Monitoring', 'TenantMe',
  ],
  endpoints: () => ({}),
});
