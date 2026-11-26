// MSW handlers mirroring Doc/10 shapes. They are the only HTTP double in the SPA (Doc/11 section 13).
import { http, HttpResponse } from 'msw';
import { EXP, T, bundle, dupNone, expense, explanationGenerated, meWith, mlLow, monitoring, policyViolation } from './fixtures';

const A = '*/api/v1';

export const problem = (status: number, code: string, extra: Record<string, unknown> = {}) =>
  HttpResponse.json(
    { type: `https://spendguard.example/problems/${code.toLowerCase().replace(/_/g, '-')}`, title: code, status, code, correlationId: 'corr-12345678', timestamp: '2026-11-25T14:03:11.482Z', ...extra },
    { status, headers: { 'Content-Type': 'application/problem+json' } },
  );

export const page = <X,>(items: X[]) => ({ items, page: 0, size: 20, totalItems: items.length, totalPages: items.length ? 1 : 0 });

export const handlers = [
  http.get(`${A}/auth/csrf`, () => new HttpResponse(null, { status: 204 })),
  http.get(`${A}/me`, () => HttpResponse.json(meWith(['REVIEWER']))),
  http.get(`${A}/tenants/${T}/me`, () => HttpResponse.json({
    tenant: { id: T, slug: 'acme', displayName: 'Acme Corp', status: 'ACTIVE', defaultCurrency: 'CAD', timeZone: 'America/Toronto', version: 'v1' },
    membership: { membershipId: 'm1', roles: ['REVIEWER'] }, roles: ['REVIEWER'], permissions: [],
  })),
  http.get(`${A}/tenants/${T}/categories`, () => HttpResponse.json([{ id: 'c1', code: 'HOTEL', displayName: 'Hotel', active: true, version: 'v1' }])),
  http.get(`${A}/tenants/${T}/models`, () => HttpResponse.json([{ id: 'mv1', version: 'iforest-2026.11.1', sha256: 'a'.repeat(64), threshold: 0.72, featureSchemaVersion: 'fs-v1', status: 'ACTIVE' }])),
  http.get(`${A}/tenants/${T}/review-queue`, () => HttpResponse.json(page([{
    id: EXP, status: 'SUBMITTED', version: 'v1', currentRevisionNo: 1, transactionDate: '2026-11-20', category: 'HOTEL', merchant: 'Fairmont', amount: { amount: '680.00', currency: 'CAD' },
    submittedAt: '2026-11-25T14:05:40.120Z', updatedAt: '2026-11-25T14:05:40.120Z', employee: { displayName: 'Sam Doe' },
    policy: { overall: 'VIOLATION', incomplete: false }, duplicate: { status: 'NO_MATCH' }, ml: { status: 'PENDING', riskLevel: null, score: null },
  }]))),
  http.get(`${A}/tenants/${T}/expenses`, () => HttpResponse.json(page([]))),
  http.get(`${A}/tenants/${T}/expenses/${EXP}`, () => HttpResponse.json(expense())),
  http.get(`${A}/tenants/${T}/expenses/${EXP}/revisions`, () => HttpResponse.json([{ revisionNo: 1, state: 'FROZEN', submittedAt: '2026-11-25T14:05:40.120Z' }])),
  http.get(`${A}/tenants/${T}/expenses/${EXP}/revisions/1`, () => HttpResponse.json(expense().currentRevision)),
  http.get(`${A}/tenants/${T}/expenses/${EXP}/history`, () => HttpResponse.json({ items: [], nextCursor: null })),
  http.get(`${A}/tenants/${T}/expenses/${EXP}/revisions/1/assessments`, () => HttpResponse.json(bundle())),
  http.get(`${A}/tenants/${T}/expenses/${EXP}/revisions/1/assessments/policy`, () => HttpResponse.json(policyViolation)),
  http.get(`${A}/tenants/${T}/expenses/${EXP}/revisions/1/assessments/duplicate`, () => HttpResponse.json(dupNone)),
  http.get(`${A}/tenants/${T}/expenses/${EXP}/revisions/1/assessments/ml`, () => HttpResponse.json([mlLow])),
  http.get(`${A}/tenants/${T}/expenses/${EXP}/revisions/1/evidence-summary`, () => HttpResponse.json({
    items: [{ evidenceRef: 'POL-1', fact: "HOTEL expense of CAD 680.00 exceeds the CAD 350.00 limit of rule 'Travel / HOTEL' by CAD 330.00." }],
  })),
  http.get(`${A}/tenants/${T}/expenses/${EXP}/revisions/1/explanations`, () => HttpResponse.json({ items: [explanationGenerated] })),
  http.get(`${A}/tenants/${T}/expenses/${EXP}/revisions/1/feedback`, () => HttpResponse.json([])),
  http.get(`${A}/tenants/${T}/monitoring/summary`, () => HttpResponse.json(monitoring())),
  http.get(`${A}/tenants/${T}/monitoring/inference-attempts`, () => HttpResponse.json({ items: [], nextCursor: null })),
];
