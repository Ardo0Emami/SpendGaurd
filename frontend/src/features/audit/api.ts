import { baseApi, tenantPath } from '@/shared/api/baseApi';
import type { AuditEvent, CursorPage, InferenceAttempt, MonitoringSummary } from '@/shared/api/types';

const T = tenantPath;

export interface AuditFilters {
  tenantId: string; cursor?: string; from?: string; to?: string; resourceType?: string; resourceId?: string; action?: string; actorId?: string;
  outcome?: string; correlationId?: string; limit?: number;
}
export interface MonitoringFilters { tenantId: string; from?: string; to?: string; modelVersion?: string; feedbackAsOf?: string }

export const auditApi = baseApi.injectEndpoints({
  endpoints: (b) => ({
    listAuditEvents: b.query<CursorPage<AuditEvent>, AuditFilters>({
      query: ({ tenantId, ...params }) => ({ url: `${T(tenantId)}/audit-events`, params: { limit: 50, ...params } }),
      providesTags: [{ type: 'Audit', id: 'LIST' }],
    }),
    getJourney: b.query<CursorPage<AuditEvent>, { tenantId: string; expenseId: string; cursor?: string; revisionNo?: number }>({
      query: ({ tenantId, expenseId, ...params }) => ({ url: `${T(tenantId)}/expenses/${expenseId}/audit-events`, params: { limit: 100, ...params } }),
      providesTags: (_r, _e, a) => [{ type: 'Audit', id: a.expenseId }],
    }),
    getMonitoring: b.query<MonitoringSummary, MonitoringFilters>({
      query: ({ tenantId, ...params }) => ({ url: `${T(tenantId)}/monitoring/summary`, params }),
      providesTags: ['Monitoring'],
    }),
    listInferenceAttempts: b.query<CursorPage<InferenceAttempt>, { tenantId: string; cursor?: string; status?: string; modelVersion?: string; from?: string; to?: string }>({
      query: ({ tenantId, ...params }) => ({ url: `${T(tenantId)}/monitoring/inference-attempts`, params: { limit: 25, ...params } }),
      providesTags: ['Monitoring'],
    }),
  }),
});

export const { useListAuditEventsQuery, useGetJourneyQuery, useGetMonitoringQuery, useListInferenceAttemptsQuery } = auditApi;
