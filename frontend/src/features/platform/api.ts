import { baseApi, itemsOf, tenantPath } from '@/shared/api/baseApi';
import type { InvitationToken, ModelVersion, Page, PlatformAdmin, TenantCreated, TenantSummary } from '@/shared/api/types';

export interface TenantFilters { status?: string; q?: string; page?: number; size?: number; sort?: string }
export interface RegisterModel {
  version: string; sha256: string; threshold: number; featureSchemaVersion: string; artifactUri: string; metadata: Record<string, unknown>;
}

export const platformApi = baseApi.injectEndpoints({
  endpoints: (b) => ({
    listTenants: b.query<Page<TenantSummary>, TenantFilters>({
      query: (params) => ({ url: '/platform/tenants', params: { ...params } }),
      providesTags: (r) => [{ type: 'Tenant', id: 'LIST' }, ...(r?.items ?? []).map((t) => ({ type: 'Tenant' as const, id: t.id }))],
    }),
    getTenant: b.query<TenantSummary, string>({ query: (id) => ({ url: `/platform/tenants/${id}` }), providesTags: (_r, _e, id) => [{ type: 'Tenant', id }] }),
    createTenant: b.mutation<TenantCreated, {
      slug: string; displayName: string; defaultCurrency: string; timeZone: string; initialAdmin: { email: string; displayName: string };
    }>({ query: (body) => ({ url: '/platform/tenants', method: 'POST', body }), invalidatesTags: [{ type: 'Tenant', id: 'LIST' }] }),
    renameTenant: b.mutation<TenantSummary, { id: string; displayName: string; expectedVersion: string }>({
      query: ({ id, ...body }) => ({ url: `/platform/tenants/${id}`, method: 'PATCH', body }),
      invalidatesTags: (_r, e, a) => (e ? [{ type: 'Tenant', id: a.id }] : [{ type: 'Tenant', id: a.id }, { type: 'Tenant', id: 'LIST' }]),
    }),
    suspendTenant: b.mutation<TenantSummary, { id: string; reason: string; expectedVersion: string }>({
      query: ({ id, ...body }) => ({ url: `/platform/tenants/${id}/suspend`, method: 'POST', body }),
      invalidatesTags: (_r, _e, a) => [{ type: 'Tenant', id: a.id }, { type: 'Tenant', id: 'LIST' }],
    }),
    activateTenant: b.mutation<TenantSummary, { id: string; expectedVersion: string }>({
      query: ({ id, ...body }) => ({ url: `/platform/tenants/${id}/activate`, method: 'POST', body }),
      invalidatesTags: (_r, _e, a) => [{ type: 'Tenant', id: a.id }, { type: 'Tenant', id: 'LIST' }],
    }),

    listPlatformAdmins: b.query<PlatformAdmin[], void>({
      query: () => ({ url: '/platform/admins' }),
      transformResponse: (d: PlatformAdmin[] | { items: PlatformAdmin[] }) => itemsOf(d),
      providesTags: ['PlatformAdmin'],
    }),
    createPlatformAdmin: b.mutation<PlatformAdmin & { credentialSetup: InvitationToken }, { email: string; displayName: string }>({
      query: (body) => ({ url: '/platform/admins', method: 'POST', body }),
      invalidatesTags: ['PlatformAdmin'],
    }),
    deletePlatformAdmin: b.mutation<null, string>({ query: (userId) => ({ url: `/platform/admins/${userId}`, method: 'DELETE' }), invalidatesTags: ['PlatformAdmin'] }),
    resetCredentials: b.mutation<{ token: string }, string>({ query: (userId) => ({ url: `/platform/users/${userId}/credential-reset`, method: 'POST' }) }),

    listModels: b.query<ModelVersion[], { status?: string } | void>({
      query: (params) => ({ url: '/platform/models', params: { ...(params ?? {}) } }),
      transformResponse: (d: ModelVersion[] | { items: ModelVersion[] }) => itemsOf(d),
      providesTags: [{ type: 'ModelVersion', id: 'LIST' }],
    }),
    registerModel: b.mutation<ModelVersion, RegisterModel>({
      query: (body) => ({ url: '/platform/models', method: 'POST', body }),
      invalidatesTags: [{ type: 'ModelVersion', id: 'LIST' }],
    }),
    activateModel: b.mutation<ModelVersion, { id: string; expectedVersion: string }>({
      query: ({ id, ...body }) => ({ url: `/platform/models/${id}/activate`, method: 'POST', body }),
      invalidatesTags: [{ type: 'ModelVersion', id: 'LIST' }, 'Monitoring'],
    }),
    retireModel: b.mutation<ModelVersion, { id: string; expectedVersion: string }>({
      query: ({ id, ...body }) => ({ url: `/platform/models/${id}/retire`, method: 'POST', body }),
      invalidatesTags: [{ type: 'ModelVersion', id: 'LIST' }],
    }),
    opsOverview: b.query<Record<string, unknown>, { from?: string; to?: string }>({
      query: (params) => ({ url: '/platform/ops/overview', params: { ...params } }),
    }),

    listTenantModels: b.query<ModelVersion[], string>({
      query: (tenantId) => ({ url: `${tenantPath(tenantId)}/models` }),
      transformResponse: (d: ModelVersion[] | { items: ModelVersion[] }) => itemsOf(d),
      providesTags: [{ type: 'ModelVersion', id: 'LIST' }],
    }),
  }),
});

export const {
  useListTenantsQuery, useGetTenantQuery, useCreateTenantMutation, useRenameTenantMutation, useSuspendTenantMutation, useActivateTenantMutation,
  useListPlatformAdminsQuery, useCreatePlatformAdminMutation, useDeletePlatformAdminMutation, useResetCredentialsMutation,
  useListModelsQuery, useRegisterModelMutation, useActivateModelMutation, useRetireModelMutation, useOpsOverviewQuery, useListTenantModelsQuery,
} = platformApi;
