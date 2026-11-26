import { baseApi, itemsOf, tenantPath } from '@/shared/api/baseApi';
import type { Category, Invitation, MemberRow, OrgUnit, Page, PolicyDetail, PolicySummary, PolicyVersion, RuleInput } from '@/shared/api/types';

const T = tenantPath;
const normalizeCodes = (d: unknown): string[] => {
  const list = Array.isArray(d) ? d : ((d as { codes?: unknown[]; items?: unknown[] } | null)?.codes ?? (d as { items?: unknown[] } | null)?.items ?? []);
  return list.map((x) => (typeof x === 'string' ? x : String((x as { code?: string }).code ?? '')));
};

export interface MemberFilters { tenantId: string; status?: string[]; role?: string; q?: string; orgUnitId?: string; page?: number; size?: number; sort?: string }

export const adminApi = baseApi.injectEndpoints({
  endpoints: (b) => ({
    // org units: tolerant reader (tree or flat, bare array or {items}); flattened then rebuilt by parentId in the UI
    listOrgUnits: b.query<OrgUnit[], string>({
      query: (tenantId) => ({ url: `${T(tenantId)}/org-units`, params: { tree: true } }),
      transformResponse: (d: OrgUnit[] | { items: OrgUnit[] }) => {
        const out: OrgUnit[] = [];
        const walk = (u: OrgUnit) => { out.push({ ...u, children: undefined }); u.children?.forEach(walk); };
        itemsOf(d).forEach(walk);
        return out;
      },
      providesTags: [{ type: 'OrgUnit', id: 'LIST' }],
    }),
    createOrgUnit: b.mutation<OrgUnit, { tenantId: string; name: string; parentId?: string | null }>({
      query: ({ tenantId, ...body }) => ({ url: `${T(tenantId)}/org-units`, method: 'POST', body }), invalidatesTags: [{ type: 'OrgUnit', id: 'LIST' }],
    }),
    updateOrgUnit: b.mutation<OrgUnit, { tenantId: string; id: string; name: string; parentId: string | null; expectedVersion: string }>({
      query: ({ tenantId, id, ...body }) => ({ url: `${T(tenantId)}/org-units/${id}`, method: 'PUT', body }), invalidatesTags: [{ type: 'OrgUnit', id: 'LIST' }],
    }),
    deleteOrgUnit: b.mutation<null, { tenantId: string; id: string }>({
      query: ({ tenantId, id }) => ({ url: `${T(tenantId)}/org-units/${id}`, method: 'DELETE' }), invalidatesTags: [{ type: 'OrgUnit', id: 'LIST' }],
    }),
    listEmployeeRoles: b.query<string[], string>({
      query: (tenantId) => ({ url: `${T(tenantId)}/employee-roles` }), transformResponse: normalizeCodes,
    }),

    listMembers: b.query<Page<MemberRow>, MemberFilters>({
      query: ({ tenantId, ...params }) => ({ url: `${T(tenantId)}/memberships`, params }),
      providesTags: [{ type: 'Member', id: 'LIST' }],
    }),
    invite: b.mutation<Invitation, {
      tenantId: string; email: string; displayName: string; employeeRole: string; roles: string[]; orgUnitId?: string;
    }>({
      query: ({ tenantId, ...body }) => ({ url: `${T(tenantId)}/invitations`, method: 'POST', body }), invalidatesTags: [{ type: 'Member', id: 'LIST' }],
    }),
    reissueInvitation: b.mutation<Invitation, { tenantId: string; membershipId: string; expectedVersion: string }>({
      query: ({ tenantId, membershipId, ...body }) => ({ url: `${T(tenantId)}/invitations/${membershipId}/reissue`, method: 'POST', body }),
      invalidatesTags: [{ type: 'Member', id: 'LIST' }, 'Audit'],
    }),
    revokeInvitation: b.mutation<null, { tenantId: string; membershipId: string; expectedVersion: string }>({
      query: ({ tenantId, membershipId, ...body }) => ({ url: `${T(tenantId)}/invitations/${membershipId}/revoke`, method: 'POST', body }),
      invalidatesTags: [{ type: 'Member', id: 'LIST' }, 'Audit'],
    }),
    patchMember: b.mutation<MemberRow, { tenantId: string; membershipId: string; expectedVersion: string; orgUnitId?: string | null; employeeRole?: string; displayName?: string }>({
      query: ({ tenantId, membershipId, ...body }) => ({ url: `${T(tenantId)}/memberships/${membershipId}`, method: 'PATCH', body }),
      invalidatesTags: [{ type: 'Member', id: 'LIST' }],
    }),
    setRoles: b.mutation<MemberRow, { tenantId: string; membershipId: string; roles: string[]; expectedVersion: string }>({
      query: ({ tenantId, membershipId, ...body }) => ({ url: `${T(tenantId)}/memberships/${membershipId}/roles`, method: 'PUT', body }),
      invalidatesTags: [{ type: 'Member', id: 'LIST' }, 'Audit'],
    }),
    deactivateMember: b.mutation<MemberRow, { tenantId: string; membershipId: string; reason?: string; expectedVersion: string }>({
      query: ({ tenantId, membershipId, ...body }) => ({ url: `${T(tenantId)}/memberships/${membershipId}/deactivate`, method: 'POST', body }),
      invalidatesTags: [{ type: 'Member', id: 'LIST' }, 'Audit'],
    }),
    activateMember: b.mutation<MemberRow, { tenantId: string; membershipId: string; expectedVersion: string }>({
      query: ({ tenantId, membershipId, ...body }) => ({ url: `${T(tenantId)}/memberships/${membershipId}/activate`, method: 'POST', body }),
      invalidatesTags: [{ type: 'Member', id: 'LIST' }, 'Audit'],
    }),

    listCategories: b.query<Category[], { tenantId: string; active?: boolean }>({
      query: ({ tenantId, active }) => ({ url: `${T(tenantId)}/categories`, params: { active } }),
      transformResponse: (d: Category[] | { items: Category[] }) => itemsOf(d),
      providesTags: [{ type: 'Category', id: 'LIST' }],
    }),
    createCategory: b.mutation<Category, { tenantId: string; code: string; displayName: string }>({
      query: ({ tenantId, ...body }) => ({ url: `${T(tenantId)}/categories`, method: 'POST', body }), invalidatesTags: [{ type: 'Category', id: 'LIST' }],
    }),
    updateCategory: b.mutation<Category, { tenantId: string; id: string; displayName: string; active: boolean; expectedVersion: string }>({
      query: ({ tenantId, id, ...body }) => ({ url: `${T(tenantId)}/categories/${id}`, method: 'PUT', body }), invalidatesTags: [{ type: 'Category', id: 'LIST' }],
    }),

    listPolicies: b.query<Page<PolicySummary>, { tenantId: string; page?: number; size?: number }>({
      query: ({ tenantId, ...params }) => ({ url: `${T(tenantId)}/policies`, params }), providesTags: [{ type: 'Policy', id: 'LIST' }],
    }),
    createPolicy: b.mutation<PolicySummary, { tenantId: string; name: string; description?: string }>({
      query: ({ tenantId, ...body }) => ({ url: `${T(tenantId)}/policies`, method: 'POST', body }), invalidatesTags: [{ type: 'Policy', id: 'LIST' }],
    }),
    getPolicy: b.query<PolicyDetail, { tenantId: string; policyId: string }>({
      query: ({ tenantId, policyId }) => ({ url: `${T(tenantId)}/policies/${policyId}` }), providesTags: (_r, _e, a) => [{ type: 'Policy', id: a.policyId }],
    }),
    getPolicyVersion: b.query<PolicyVersion, { tenantId: string; policyId: string; versionId: string }>({
      query: ({ tenantId, policyId, versionId }) => ({ url: `${T(tenantId)}/policies/${policyId}/versions/${versionId}` }),
      providesTags: (_r, _e, a) => [{ type: 'PolicyVersion', id: a.versionId }],
    }),
    createDraft: b.mutation<PolicyVersion, { tenantId: string; policyId: string; effectiveFrom: string; copyFromVersionId?: string }>({
      query: ({ tenantId, policyId, ...body }) => ({ url: `${T(tenantId)}/policies/${policyId}/versions`, method: 'POST', body }),
      invalidatesTags: (_r, _e, a) => [{ type: 'Policy', id: a.policyId }],
    }),
    saveDraft: b.mutation<PolicyVersion, { tenantId: string; policyId: string; versionId: string; effectiveFrom: string; rules: RuleInput[]; expectedVersion: string }>({
      query: ({ tenantId, policyId, versionId, ...body }) => ({ url: `${T(tenantId)}/policies/${policyId}/versions/${versionId}`, method: 'PUT', body }),
      invalidatesTags: (_r, _e, a) => [{ type: 'PolicyVersion', id: a.versionId }, { type: 'Policy', id: a.policyId }],
    }),
    deleteDraft: b.mutation<null, { tenantId: string; policyId: string; versionId: string }>({
      query: ({ tenantId, policyId, versionId }) => ({ url: `${T(tenantId)}/policies/${policyId}/versions/${versionId}`, method: 'DELETE' }),
      invalidatesTags: (_r, _e, a) => [{ type: 'Policy', id: a.policyId }],
    }),
    publishVersion: b.mutation<PolicyVersion, { tenantId: string; policyId: string; versionId: string; expectedVersion: string }>({
      query: ({ tenantId, policyId, versionId, ...body }) => ({ url: `${T(tenantId)}/policies/${policyId}/versions/${versionId}/publish`, method: 'POST', body }),
      invalidatesTags: (_r, _e, a) => [{ type: 'PolicyVersion', id: a.versionId }, { type: 'Policy', id: a.policyId }, 'Audit'],
    }),
  }),
});

export const {
  useListOrgUnitsQuery, useCreateOrgUnitMutation, useUpdateOrgUnitMutation, useDeleteOrgUnitMutation, useListEmployeeRolesQuery,
  useListMembersQuery, useInviteMutation, useReissueInvitationMutation, useRevokeInvitationMutation, usePatchMemberMutation, useSetRolesMutation,
  useDeactivateMemberMutation, useActivateMemberMutation, useListCategoriesQuery, useCreateCategoryMutation, useUpdateCategoryMutation,
  useListPoliciesQuery, useCreatePolicyMutation, useGetPolicyQuery, useGetPolicyVersionQuery, useCreateDraftMutation, useSaveDraftMutation,
  useDeleteDraftMutation, usePublishVersionMutation,
} = adminApi;
