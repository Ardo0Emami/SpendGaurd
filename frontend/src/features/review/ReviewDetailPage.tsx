import { useRef, useState } from 'react';
import { useParams, useSearchParams } from 'react-router-dom';
import { Alert, Box, Button, Paper, Stack, Tab, Tabs, Typography } from '@mui/material';
import { PageHeader } from '@/shared/ui/PageHeader';
import { ErrorState, LoadingState } from '@/shared/ui/states';
import { ExpenseStatusChip } from '@/shared/ui/StatusChip';
import { MoneyText } from '@/shared/ui/MoneyText';
import { formatTimestamp } from '@/shared/lib/dates';
import { announce, useAppDispatch } from '@/shared/api/store';
import type { Revision } from '@/shared/api/types';
import { DuplicatePanel, EvidenceSummaryPanel, PolicyPanel } from '@/entities/assessment/SignalPanels';
import { useTenant } from '@/entities/tenant/context';
import { useGetExpenseQuery, useGetPolicyAssessmentQuery, useGetRevisionQuery, useListRevisionsQuery } from '@/features/expenses/api';
import { HistoryPanel } from '@/features/expenses/HistoryPanel';
import { DecisionDialog } from './DecisionDialog';
import { FeedbackPanel } from './FeedbackPanel';
import { MlPanelContainer } from './MlPanelContainer';
import { ExplanationPanel, useViewedExplanationId } from './explanations';
import { useGetDuplicateQuery, useGetEvidenceSummaryQuery, useListMlQuery } from './api';

export default function ReviewDetailPage() {
  const { tenantId, membership, timeZone } = useTenant();
  const { expenseId = '' } = useParams();
  const [sp, setSp] = useSearchParams();
  const expense = useGetExpenseQuery({ tenantId, expenseId });
  const revs = useListRevisionsQuery({ tenantId, expenseId });
  const [decided, setDecided] = useState<string | null>(null);
  const [dialog, setDialog] = useState(false);
  const dispatch = useAppDispatch();
  const banner = useRef<HTMLDivElement>(null);

  const e = expense.data;
  const frozen = (revs.data ?? []).filter((r) => r.state !== 'DRAFT').map((r) => r.revisionNo);
  const latest = frozen.length ? Math.max(...frozen) : e?.currentRevisionNo;
  const revParam = parseInt(sp.get('rev') ?? '', 10);
  const revisionNo = Number.isFinite(revParam) && revParam >= 1 ? revParam : latest;

  if (expense.isLoading || (revs.isLoading && !revs.data)) return <LoadingState label="Loading expense" />;
  if (expense.error || !e || !revisionNo) return <ErrorState error={expense.error} onRetry={expense.refetch} />;

  const own = e.employeeMembershipId === membership.membershipId;
  const isLatest = revisionNo === latest;
  const canDecide = !own && e.status === 'SUBMITTED' && isLatest;

  return (
    <>
      <PageHeader
        title={`${e.currentRevision.merchant ?? 'Expense'} · Revision ${revisionNo}${isLatest ? ' (current)' : ' (superseded)'}`}
        crumbs={[{ label: 'Review queue', to: `/t/${tenantId}/review` }, { label: 'Expense' }]}
        actions={<ExpenseStatusChip status={e.status} />}
      />
      <Typography variant="body2" color="text.secondary" sx={{ mb: 2 }}>
        {e.employee?.displayName ? `Submitted by ${e.employee.displayName}. ` : ''}Expense id {e.id}
      </Typography>
      <Box ref={banner} tabIndex={-1} sx={{ outline: 'none' }} role="status" aria-live="polite">
        {decided && <Alert severity="success" sx={{ mb: 2 }}>{decided}</Alert>}
      </Box>

      {(revs.data?.length ?? 0) > 1 && (
        <Tabs value={revisionNo} onChange={(_x, v: number) => setSp(v === latest ? {} : { rev: String(v) })} aria-label="Revisions" sx={{ mb: 2 }}>
          {(revs.data ?? []).filter((r) => r.state !== 'DRAFT').map((r) => (
            <Tab key={r.revisionNo} value={r.revisionNo} label={`Revision ${r.revisionNo}${r.revisionNo === latest ? ' (current)' : ' (superseded)'}`} />
          ))}
        </Tabs>
      )}
      {!isLatest && <Alert severity="info" sx={{ mb: 2 }}>This revision is superseded and read-only. Its frozen evidence is shown; decisions apply to the current revision only.</Alert>}

      <Stack direction={{ xs: 'column', md: 'row' }} spacing={2} sx={{ mb: 2 }}>
        <TransactionCard tenantId={tenantId} expenseId={e.id} revisionNo={revisionNo} timeZone={timeZone} />
        <Paper component="section" aria-labelledby="decision-area" sx={{ p: 2, flex: 1 }}>
          <Typography id="decision-area" variant="h6" component="h2">Decision</Typography>
          {own ? (
            <Alert severity="info" sx={{ mt: 1 }}>You cannot decide your own expense.</Alert>
          ) : canDecide ? (
            <Button variant="contained" sx={{ mt: 1 }} onClick={() => setDialog(true)}>Record decision</Button>
          ) : (
            <Typography sx={{ mt: 1 }}>{e.status === 'SUBMITTED' ? 'Decisions are only recorded on the current revision.' : 'A decision was already recorded or none is possible in this state.'}</Typography>
          )}
        </Paper>
      </Stack>

      <PolicyPane tenantId={tenantId} expenseId={e.id} revisionNo={revisionNo} />
      <DuplicatePane tenantId={tenantId} expenseId={e.id} revisionNo={revisionNo} />
      <MlPanelContainer tenantId={tenantId} expenseId={e.id} revisionNo={revisionNo} canAct={!own} />
      <EvidencePane tenantId={tenantId} expenseId={e.id} revisionNo={revisionNo} />
      <ExplanationPanel tenantId={tenantId} expenseId={e.id} revisionNo={revisionNo} canGenerate={!own} isLatestRevision={isLatest} />
      <FeedbackSection tenantId={tenantId} expenseId={e.id} revisionNo={revisionNo} canAct={!own} />

      <Paper component="section" aria-labelledby="history-title" sx={{ p: 2 }}>
        <Typography id="history-title" variant="h6" component="h2" sx={{ mb: 1 }}>Workflow history</Typography>
        <HistoryPanel tenantId={tenantId} expenseId={e.id} timeZone={timeZone} />
      </Paper>

      {dialog && (
        <DecisionHost
          tenantId={tenantId}
          expense={e}
          revisionNo={revisionNo}
          onClose={() => setDialog(false)}
          onDecided={(d) => {
            setDialog(false);
            const text = `Decision recorded: ${d.decision.replace(/_/g, ' ').toLowerCase()}. Expense status is now ${(d.expense?.status ?? '').replace(/_/g, ' ').toLowerCase()}.`;
            setDecided(text);
            dispatch(announce(text));
            setTimeout(() => banner.current?.focus(), 0); // focus moves to the status banner after a successful decision
          }}
        />
      )}
    </>
  );
}

