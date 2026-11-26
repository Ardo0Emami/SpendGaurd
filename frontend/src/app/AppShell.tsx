import { useState, type ReactNode } from 'react';
import { NavLink, useMatch, useNavigate } from 'react-router-dom';
import { AppBar, Box, Button, Container, Menu, MenuItem, Stack, TextField, Toolbar, Typography } from '@mui/material';
import AccountCircleIcon from '@mui/icons-material/AccountCircle';
import { LiveRegion } from '@/shared/ui/LiveRegion';
import { useAppDispatch } from '@/shared/api/store';
import { baseApi } from '@/shared/api/baseApi';
import type { MeResponse } from '@/shared/api/types';
import { hasRole, tenantHome } from '@/shared/lib/permissions';
import { useLogoutMutation } from '@/features/auth';

interface NavItem { to: string; label: string }

function navFor(me: MeResponse, tenantId: string | undefined): NavItem[] {
  const items: NavItem[] = [];
  if (me.user.isPlatformAdmin) {
    items.push(
      { to: '/platform/tenants', label: 'Tenants' },
      { to: '/platform/admins', label: 'Platform admins' },
      { to: '/platform/model-versions', label: 'Model versions' },
      { to: '/platform/monitoring', label: 'Operations' },
    );
  }
  const m = me.memberships.find((x) => x.tenantId === tenantId);
  if (m) {
    const b = `/t/${m.tenantId}`;
    if (hasRole(m, 'TENANT_ADMIN')) {
      items.push(
        { to: `${b}/admin/members`, label: 'Members' }, { to: `${b}/admin/org-units`, label: 'Org units' },
        { to: `${b}/admin/categories`, label: 'Categories' }, { to: `${b}/admin/policies`, label: 'Policies' },
        { to: `${b}/admin/audit-events`, label: 'Admin audit' },
      );
    }
    if (hasRole(m, 'EMPLOYEE')) items.push({ to: `${b}/expenses`, label: 'My expenses' });
    if (hasRole(m, 'REVIEWER')) items.push({ to: `${b}/review`, label: 'Review queue' });
    if (hasRole(m, 'AUDITOR')) items.push({ to: `${b}/audit/events`, label: 'Audit log' }, { to: `${b}/admin/policies`, label: 'Policies' });
    if (hasRole(m, 'REVIEWER', 'TENANT_ADMIN', 'AUDITOR')) items.push({ to: `${b}/monitoring`, label: 'Model monitoring' });
  }
  return items.filter((i, idx) => items.findIndex((j) => j.to === i.to) === idx);
}

export function AppShell({ me, children }: { me: MeResponse; children: ReactNode }) {
  const nav = useNavigate();
  const dispatch = useAppDispatch();
  const match = useMatch('/t/:tenantId/*');
  const tenantId = match?.params.tenantId;
  const [logout] = useLogoutMutation();
  const [anchor, setAnchor] = useState<HTMLElement | null>(null);

  const doLogout = async () => {
    setAnchor(null);
    try { await logout().unwrap(); } catch { /* the session may already be gone */ }
    dispatch(baseApi.util.resetApiState());
    nav('/login', { replace: true });
  };

  const items = navFor(me, tenantId);
  return (
    <Box sx={{ minHeight: '100vh', bgcolor: 'background.default' }}>
      <Box
        component="a"
        href="#main"
        sx={{ position: 'absolute', left: -9999, '&:focus': { left: 8, top: 8, zIndex: 2000, bgcolor: 'background.paper', p: 1 } }}
      >
        Skip to content
      </Box>
      <AppBar position="static" component="header" color="default" elevation={1}>
        <Toolbar sx={{ gap: 2, flexWrap: 'wrap' }}>
          <Typography variant="h6" component="span" sx={{ fontWeight: 700 }}>SpendGuard AI</Typography>
          {me.memberships.length > 0 && (
            <TextField
              select
              size="small"
              label="Workspace"
              value={tenantId ?? ''}
              onChange={(e) => {
                const m = me.memberships.find((x) => x.tenantId === e.target.value);
                if (m) { dispatch(baseApi.util.resetApiState()); nav(tenantHome(m)); }
              }}
              slotProps={{ select: { native: true }, inputLabel: { shrink: true } }}
              sx={{ minWidth: 200 }}
            >
              {!tenantId && <option value="" disabled>Select a workspace</option>}
              {me.memberships.map((m) => (
                <option key={m.tenantId} value={m.tenantId}>{m.displayName}{m.tenantStatus === 'SUSPENDED' ? ' (suspended)' : ''}</option>
              ))}
            </TextField>
          )}
          <Box sx={{ flexGrow: 1 }} />
          <Button color="inherit" startIcon={<AccountCircleIcon aria-hidden />} onClick={(e) => setAnchor(e.currentTarget)} aria-haspopup="menu" aria-expanded={!!anchor}>
            {me.user.displayName}
          </Button>
          <Menu anchorEl={anchor} open={!!anchor} onClose={() => setAnchor(null)}>
            <MenuItem disabled>{me.user.email}</MenuItem>
            <MenuItem onClick={doLogout}>Sign out</MenuItem>
          </Menu>
        </Toolbar>
        {items.length > 0 && (
          <Box component="nav" aria-label="Main" sx={{ px: 2, pb: 1 }}>
            <Stack direction="row" spacing={1} flexWrap="wrap" useFlexGap>
              {items.map((i) => (
                <Button
                  key={i.to}
                  component={NavLink}
                  to={i.to}
                  color="inherit"
                  size="small"
                  sx={{ '&.active': { textDecoration: 'underline', fontWeight: 700 } }}
                >
                  {i.label}
                </Button>
              ))}
            </Stack>
          </Box>
        )}
      </AppBar>
      <Container component="main" id="main" maxWidth="xl" sx={{ py: 3 }}>
        {children}
      </Container>
      <LiveRegion />
    </Box>
  );
}
