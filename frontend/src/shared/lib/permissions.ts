// UX guards only; the server is the authority (AC-12.4).
import type { MeResponse, Membership } from '@/shared/api/types';

export type Role = 'TENANT_ADMIN' | 'EMPLOYEE' | 'REVIEWER' | 'AUDITOR';
export const ROLE_ORDER: Role[] = ['TENANT_ADMIN', 'EMPLOYEE', 'REVIEWER', 'AUDITOR'];

export function membershipFor(me: MeResponse | undefined, tenantId: string | undefined): Membership | undefined {
  return me?.memberships.find((m) => m.tenantId === tenantId);
}

export const hasRole = (m: Membership | undefined, ...roles: Role[]): boolean =>
  !!m && roles.some((r) => (m.roles as string[]).includes(r));

export function homeFor(me: MeResponse | undefined, preferredTenant?: string | null): string {
  if (!me) return '/login';
  if (me.user.isPlatformAdmin) return '/platform/tenants';
  const m = me.memberships.find((x) => x.tenantId === preferredTenant) ?? me.memberships[0];
  return m ? tenantHome(m) : '/403';
}

export function tenantHome(m: Membership): string {
  const base = `/t/${m.tenantId}`;
  if (hasRole(m, 'TENANT_ADMIN')) return `${base}/admin/members`;
  if (hasRole(m, 'EMPLOYEE')) return `${base}/expenses`;
  if (hasRole(m, 'REVIEWER')) return `${base}/review`;
  if (hasRole(m, 'AUDITOR')) return `${base}/audit/events`;
  return '/403';
}

const LAST_TENANT = 'sg.lastTenant';
export function rememberTenant(id: string): void {
  try { localStorage.setItem(LAST_TENANT, id); } catch { /* convenience only */ }
}
export function lastTenant(): string | null {
  try { return localStorage.getItem(LAST_TENANT); } catch { return null; }
}

/** Only same-origin relative paths are accepted as post-login targets (open-redirect guard). */
export function safeNext(next: string | null): string | null {
  return next && /^\/(?![/\\])/.test(next) ? next : null;
}
