import { useRef, useState } from 'react';
import { Alert, Button, Stack, TextField, Typography } from '@mui/material';
import { ConfirmDialog } from '@/shared/ui/ConfirmDialog';
import { asApiError } from '@/shared/api/problems';
import { baseApi } from '@/shared/api/baseApi';
import { useAppDispatch } from '@/shared/api/store';
import type { ApiError, MlAssessment } from '@/shared/api/types';
import { newIdempotencyKey } from '@/shared/lib/ids';
import { mlActions } from '@/entities/assessment/logic';
import { useListTenantModelsQuery } from '@/features/platform/api';
import { useReassessMlMutation, useRetryMlMutation } from './api';

interface Props { tenantId: string; expenseId: string; revisionNo: number; ml: MlAssessment | null; canAct: boolean }

/** Retry / reassess buttons following the D14 matrix (Doc/11 section 6.4). The server decides; the UI mirrors it. */
export function MlActions(props: Props) {
  const { tenantId, ml, canAct } = props;
  const models = useListTenantModelsQuery(tenantId, { skip: !canAct });
  const usable = (models.data ?? []).filter((m) => m.status === 'ACTIVE' || m.status === 'REGISTERED');
  const modelAvailable = usable.length > 0;
  const a = mlActions(ml, { canAct, modelAvailable });
  const [open, setOpen] = useState<'retry' | 'reassess' | null>(null);
  if (!canAct) return null;
  return (
    <Stack spacing={1} sx={{ mt: 2 }}>
      <Stack direction="row" spacing={1} flexWrap="wrap" useFlexGap>
        {a.retry !== 'hidden' && <Button variant="outlined" size="small" disabled={a.retry === 'disabled'} onClick={() => setOpen('retry')}>Retry scoring</Button>}
        {a.reassess !== 'hidden' && <Button variant="outlined" size="small" disabled={a.reassess === 'disabled'} onClick={() => setOpen('reassess')}>Reassess</Button>}
      </Stack>
      {a.note && <Typography variant="caption" role="status">{a.note}</Typography>}
      {open && <MlActionDialog {...props} kind={open} models={usable} onClose={() => setOpen(null)} />}
    </Stack>
  );
}

function MlActionDialog({ kind, tenantId, expenseId, revisionNo, ml, models, onClose }: Props & { kind: 'retry' | 'reassess'; models: { id: string; version: string; status: string }[]; onClose: () => void }) {
  const key = useRef(newIdempotencyKey()); // once per dialog open; reused on retry of the same action (D6)
  const dispatch = useAppDispatch();
  const [retry, r] = useRetryMlMutation();
  const [reassess, s] = useReassessMlMutation();
  const [model, setModel] = useState('');
  const [error, setError] = useState<ApiError | null>(null);
  const run = async () => {
    setError(null);
    try {
      if (kind === 'retry' && ml) await retry({ tenantId, expenseId, revisionNo, mlAssessmentId: ml.id, idempotencyKey: key.current }).unwrap();
      else await reassess({ tenantId, expenseId, revisionNo, modelVersionId: model || undefined, idempotencyKey: key.current }).unwrap();
      onClose();
    } catch (e) {
      const err = asApiError(e);
      if (['STALE_VERSION', 'IDEMPOTENCY_KEY_REUSED'].includes(err.code)) key.current = newIdempotencyKey();
      if (err.status === 409) dispatch(baseApi.util.invalidateTags([{ type: 'Assessment', id: `ml:${expenseId}:${revisionNo}` }]));
      setError(err);
    }
  };
  return (
    <ConfirmDialog
      open
      title={kind === 'retry' ? 'Retry ML scoring?' : 'Reassess with the ML model?'}
      confirmLabel={kind === 'retry' ? 'Retry scoring' : 'Reassess'}
      onClose={onClose}
      onConfirm={run}
      busy={r.isLoading || s.isLoading}
      error={error}
    >
      {kind === 'retry' ? (
        <Typography>The same assessment is queued again with its pinned model. A new score may change the evidence you are reviewing.</Typography>
      ) : (
        <>
          <Alert severity="info" sx={{ mb: 2 }}>
            Reassessment creates a new ML assessment; the previous one stays as history. It never changes a decision that was already recorded.
          </Alert>
          <TextField select label="Model version" fullWidth value={model} onChange={(e) => setModel(e.target.value)} slotProps={{ select: { native: true }, inputLabel: { shrink: true } }}>
            <option value="">Active model (default)</option>
            {models.filter((m) => m.status === 'REGISTERED').map((m) => <option key={m.id} value={m.id}>{m.version} (registered, verified on use)</option>)}
          </TextField>
        </>
      )}
    </ConfirmDialog>
  );
}
