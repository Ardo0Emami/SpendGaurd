import { baseApi, EXPLANATION_TIMEOUT_MS, itemsOf, tenantPath } from '@/shared/api/baseApi';
import type {
  AssessmentBundle, Decision, DecisionRequest, DuplicateAssessment, EvidenceSummary, Explanation, FeedbackItem, MlAssessment, Page, ReviewQueueItem, Signal, Usefulness,
} from '@/shared/api/types';

const T = tenantPath;
const rev = (t: string, e: string, r: number) => `${T(t)}/expenses/${e}/revisions/${r}`;
const aKey = (e: string, r: number) => `${e}:${r}`;
type Rv = { tenantId: string; expenseId: string; revisionNo: number };

export interface QueueFilters {
  tenantId: string; status?: string[]; category?: string; transactionDateFrom?: string; transactionDateTo?: string; hasViolation?: boolean;
  possibleDuplicate?: boolean; riskLevel?: string; mlStatus?: string; q?: string; amountMin?: string; amountMax?: string; page?: number; size?: number; sort?: string;
}

export const reviewApi = baseApi.injectEndpoints({
  endpoints: (b) => ({
    listQueue: b.query<Page<ReviewQueueItem>, QueueFilters>({
      query: ({ tenantId, ...params }) => ({ url: `${T(tenantId)}/review-queue`, params }),
      providesTags: [{ type: 'ReviewQueue', id: 'LIST' }],
    }),
    getBundle: b.query<AssessmentBundle, Rv>({
      query: (a) => ({ url: `${rev(a.tenantId, a.expenseId, a.revisionNo)}/assessments` }),
      providesTags: (_r, _e, a) => [{ type: 'Assessment', id: aKey(a.expenseId, a.revisionNo) }],
    }),
    getDuplicate: b.query<DuplicateAssessment, Rv>({
      query: (a) => ({ url: `${rev(a.tenantId, a.expenseId, a.revisionNo)}/assessments/duplicate` }),
      providesTags: (_r, _e, a) => [{ type: 'Assessment', id: aKey(a.expenseId, a.revisionNo) }],
    }),
    listMl: b.query<MlAssessment[], Rv>({
      query: (a) => ({ url: `${rev(a.tenantId, a.expenseId, a.revisionNo)}/assessments/ml`, params: { includeAttempts: true } }),
      transformResponse: (d: MlAssessment[] | { items: MlAssessment[] }) => itemsOf(d),
      providesTags: (_r, _e, a) => [{ type: 'Assessment', id: `ml:${aKey(a.expenseId, a.revisionNo)}` }],
    }),
    retryMl: b.mutation<MlAssessment, Rv & { mlAssessmentId: string; idempotencyKey: string }>({
      query: (a) => ({ url: `${rev(a.tenantId, a.expenseId, a.revisionNo)}/assessments/ml/${a.mlAssessmentId}/retry`, method: 'POST', idempotencyKey: a.idempotencyKey }),
      invalidatesTags: (_r, _e, a) => [
        { type: 'Assessment', id: aKey(a.expenseId, a.revisionNo) }, { type: 'Assessment', id: `ml:${aKey(a.expenseId, a.revisionNo)}` },
        { type: 'Explanation', id: aKey(a.expenseId, a.revisionNo) }, { type: 'ReviewQueue', id: 'LIST' }, 'Audit',
      ],
    }),
    reassessMl: b.mutation<MlAssessment, Rv & { modelVersionId?: string; idempotencyKey: string }>({
      query: (a) => ({
        url: `${rev(a.tenantId, a.expenseId, a.revisionNo)}/assessments/ml/reassessments`, method: 'POST', idempotencyKey: a.idempotencyKey,
        body: a.modelVersionId ? { modelVersionId: a.modelVersionId } : {},
      }),
      invalidatesTags: (_r, _e, a) => [
        { type: 'Assessment', id: aKey(a.expenseId, a.revisionNo) }, { type: 'Assessment', id: `ml:${aKey(a.expenseId, a.revisionNo)}` },
        { type: 'Explanation', id: aKey(a.expenseId, a.revisionNo) }, { type: 'ReviewQueue', id: 'LIST' }, 'Audit',
      ],
    }),
    decide: b.mutation<Decision, { tenantId: string; expenseId: string; body: DecisionRequest }>({
      query: ({ tenantId, expenseId, body }) => ({ url: `${T(tenantId)}/expenses/${expenseId}/decisions`, method: 'POST', body }),
      invalidatesTags: (r, _e, a) => (r
        ? [
          { type: 'Expense', id: a.expenseId }, { type: 'ReviewQueue', id: 'LIST' }, { type: 'History', id: a.expenseId },
          { type: 'Assessment', id: aKey(a.expenseId, a.body.revisionNo) }, 'Audit',
        ]
        : []),
      async onQueryStarted(a, { dispatch, queryFulfilled }) {
        try { await queryFulfilled; } catch (e) {
          const err = (e as { error?: { status?: number; code?: string } }).error;
          if (err?.status === 409) {
            const k = aKey(a.expenseId, a.body.revisionNo);
            // STALE_VERSION and friends refetch the expense; EVIDENCE_CHANGED also refetches assessments and explanations (doc 11 section 6.2)
            const tags: Parameters<typeof baseApi.util.invalidateTags>[0] = [{ type: 'Expense', id: a.expenseId }];
            if (err.code === 'EVIDENCE_CHANGED') tags.push({ type: 'Assessment', id: k }, { type: 'Explanation', id: k });
            dispatch(baseApi.util.invalidateTags(tags));
          }
        }
      },
    }),
    getFeedback: b.query<FeedbackItem[], Rv>({
      query: (a) => ({ url: `${rev(a.tenantId, a.expenseId, a.revisionNo)}/feedback` }),
      transformResponse: (d: FeedbackItem[] | { items: FeedbackItem[] }) => itemsOf(d),
      providesTags: (_r, _e, a) => [{ type: 'Feedback', id: aKey(a.expenseId, a.revisionNo) }],
    }),
    postFeedback: b.mutation<FeedbackItem[], Rv & { items: { signal: Signal; usefulness: Usefulness; comment?: string }[] }>({
      query: (a) => ({ url: `${rev(a.tenantId, a.expenseId, a.revisionNo)}/feedback`, method: 'POST', body: { items: a.items } }),
      invalidatesTags: (_r, _e, a) => [{ type: 'Feedback', id: aKey(a.expenseId, a.revisionNo) }, 'Monitoring'],
    }),
    getEvidenceSummary: b.query<EvidenceSummary, Rv>({
      query: (a) => ({ url: `${rev(a.tenantId, a.expenseId, a.revisionNo)}/evidence-summary` }),
      transformResponse: (d: EvidenceSummary | EvidenceSummary['items']) => (Array.isArray(d) ? { items: d } : d),
      providesTags: (_r, _e, a) => [{ type: 'Assessment', id: aKey(a.expenseId, a.revisionNo) }],
    }),
    listExplanations: b.query<Explanation[], Rv>({
      query: (a) => ({ url: `${rev(a.tenantId, a.expenseId, a.revisionNo)}/explanations` }),
      transformResponse: (d: Explanation[] | { items: Explanation[] }) => itemsOf(d),
      providesTags: (_r, _e, a) => [{ type: 'Explanation', id: aKey(a.expenseId, a.revisionNo) }],
    }),
    /** No Idempotency-Key (D6), never auto-retried; 90 s client timeout (Doc/03 section 16.1). */
    generateExplanation: b.mutation<Explanation, Rv>({
      query: (a) => ({ url: `${rev(a.tenantId, a.expenseId, a.revisionNo)}/explanations`, method: 'POST', timeoutMs: EXPLANATION_TIMEOUT_MS }),
      invalidatesTags: (_r, _e, a) => [{ type: 'Explanation', id: aKey(a.expenseId, a.revisionNo) }, 'Audit'],
    }),
  }),
});

export const {
  useListQueueQuery, useGetBundleQuery, useGetDuplicateQuery, useListMlQuery, useRetryMlMutation, useReassessMlMutation, useDecideMutation, useGetFeedbackQuery,
  usePostFeedbackMutation, useGetEvidenceSummaryQuery, useListExplanationsQuery, useGenerateExplanationMutation,
} = reviewApi;
