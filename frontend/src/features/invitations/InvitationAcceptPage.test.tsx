import { beforeEach, describe, expect, it } from 'vitest';
import { screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { axe } from 'vitest-axe';
import { server } from '@/test/server';
import { problem } from '@/test/handlers';
import { renderIn } from '@/test/render';
import { meWith } from '@/test/fixtures';
import InvitationAcceptPage, { INVALID_INVITATION } from './InvitationAcceptPage';

const REDEEM = '*/api/v1/auth/invitations/redeem';
const anonymous = () => http.get('*/api/v1/me', () => problem(401, 'AUTHENTICATION_REQUIRED'));

beforeEach(() => { history.replaceState(null, '', '/invitations/accept#token=tok-abc-123'); });

describe('invitation landing page', () => {
  it('reads the token from the fragment, removes it from the address bar and never shows it', async () => {
    server.use(anonymous());
    renderIn(<InvitationAcceptPage />);
    expect(location.hash).toBe('');
    expect(location.href).not.toContain('tok-abc-123');
    expect(document.body.textContent).not.toContain('tok-abc-123');
    expect(await screen.findByRole('radio', { name: 'Create a new account' })).toBeChecked();
  });

  it('NEW_ACCOUNT posts mode, token, displayName and password in the body only', async () => {
    server.use(anonymous());
    let body: unknown; let url = '';
    server.use(http.post(REDEEM, async ({ request }) => { url = request.url; body = await request.json(); return HttpResponse.json(meWith(['EMPLOYEE'])); }));
    const user = userEvent.setup();
    renderIn(<InvitationAcceptPage />);
    await user.type(await screen.findByLabelText(/Your name/), 'Ada Lovelace');
    await user.type(screen.getByLabelText(/^Password/), 'short');
    await user.click(screen.getByRole('button', { name: 'Create account and join' }));
    expect(await screen.findByText('Use at least 12 characters')).toBeInTheDocument();
    await user.clear(screen.getByLabelText(/^Password/));
    await user.type(screen.getByLabelText(/^Password/), 'correct horse battery staple');
    await user.click(screen.getByRole('button', { name: 'Create account and join' }));
    await waitFor(() => expect(body).toBeDefined());
    expect(body).toEqual({ mode: 'NEW_ACCOUNT', token: 'tok-abc-123', displayName: 'Ada Lovelace', password: 'correct horse battery staple' });
    expect(url).not.toContain('tok-abc-123');
  });

  it('EXISTING_ACCOUNT needs a session first, then an explicit unticked consent; sends consent:true and no password', async () => {
    server.use(anonymous());
    let body: Record<string, unknown> | undefined;
    server.use(http.post('*/api/v1/auth/login', () => HttpResponse.json(meWith([]))));
    server.use(http.post(REDEEM, async ({ request }) => { body = (await request.json()) as Record<string, unknown>; return HttpResponse.json(meWith(['REVIEWER'])); }));
    const user = userEvent.setup();
    renderIn(<InvitationAcceptPage />);
    await user.click(await screen.findByRole('radio', { name: 'I already have an account' }));
    expect(await screen.findByText(/Sign in first as the account that has the invited email address/)).toBeInTheDocument();
    expect(screen.queryByRole('checkbox')).toBeNull();

    await user.type(screen.getByLabelText(/^Email/), 'user@acme.test');
    await user.type(screen.getByLabelText(/^Password/), 'pw');
    await user.click(screen.getByRole('button', { name: 'Sign in' }));

    const consent = await screen.findByRole('checkbox', { name: /I agree to join this workspace with this account/ });
    expect(consent).not.toBeChecked();
    const join = screen.getByRole('button', { name: 'Join workspace' });
    expect(join).toBeDisabled();
    await user.click(consent);
    await user.click(join);
    await waitFor(() => expect(body).toBeDefined());
    expect(body).toEqual({ mode: 'EXISTING_ACCOUNT', token: 'tok-abc-123', consent: true });
  });

  it('shows one generic message for every invitation failure, revealing no cause', async () => {
    server.use(anonymous());
    server.use(http.post(REDEEM, () => problem(422, 'INVITATION_INVALID', { detail: 'expired' })));
    const user = userEvent.setup();
    renderIn(<InvitationAcceptPage />);
    await user.type(await screen.findByLabelText(/Your name/), 'Ada');
    await user.type(screen.getByLabelText(/^Password/), 'correct horse battery staple');
    await user.click(screen.getByRole('button', { name: 'Create account and join' }));
    expect(await screen.findByText(INVALID_INVITATION)).toBeInTheDocument();
    expect(screen.queryByText(/expired|revoked|exists|locked/i)).toBeNull();
  });

  it('shows the generic message when there is no token', async () => {
    history.replaceState(null, '', '/invitations/accept');
    server.use(anonymous());
    renderIn(<InvitationAcceptPage />);
    expect(await screen.findByText(INVALID_INVITATION)).toBeInTheDocument();
  });

  it('has no axe violations', async () => {
    server.use(anonymous());
    const { container } = renderIn(<InvitationAcceptPage />);
    await screen.findByRole('radio', { name: 'Create a new account' });
    expect(await axe(container, { rules: { 'color-contrast': { enabled: false } } })).toHaveNoViolations();
  });
});
