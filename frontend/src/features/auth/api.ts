import { baseApi, tenantPath } from '@/shared/api/baseApi';
import type { MeResponse, TenantMe } from '@/shared/api/types';

export type RedeemRequest =
  | { mode: 'NEW_ACCOUNT'; token: string; password: string; displayName: string }
  | { mode: 'EXISTING_ACCOUNT'; token: string; consent: true };

export const authApi = baseApi.injectEndpoints({
  endpoints: (b) => ({
    getMe: b.query<MeResponse, void>({ query: () => ({ url: '/me' }), providesTags: ['Session'] }),
    getTenantMe: b.query<TenantMe, string>({ query: (tenantId) => ({ url: `${tenantPath(tenantId)}/me` }), providesTags: ['TenantMe'] }),
    login: b.mutation<MeResponse, { email: string; password: string }>({
      query: (body) => ({ url: '/auth/login', method: 'POST', body }),
      async onQueryStarted(_a, { dispatch, queryFulfilled }) {
        try {
          const { data } = await queryFulfilled;
          dispatch(authApi.util.upsertQueryData('getMe', undefined, data));
        } catch { /* surfaced by the form */ }
      },
    }),
    logout: b.mutation<null, void>({ query: () => ({ url: '/auth/logout', method: 'POST' }) }),
    bootstrap: b.mutation<unknown, { token: string; displayName: string; password: string }>({
      query: (body) => ({ url: '/auth/bootstrap', method: 'POST', body }),
    }),
    redeemInvitation: b.mutation<MeResponse, RedeemRequest>({
      query: (body) => ({ url: '/auth/invitations/redeem', method: 'POST', body }),
      async onQueryStarted(_a, { dispatch, queryFulfilled }) {
        try {
          const { data } = await queryFulfilled;
          dispatch(authApi.util.upsertQueryData('getMe', undefined, data)); // session id rotated: reload /me
        } catch { /* generic failure message in the page */ }
      },
    }),
    redeemCredentialReset: b.mutation<null, { token: string; newPassword: string }>({
      query: (body) => ({ url: '/auth/credential-reset/redeem', method: 'POST', body }),
    }),
  }),
});

export const {
  useGetMeQuery, useGetTenantMeQuery, useLoginMutation, useLogoutMutation, useBootstrapMutation, useRedeemInvitationMutation,
  useRedeemCredentialResetMutation,
} = authApi;
