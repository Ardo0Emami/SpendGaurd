import { useEffect, useMemo } from 'react';
import { Navigate, Outlet, useLocation, useParams } from 'react-router-dom';
import { Alert, Box, Button } from '@mui/material';
import { useGetMeQuery, useGetTenantMeQuery } from '@/features/auth';
import { TenantContext, useTenant } from '@/entities/tenant/context';
import { ErrorState, LoadingState } from '@/shared/ui/states';
import { PageHeader } from '@/shared/ui/PageHeader';
import { asApiError } from '@/shared/api/problems';
import { hasRole, homeFor, lastTenant, membershipFor, rememberTenant, type Role } from '@/shared/lib/permissions';
import { AppShell } from './AppShell';

/** Loads /me; 401 redirects to /login?next=<path> (same-origin relative path only). */
export function RequireSession() {
  const { data: me, error, isLoading, refetch } = useGetMeQuery();
  const loc = useLocation();
  if (isLoading) return <Box sx={{ p: 4 }}><LoadingState label="Loading your session" /></Box>;
  if (!me) {
    const e = error ? asApiError(error) : null;
    if (!e || e.status === 401) return <Navigate to={`/login?next=${encodeURIComponent(loc.pathname + loc.search)}`} replace />;
    return <Box sx={{ p: 4 }}><ErrorState error={e} onRetry={refetch} /></Box>;
  }
  return <AppShell me={me}><Outlet /></AppShell>;
}

export function RequirePlatformAdmin() {
  const { data: me } = useGetMeQuery();
  return me?.user.isPlatformAdmin ? <Outlet /> : <Navigate to="/403" replace />;
}

/** Tenant layout: the URL is the single source of truth for the active tenant. Unknown tenant looks identical to forbidden. */
export function TenantLayout() {
  const { tenantId = '' } = useParams();
  const { data: me } = useGetMeQuery();
  const membership = membershipFor(me, tenantId);
  const tm = useGetTenantMeQuery(tenantId, { skip: !membership });
  useEffect(() => { if (membership) rememberTenant(tenantId); }, [membership, tenantId]);
  const ctx = useMemo(
    () => (membership ? {
      tenantId, membership, roles: membership.roles, timeZone: tm.data?.tenant.timeZone, defaultCurrency: tm.data?.tenant.defaultCurrency,
      permissions: tm.data?.permissions ?? [],
    } : null),
    [membership, tenantId, tm.data],
  );
  if (!ctx) return <NotFoundPage />;
  const suspended = membership?.tenantStatus === 'SUSPENDED' || (tm.error && asApiError(tm.error).code === 'TENANT_SUSPENDED');
  if (suspended) {
    return (
      <>
        <PageHeader title="Workspace suspended" />
        <Alert severity="warning" role="alert">
          This workspace is suspended. Your data is retained. Contact your platform administrator, or switch to another workspace.
        </Alert>
      </>
    );
  }
  return <TenantContext.Provider value={ctx}><Outlet /></TenantContext.Provider>;
}

export function RequireRole({ roles }: { roles: Role[] }) {
  const { membership } = useTenant();
  return hasRole(membership, ...roles) ? <Outlet /> : <Navigate to="/403" replace />;
}

export function RoleHome() {
  const { data: me } = useGetMeQuery();
  return <Navigate to={homeFor(me, lastTenant())} replace />;
}

export function ForbiddenPage() {
  return (
    <>
      <PageHeader title="Not available" />
      <Alert severity="info">This page does not exist, or you do not have access to it.</Alert>
      <Button href="/" sx={{ mt: 2 }}>Go to your home page</Button>
    </>
  );
}

export function NotFoundPage() {
  return <ForbiddenPage />; // identical copy for "does not exist" and "not yours" (AC-01.2)
}
