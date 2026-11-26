import type { ComponentType } from 'react';
import { createBrowserRouter, createMemoryRouter, Navigate, type RouteObject } from 'react-router-dom';
import { ForbiddenPage, NotFoundPage, RequirePlatformAdmin, RequireRole, RequireSession, RoleHome, TenantLayout } from './guards';
import { RouteError } from './RouteError';

// Route-group code splitting (admin, review, audit, monitoring, ...): every page is a lazy module with a default export.
const L = (load: () => Promise<{ default: ComponentType }>) => ({ lazy: async () => ({ Component: (await load()).default }) });

export const routes: RouteObject[] = [
  {
    errorElement: <RouteError />,
    children: [
      { path: '/login', ...L(() => import('@/features/auth/LoginPage')) },
      { path: '/bootstrap', ...L(() => import('@/features/auth/TokenFormPages').then((m) => ({ default: m.BootstrapPage }))) },
      { path: '/credential-reset', ...L(() => import('@/features/auth/TokenFormPages').then((m) => ({ default: m.CredentialResetPage }))) },
      { path: '/invitations/accept', ...L(() => import('@/features/invitations/InvitationAcceptPage')) },
      {
        element: <RequireSession />,
        children: [
          { path: '/', element: <RoleHome /> },
          { path: '/403', element: <ForbiddenPage /> },
          {
            element: <RequirePlatformAdmin />,
            children: [
              { path: '/platform', element: <Navigate to="/platform/tenants" replace /> },
              { path: '/platform/tenants', ...L(() => import('@/features/platform/TenantsPage')) },
              { path: '/platform/tenants/:tenantId', ...L(() => import('@/features/platform/TenantDetailPage')) },
              { path: '/platform/admins', ...L(() => import('@/features/platform/PlatformAdminsPage')) },
              { path: '/platform/model-versions', ...L(() => import('@/features/platform/ModelVersionsPage')) },
              { path: '/platform/monitoring', ...L(() => import('@/features/platform/OpsPage')) },
            ],
          },
          {
            path: '/t/:tenantId',
            element: <TenantLayout />,
            children: [
              {
                element: <RequireRole roles={['TENANT_ADMIN']} />,
                children: [
                  { path: 'admin/org-units', ...L(() => import('@/features/admin/OrgUnitsPage')) },
                  { path: 'admin/members', ...L(() => import('@/features/admin/MembersPage')) },
                  { path: 'admin/categories', ...L(() => import('@/features/admin/CategoriesPage')) },
                  { path: 'admin/audit-events', ...L(() => import('@/features/audit/AdminAuditPage')) },
                ],
              },
              {
                element: <RequireRole roles={['TENANT_ADMIN', 'AUDITOR']} />,
                children: [
                  { path: 'admin/policies', ...L(() => import('@/features/policies/PoliciesPage')) },
                  { path: 'admin/policies/:policyId', ...L(() => import('@/features/policies/PolicyEditorPage')) },
                ],
              },
              {
                element: <RequireRole roles={['EMPLOYEE']} />,
                children: [
                  { path: 'expenses', ...L(() => import('@/features/expenses/ExpenseListPage')) },
                  { path: 'expenses/new', ...L(() => import('@/features/expenses/ExpenseEditorPage')) },
                  { path: 'expenses/:expenseId', ...L(() => import('@/features/expenses/ExpenseDetailPage')) },
                ],
              },
              {
                element: <RequireRole roles={['REVIEWER']} />,
                children: [
                  { path: 'review', ...L(() => import('@/features/review/ReviewQueuePage')) },
                  { path: 'review/:expenseId', ...L(() => import('@/features/review/ReviewDetailPage')) },
                ],
              },
              {
                element: <RequireRole roles={['AUDITOR']} />,
                children: [
                  { path: 'audit/events', ...L(() => import('@/features/audit/AuditEventsPage')) },
                  { path: 'audit/expenses/:expenseId', ...L(() => import('@/features/audit/JourneyPage')) },
                ],
              },
              {
                element: <RequireRole roles={['REVIEWER', 'TENANT_ADMIN', 'AUDITOR']} />,
                children: [{ path: 'monitoring', ...L(() => import('@/features/monitoring/MonitoringPage')) }],
              },
              { path: '*', element: <NotFoundPage /> },
            ],
          },
          { path: '*', element: <NotFoundPage /> },
        ],
      },
    ],
  },
];

export const createAppRouter = () => createBrowserRouter(routes);
export const createTestRouter = (initialEntries: string[]) => createMemoryRouter(routes, { initialEntries });
