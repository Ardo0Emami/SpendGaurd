import { useEffect, useRef } from 'react';
import { Button, Typography } from '@mui/material';
import { ErrorState, LoadingState } from '@/shared/ui/states';
import { baseApi } from '@/shared/api/baseApi';
import { announce, useAppDispatch } from '@/shared/api/store';
import { MlPanel, mlLabel } from '@/entities/assessment/SignalPanels';
import { MlActions } from './MlActions';
import { useListMlQuery } from './api';
import { useMlPolling } from './useMlPolling';

export function MlPanelContainer({ tenantId, expenseId, revisionNo, canAct }: { tenantId: string; expenseId: string; revisionNo: number; canAct: boolean }) {
  const q = useListMlQuery({ tenantId, expenseId, revisionNo });
  const dispatch = useAppDispatch();
  const rows = q.data ?? [];
  const active = rows.find((r) => r.isActive !== false) ?? rows[0] ?? null;
  const { stalled, restart } = useMlPolling(active?.status, q.refetch);

  // Announce status changes only (not every poll) and refresh the evidence token / summary / explanation derived state.
  const last = useRef<string | undefined>(undefined);
  useEffect(() => {
    const cur = active ? `${active.id}:${active.status}:${active.riskLevel ?? ''}` : undefined;
    if (last.current !== undefined && cur !== undefined && cur !== last.current && active) {
      dispatch(announce(active.status === 'PENDING' ? 'ML risk assessment is pending' : `ML risk assessment ${active.status === 'SUCCEEDED' ? 'completed' : 'update'}: ${mlLabel(active).toLowerCase()}`));
      dispatch(baseApi.util.invalidateTags([{ type: 'Assessment', id: `${expenseId}:${revisionNo}` }, { type: 'Explanation', id: `${expenseId}:${revisionNo}` }]));
    }
    last.current = cur;
  }, [active, dispatch, expenseId, revisionNo]);

  if (q.isLoading) return <LoadingState label="Loading ML assessment" />;
  if (q.error && !q.data) return <ErrorState error={q.error} onRetry={q.refetch} title="The ML assessment could not be loaded" />;
  return (
    <MlPanel
      ml={active}
      actions={(
        <>
          {active?.status === 'PENDING' && stalled && (
            <Typography variant="body2" sx={{ mt: 1 }}>Still processing. Refresh to check again. <Button size="small" onClick={() => { restart(); void q.refetch(); }}>Refresh</Button></Typography>
          )}
          <MlActions tenantId={tenantId} expenseId={expenseId} revisionNo={revisionNo} ml={active} canAct={canAct} />
        </>
      )}
    />
  );
}
