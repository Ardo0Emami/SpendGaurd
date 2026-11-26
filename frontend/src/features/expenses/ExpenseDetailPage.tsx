import { useState } from 'react';
import { useLocation, useParams } from 'react-router-dom';
import { Alert, AlertTitle, Box, Button, Paper, Stack, Typography } from '@mui/material';
import { PageHeader } from '@/shared/ui/PageHeader';
import { ErrorState, LoadingState } from '@/shared/ui/states';
import { ExpenseStatusChip } from '@/shared/ui/StatusChip';
import { asApiError } from '@/shared/api/problems';
import type { ApiError, Expense } from '@/shared/api/types';
import { formatTimestamp } from '@/shared/lib/dates';
import { useTenant } from '@/entities/tenant/context';
import { PolicyPanel } from '@/entities/assessment/SignalPanels';
import { useListCategoriesQuery } from '@/features/admin/api';
import { useGetExpenseQuery, useGetHistoryQuery, useGetPolicyAssessmentQuery, useUpdateExpenseMutation } from './api';
import { ExpenseForm } from './ExpenseForm';
import { HistoryPanel } from './HistoryPanel';
import { SubmitDialog } from './SubmitDialog';
import { fromRevision, toExpenseInput } from './schema';

function ClarificationBanner({ tenantId, expenseId }: { tenantId: string; expenseId: string }) {
  const { data } = useGetHistoryQuery({ tenantId, expenseId });
  const q = [...(data?.items ?? [])].reverse().find((i) => i.kind === 'DECISION' && i.decision === 'REQUEST_CLARIFICATION');
  return (
    <Alert severity="warning" sx={{ mb: 2 }} role="status">
      <AlertTitle>The reviewer asked for clarification</AlertTitle>
      {q?.reason ?? 'Review the history below, update the expense and resubmit it.'}
    </Alert>
  );
}

/** Employee view: status, current revision, edit controls only for DRAFT and NEEDS_CLARIFICATION (the server rejects other edits too). */
export default function ExpenseDetailPage() {
  const { tenantId, timeZone, defaultCurrency } = useTenant();
  const { expenseId = '' } = useParams();
  const loc = useLocation();
  const { data: e, isLoading, error, refetch } = useGetExpenseQuery({ tenantId, expenseId });
  const categories = useListCategoriesQuery({ tenantId, active: true });
  const [update, { isLoading: saving }] = useUpdateExpenseMutation();
  const [saveError, setSaveError] = useState<ApiError | null>(null);
  const [submitOpen, setSubmitOpen] = useState<boolean>(!!(loc.state as { openSubmit?: boolean } | null)?.openSubmit);
  const [saved, setSaved] = useState(false);
  const [fresh, setFresh] = useState<Expense | null>(null);

  if (isLoading) return <LoadingState label="Loading expense" />;
  if (error || !e) return <ErrorState error={error} onRetry={refetch} />;

  const editable = e.status === 'DRAFT' || e.status === 'NEEDS_CLARIFICATION';
  const r = e.currentRevision;
  const policyRev = r.state === 'FROZEN' ? e.currentRevisionNo : e.currentRevisionNo - 1;

  return (
    <>
      <PageHeader
        title={r.merchant || 'Untitled draft'}
        crumbs={[{ label: 'My expenses', to: `/t/${tenantId}/expenses` }, { label: 'Expense' }]}
        actions={<ExpenseStatusChip status={e.status} />}
      />
      {e.status === 'NEEDS_CLARIFICATION' && <ClarificationBanner tenantId={tenantId} expenseId={e.id} />}
      {e.status === 'SUBMITTED' && <Alert severity="info" sx={{ mb: 2 }}>Submitted for review. The risk assessment may still be pending; no outcome is implied.</Alert>}
      {e.status === 'NEEDS_CLARIFICATION' && r.state === 'DRAFT' && <Typography variant="body2" sx={{ mb: 1 }}>You are editing revision {r.revisionNo}; the earlier revision stays unchanged.</Typography>}
      <Stack direction={{ xs: 'column', lg: 'row' }} spacing={3} alignItems="flex-start">
        <Paper sx={{ p: 2, flexGrow: 1, width: '100%' }}>
          <Typography variant="h6" component="h2" sx={{ mb: 2 }}>{editable ? `Revision ${r.revisionNo}` : `Revision ${r.revisionNo} (read-only)`}</Typography>
          <ExpenseForm
            key={`${e.id}:${e.version}`}
            initial={fromRevision(r, defaultCurrency)}
            categories={categories.data ?? []}
            readOnly={!editable}
            busy={saving}
            error={saveError}
            submitLabel={e.status === 'NEEDS_CLARIFICATION' ? 'Save and resubmit' : 'Submit'}
            onSave={async (v, thenSubmit) => {
              setSaveError(null); setSaved(false);
              try {
                // use the saved resource (fresh version) for the submit so the refetch race cannot produce a STALE_VERSION
                setFresh(await update({ tenantId, expenseId: e.id, body: toExpenseInput(v), expectedVersion: e.version }).unwrap());
                setSaved(true);
                if (thenSubmit) setSubmitOpen(true);
              } catch (x) {
                const err = asApiError(x);
                setSaveError(err);
                throw err;
              }
            }}
          />
          <Box role="status" aria-live="polite">{saved && <Typography variant="body2" sx={{ mt: 1 }}>Draft saved.</Typography>}</Box>
          {editable && (
            <Button sx={{ mt: 2 }} onClick={() => setSubmitOpen(true)} variant="text">
              {e.status === 'NEEDS_CLARIFICATION' ? 'Resubmit without further changes' : 'Submit without further changes'}
            </Button>
          )}
          {r.submittedAt && <Typography variant="caption" component="p" sx={{ mt: 1 }}>Submitted {formatTimestamp(r.submittedAt, timeZone)}</Typography>}
        </Paper>
        <Box sx={{ width: '100%', maxWidth: { lg: 520 } }}>
          {e.status !== 'DRAFT' && policyRev >= 1 && <PolicyForEmployee tenantId={tenantId} expense={e} revisionNo={policyRev} />}
          <Typography variant="h6" component="h2" sx={{ mb: 1 }}>Workflow history</Typography>
          <HistoryPanel tenantId={tenantId} expenseId={e.id} timeZone={timeZone} />
        </Box>
      </Stack>
      {submitOpen && <SubmitDialog tenantId={tenantId} expense={fresh ?? e} onClose={() => { setSubmitOpen(false); setFresh(null); }} />}
    </>
  );
}

function PolicyForEmployee({ tenantId, expense, revisionNo }: { tenantId: string; expense: Expense; revisionNo: number }) {
  const { data, isLoading, error } = useGetPolicyAssessmentQuery({ tenantId, expenseId: expense.id, revisionNo });
  if (isLoading) return <LoadingState label="Loading policy result" rows={1} />;
  if (error) return null; // the policy result is optional for the employee view
  return <PolicyPanel policy={data ?? null} />;
}
