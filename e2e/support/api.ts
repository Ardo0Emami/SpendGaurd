import { request, type APIRequestContext } from '@playwright/test';
import { BASE_URL, PASSWORD, PLATFORM_ADMIN } from './env';

/** One simulated browser session against the public API (cookie jar + CSRF echo). Used for setup and inspection only. */
export class Api {
  private constructor(readonly ctx: APIRequestContext) {}
  static async create(): Promise<Api> {
    return new Api(await request.newContext({ baseURL: BASE_URL }));
  }
  static async as(email: string, password = PASSWORD): Promise<Api> {
    const a = await Api.create();
    await a.call('POST', '/auth/login', { email, password });
    return a;
  }
  private async csrf(): Promise<string | undefined> {
    let c = (await this.ctx.storageState()).cookies.find((x) => x.name === 'XSRF-TOKEN');
    if (!c) {
      await this.ctx.get('/api/v1/auth/csrf');
      c = (await this.ctx.storageState()).cookies.find((x) => x.name === 'XSRF-TOKEN');
    }
    return c?.value;
  }
  /** Returns {status, body}; never throws on HTTP errors. */
  async raw(method: string, path: string, body?: unknown, headers: Record<string, string> = {}) {
    const h: Record<string, string> = { ...headers };
    if (method !== 'GET') h['X-XSRF-TOKEN'] = (await this.csrf()) ?? '';
    const r = await this.ctx.fetch('/api/v1' + path, { method, headers: h, data: body === undefined ? undefined : body, failOnStatusCode: false });
    let json: any = null;
    try { json = await r.json(); } catch { /* 204 */ }
    return { status: r.status(), body: json };
  }
  async call(method: string, path: string, body?: unknown, headers: Record<string, string> = {}) {
    const r = await this.raw(method, path, body, headers);
    if (r.status >= 400) throw new Error(`${method} ${path} -> ${r.status} ${JSON.stringify(r.body).slice(0, 300)}`);
    return r.body;
  }
  get(path: string) { return this.call('GET', path); }
  async dispose() { await this.ctx.dispose(); }
}

export const money = (amount: string, currency = 'CAD') => ({ amount, currency });
export const uuid = () => crypto.randomUUID();
export const isoDaysAgo = (n: number) => new Date(Date.now() - n * 86400_000).toISOString().slice(0, 10);

export interface NewExpense { merchant: string; amount: string; category?: string; date?: string; currency?: string; country?: string; description?: string }

export async function createAndSubmit(a: Api, tenantId: string, e: NewExpense) {
  const p = `/tenants/${tenantId}/expenses`;
  const exp = await a.call('POST', p, {
    transactionDate: e.date ?? isoDaysAgo(2), category: e.category ?? 'HOTEL', merchant: e.merchant, amount: money(e.amount, e.currency ?? 'CAD'),
    country: e.country ?? 'CA', description: e.description ?? 'e2e expense',
  });
  const r = await a.call('POST', `${p}/${exp.id}/submit`, { expectedVersion: exp.version }, { 'Idempotency-Key': uuid() });
  return { id: exp.id as string, submit: r };
}

export async function mlOf(a: Api, tenantId: string, expenseId: string, rev = 1) {
  const l = await a.get(`/tenants/${tenantId}/expenses/${expenseId}/revisions/${rev}/assessments/ml`);
  return (l as any[]).find((m) => m.isActive);
}

/** Polls the active ML assessment until it leaves PENDING. */
export async function waitMl(a: Api, tenantId: string, expenseId: string, rev = 1, ms = 120_000) {
  const end = Date.now() + ms;
  for (;;) {
    const m = await mlOf(a, tenantId, expenseId, rev);
    if (m.status !== 'PENDING') return m;
    if (Date.now() > end) throw new Error('ML stayed PENDING');
    await new Promise((r) => setTimeout(r, 1500));
  }
}

export async function publishPolicy(admin: Api, tenantId: string, hotel: string, effectiveFrom: string, policyId?: string, extraRules: any[] = []) {
  const p = `/tenants/${tenantId}`;
  const pol = policyId ? { id: policyId } : await admin.call('POST', `${p}/policies`, { name: 'Travel policy' });
  const draft = await admin.call('POST', `${p}/policies/${pol.id}/versions`, { effectiveFrom });
  const rule = (category: string, amount: string, currency = 'CAD') => ({ category, country: null, employeeRole: null, orgUnitId: null, limit: money(amount, currency) });
  const rules = [rule('HOTEL', hotel), rule('MEALS', '80.00'), ...extraRules];
  const d = await admin.call('PUT', `${p}/policies/${pol.id}/versions/${draft.id}`, { effectiveFrom, rules, expectedVersion: draft.version });
  await admin.call('POST', `${p}/policies/${pol.id}/versions/${draft.id}/publish`, { expectedVersion: d.version });
  return pol.id as string;
}

/** A fresh tenant (unique slug) with admin, two employees, two reviewers, an auditor and optionally a published policy, via the API. */
export async function newTenant(opts: { policy?: boolean; hotel?: string } = {}) {
  const pa = await Api.as(PLATFORM_ADMIN);
  const slug = 'e2e-' + Date.now().toString(36) + Math.random().toString(36).slice(2, 5);
  const adminEmail = `admin@${slug}.example.test`;
  const t = await pa.call('POST', '/platform/tenants', { slug, displayName: 'E2E ' + slug, defaultCurrency: 'CAD', timeZone: 'America/Toronto', initialAdmin: { email: adminEmail, displayName: 'E2E Admin' } });
  const redeem = async (token: string, name: string) => {
    const a = await Api.create();
    await a.call('POST', '/auth/invitations/redeem', { mode: 'NEW_ACCOUNT', token, password: PASSWORD, displayName: name });
    await a.dispose();
  };
  await redeem(t.initialAdmin.invitation.token, 'E2E Admin');
  const admin = await Api.as(adminEmail);
  const user = async (local: string, roles: string[], name: string) => {
    const email = `${local}@${slug}.example.test`;
    const inv = await admin.call('POST', `/tenants/${t.id}/invitations`, { email, displayName: name, employeeRole: 'STAFF', roles });
    await redeem(inv.invitation.token, name);
    return email;
  };
  const users = {
    alice: await user('alice', ['EMPLOYEE'], 'Alice'),
    bob: await user('bob', ['EMPLOYEE'], 'Bob'),
    reviewer1: await user('reviewer1', ['REVIEWER'], 'Reviewer 1'),
    reviewer2: await user('reviewer2', ['REVIEWER'], 'Reviewer 2'),
    auditor: await user('auditor', ['AUDITOR'], 'Auditor'),
  };
  let policyId: string | undefined;
  if (opts.policy !== false) policyId = await publishPolicy(admin, t.id, opts.hotel ?? '350.00', '2024-11-01');
  await pa.dispose();
  return { tenantId: t.id as string, slug, admin: adminEmail, adminApi: admin, users, policyId };
}
