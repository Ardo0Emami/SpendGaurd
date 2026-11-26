import { baseApi, tenantPath } from '@/shared/api/baseApi';
import type {
  CursorPage, Expense, ExpenseInput, ExpenseListItem, HistoryItem, Page, PolicyAssessment, Revision, RevisionSummary, SubmitResponse,
} from '@/shared/api/types';
import { itemsOf } from '@/shared/api/baseApi';

const T = tenantPath;

export interface ExpenseFilters {
  tenantId: string; scope?: 'mine' | 'all'; status?: string[]; category?: string; transactionDateFrom?: string; transactionDateTo?: string;
  page?: number; size?: number; sort?: string;
}

export const expenseApi = baseApi.injectEndpoints({
  endpoints: (b) => ({
    listExpenses: b.query<Page<ExpenseListItem>, ExpenseFilters>({
      query: ({ tenantId, ...params }) => ({ url: `${T(tenantId)}/expenses`, params: { scope: 'mine', ...params } }),
      providesTags: [{ type: 'Expense', id: 'LIST' }],
    }),
    getExpense: b.query<Expense, { tenantId: string; expenseId: string }>({
      query: ({ tenantId, expenseId }) => ({ url: `${T(tenantId)}/expenses/${expenseId}` }),
      providesTags: (_r, _e, a) => [{ type: 'Expense', id: a.expenseId }],
    }),
    createExpense: b.mutation<Expense, { tenantId: string; body: ExpenseInput; idempotencyKey?: string }>({
      query: ({ tenantId, body, idempotencyKey }) => ({ url: `${T(tenantId)}/expenses`, method: 'POST', body, idempotencyKey }),
      invalidatesTags: [{ type: 'Expense', id: 'LIST' }],
    }),
    updateExpense: b.mutation<Expense, { tenantId: string; expenseId: string; body: ExpenseInput; expectedVersion: string }>({
      query: ({ tenantId, expenseId, body, expectedVersion }) => ({ url: `${T(tenantId)}/expenses/${expenseId}`, method: 'PUT', body: { ...body, expectedVersion } }),
      invalidatesTags: (_r, _e, a) => [{ type: 'Expense', id: a.expenseId }, { type: 'Expense', id: 'LIST' }, { type: 'History', id: a.expenseId }],
      async onQueryStarted(a, { dispatch, queryFulfilled }) {
        try { await queryFulfilled; } catch (e) {
          if ((e as { error?: { status?: number } }).error?.status === 409) dispatch(baseApi.util.invalidateTags([{ type: 'Expense', id: a.expenseId }]));
        }
      },
    }),
    /** The caller owns the Idempotency-Key: it is generated once per dialog open and reused on every retry (Doc/10 section 1.2). */
    submitExpense: b.mutation<SubmitResponse, { tenantId: string; expenseId: string; expectedVersion: string; idempotencyKey: string; clarificationResponse?: string }>({
      query: ({ tenantId, expenseId, expectedVersion, idempotencyKey, clarificationResponse }) => ({
        url: `${T(tenantId)}/expenses/${expenseId}/submit`,
        method: 'POST',
        idempotencyKey,
        body: clarificationResponse ? { expectedVersion, clarificationResponse } : { expectedVersion },
      }),
      invalidatesTags: (_r, _e, a) => [
        { type: 'Expense', id: a.expenseId }, { type: 'Expense', id: 'LIST' }, { type: 'History', id: a.expenseId },
        { type: 'Revision', id: a.expenseId }, { type: 'ReviewQueue', id: 'LIST' },
      ],
      async onQueryStarted(a, { dispatch, queryFulfilled }) {
        try { await queryFulfilled; } catch (e) {
          if ((e as { error?: { status?: number } }).error?.status === 409) dispatch(baseApi.util.invalidateTags([{ type: 'Expense', id: a.expenseId }]));
        }
      },
    }),
    getHistory: b.query<CursorPage<HistoryItem>, { tenantId: string; expenseId: string }>({
      query: ({ tenantId, expenseId }) => ({ url: `${T(tenantId)}/expenses/${expenseId}/history`, params: { limit: 200 } }),
      providesTags: (_r, _e, a) => [{ type: 'History', id: a.expenseId }],
    }),
    listRevisions: b.query<RevisionSummary[], { tenantId: string; expenseId: string }>({
      query: ({ tenantId, expenseId }) => ({ url: `${T(tenantId)}/expenses/${expenseId}/revisions` }),
      transformResponse: (d: RevisionSummary[] | { items: RevisionSummary[] }) => itemsOf(d),
      providesTags: (_r, _e, a) => [{ type: 'Revision', id: a.expenseId }],
    }),
    getRevision: b.query<Revision, { tenantId: string; expenseId: string; revisionNo: number }>({
      query: ({ tenantId, expenseId, revisionNo }) => ({ url: `${T(tenantId)}/expenses/${expenseId}/revisions/${revisionNo}` }),
      providesTags: (_r, _e, a) => [{ type: 'Revision', id: a.expenseId }],
    }),
    getPolicyAssessment: b.query<PolicyAssessment, { tenantId: string; expenseId: string; revisionNo: number }>({
      query: ({ tenantId, expenseId, revisionNo }) => ({ url: `${T(tenantId)}/expenses/${expenseId}/revisions/${revisionNo}/assessments/policy` }),
      providesTags: (_r, _e, a) => [{ type: 'Assessment', id: `${a.expenseId}:${a.revisionNo}` }],
    }),
  }),
});

export const {
  useListExpensesQuery, useGetExpenseQuery, useCreateExpenseMutation, useUpdateExpenseMutation, useSubmitExpenseMutation, useGetHistoryQuery,
  useListRevisionsQuery, useGetRevisionQuery, useGetPolicyAssessmentQuery,
} = expenseApi;
