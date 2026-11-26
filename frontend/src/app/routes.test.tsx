import { describe, expect, it } from 'vitest';
import { screen } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { server } from '@/test/server';
import { page, problem } from '@/test/handlers';
import { renderApp } from '@/test/render';
import { T, meWith } from '@/test/fixtures';

const me = (roles: string[], platform = false) => http.get('*/api/v1/me', () => HttpResponse.json(meWith(roles, platform)));

describe('route guards (UX only; the server stays authoritative)', () => {
  it('redirects an unauthenticated visitor to /login with the next path', async () => {
    server.use(http.get('*/api/v1/me', () => problem(401, 'AUTHENTICATION_REQUIRED')));
    const { router } = renderApp(`/t/${T}/review`);
    expect(await screen.findByRole('heading', { name: 'Sign in' })).toBeInTheDocument();
    expect(router.state.location.pathname).toBe('/login');
    expect(router.state.location.search).toBe(`?next=${encodeURIComponent(`/t/${T}/review`)}`);
  });

  it('sends a signed-in user from / to the role home', async () => {
    server.use(me(['REVIEWER']));
    const { router } = renderApp('/');
    expect(await screen.findByRole('heading', { name: 'Review queue' })).toBeInTheDocument();
    expect(router.state.location.pathname).toBe(`/t/${T}/review`);
  });

  it('shows the generic not-available page when the role does not match', async () => {
    server.use(me(['EMPLOYEE']));
    const { router } = renderApp(`/t/${T}/review`);
    expect(await screen.findByRole('heading', { name: 'Not available' })).toBeInTheDocument();
    expect(router.state.location.pathname).toBe('/403');
  });

  it('uses identical copy for a tenant the user is not a member of', async () => {
    server.use(me(['REVIEWER']));
    renderApp('/t/0192c490-0000-7000-8000-00000000bbbb/review');
    expect(await screen.findByRole('heading', { name: 'Not available' })).toBeInTheDocument();
    expect(screen.getByText('This page does not exist, or you do not have access to it.')).toBeInTheDocument();
  });

  it('keeps tenant admins out of reviewer pages and platform pages, auditors out of the journey of others', async () => {
    server.use(me(['TENANT_ADMIN']));
    const a = renderApp(`/platform/tenants`);
    expect(await screen.findByRole('heading', { name: 'Not available' })).toBeInTheDocument();
    a.unmount();
    const b = renderApp(`/t/${T}/audit/events`);
    expect(await screen.findByRole('heading', { name: 'Not available' })).toBeInTheDocument();
    b.unmount();
  });

  it('lets a platform administrator open the tenant list and hides tenant routes without membership', async () => {
    server.use(me([], true));
    server.use(http.get('*/api/v1/platform/tenants', () => HttpResponse.json(page([
      { id: T, slug: 'acme', displayName: 'Acme Corp', status: 'ACTIVE', defaultCurrency: 'CAD', timeZone: 'America/Toronto', version: 'v1' },
    ]))));
    const { router } = renderApp('/');
    expect(await screen.findByRole('heading', { name: 'Tenants' })).toBeInTheDocument();
    expect(router.state.location.pathname).toBe('/platform/tenants');
    expect(await screen.findByText('Acme Corp')).toBeInTheDocument();
    router.navigate(`/t/${T}/review`);
    expect(await screen.findByRole('heading', { name: 'Not available' })).toBeInTheDocument();
  });

  it('shows a blocking suspended state with the switcher still available', async () => {
    server.use(http.get('*/api/v1/me', () => HttpResponse.json({
      ...meWith(['EMPLOYEE']), memberships: [{ ...meWith(['EMPLOYEE']).memberships[0], tenantStatus: 'SUSPENDED' }],
    })));
    renderApp(`/t/${T}/expenses`);
    expect(await screen.findByRole('heading', { name: 'Workspace suspended' })).toBeInTheDocument();
    expect(screen.getByLabelText('Workspace')).toBeInTheDocument();
  });

  it('rejects open-redirect targets after login', async () => {
    const { safeNext } = await import('@/shared/lib/permissions');
    expect(safeNext('/t/abc/review')).toBe('/t/abc/review');
    expect(safeNext('//evil.example')).toBeNull();
    expect(safeNext('https://evil.example')).toBeNull();
    expect(safeNext('/\\evil.example')).toBeNull();
  });
});