function DecisionHost(p: { tenantId: string; expense: NonNullable<ReturnType<typeof useGetExpenseQuery>['data']>; revisionNo: number; onClose: () => void; onDecided: Parameters<typeof DecisionDialog>[0]['onDecided'] }) {
  const viewed = useViewedExplanationId({ tenantId: p.tenantId, expenseId: p.expense.id, revisionNo: p.revisionNo });
  return <DecisionDialog {...p} viewedExplanationId={viewed} />;
}

function TransactionCard({ tenantId, expenseId, revisionNo, timeZone }: { tenantId: string; expenseId: string; revisionNo: number; timeZone?: string }) {
  const q = useGetRevisionQuery({ tenantId, expenseId, revisionNo });
  const r: Revision | undefined = q.data;
  return (
    <Paper component="section" aria-labelledby="txn-title" sx={{ p: 2, flex: 1 }}>
      <Typography id="txn-title" variant="h6" component="h2">Transaction</Typography>
      {q.isLoading && <LoadingState label="Loading transaction" rows={2} />}
      {q.error && <ErrorState error={q.error} onRetry={q.refetch} />}
      {r && (
        <Box component="dl" sx={{ m: 0, display: 'grid', gridTemplateColumns: 'max-content 1fr', columnGap: 2, rowGap: 0.5 }}>
          <dt>Date</dt><dd>{r.transactionDate}</dd>
          <dt>Merchant</dt><dd>{r.merchant}</dd>
          <dt>Category</dt><dd>{r.category} · Country {r.country}</dd>
          <dt>Amount</dt><dd><MoneyText value={r.amount} /></dd>
          <dt>Description (untrusted text)</dt><dd>{r.description ?? '-'}</dd>
          <dt>Receipt reference</dt><dd>{r.receiptRef ?? '-'}</dd>
          {r.submittedAt && (<><dt>Submitted</dt><dd>{formatTimestamp(r.submittedAt, timeZone)}</dd></>)}
          {r.clarificationResponse && (<><dt>Employee response</dt><dd>{r.clarificationResponse}</dd></>)}
        </Box>
      )}
    </Paper>
  );
}

function PolicyPane(a: { tenantId: string; expenseId: string; revisionNo: number }) {
  const q = useGetPolicyAssessmentQuery(a);
  if (q.isLoading) return <LoadingState label="Loading policy result" rows={2} />;
  if (q.error) return <ErrorState error={q.error} onRetry={q.refetch} title="The policy result could not be loaded" />;
  return <PolicyPanel policy={q.data ?? null} />;
}

function DuplicatePane(a: { tenantId: string; expenseId: string; revisionNo: number }) {
  const q = useGetDuplicateQuery(a);
  if (q.isLoading) return <LoadingState label="Loading duplicate check" rows={2} />;
  if (q.error) return <ErrorState error={q.error} onRetry={q.refetch} title="The duplicate check could not be loaded" />;
  return <DuplicatePanel duplicate={q.data ?? null} matchHref={(id) => `/t/${a.tenantId}/review/${id}`} />;
}

function EvidencePane(a: { tenantId: string; expenseId: string; revisionNo: number }) {
  const q = useGetEvidenceSummaryQuery(a);
  if (q.isLoading) return <LoadingState label="Loading evidence summary" rows={2} />;
  if (q.error) return <ErrorState error={q.error} onRetry={q.refetch} title="The evidence summary could not be loaded" />;
  return <EvidenceSummaryPanel summary={q.data ?? null} />;
}

function FeedbackSection(a: { tenantId: string; expenseId: string; revisionNo: number; canAct: boolean }) {
  const ml = useListMlQuery(a);
  const active = (ml.data ?? []).find((r) => r.isActive !== false) ?? ml.data?.[0];
  return <FeedbackPanel {...a} mlModelVersion={active?.modelVersion} mlScored={active?.status === 'SUCCEEDED'} />;
}
