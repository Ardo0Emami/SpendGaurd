import { useRef, useState } from 'react';
import { Alert, Button, CircularProgress, Dialog, DialogActions, DialogContent, DialogTitle, TextField, Typography } from '@mui/material';
import { ErrorState } from '@/shared/ui/states';
import { asApiError } from '@/shared/api/problems';
import type { ApiError, Expense } from '@/shared/api/types';
import { newIdempotencyKey } from '@/shared/lib/ids';
import { MoneyText } from '@/shared/ui/MoneyText';
import { useSubmitExpenseMutation } from './api';

const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));
// A new business request needs a new key; transport failures keep the key so the server can replay (Doc/10 section 1.2).
const NEW_KEY_CODES = new Set(['STALE_VERSION', 'INVALID_STATE_TRANSITION', 'IDEMPOTENCY_KEY_REUSED', 'VALIDATION_FAILED']);

/**
 * Mounted only while open: the Idempotency-Key is generated once per dialog open and reused on every retry of the same submit.
 * On `409 IDEMPOTENCY_IN_PROGRESS` it waits (Retry-After) and retries with the same key.
 */
export function SubmitDialog({ tenantId, expense, onClose, onSubmitted }: {
  tenantId: string; expense: Expense; onClose: () => void; onSubmitted?: () => void;
}) {
  const key = useRef(newIdempotencyKey());
  const [submit, { isLoading }] = useSubmitExpenseMutation();
  const [error, setError] = useState<ApiError | null>(null);
  const [waiting, setWaiting] = useState(false);
  const [done, setDone] = useState(false);
  const [response, setResponse] = useState('');
  const clarification = expense.status === 'NEEDS_CLARIFICATION';
  const r = expense.currentRevision;

  const run = async () => {
    setError(null);
    for (let attempt = 0; attempt < 4; attempt++) {
      try {
        await submit({
          tenantId, expenseId: expense.id, expectedVersion: expense.version, idempotencyKey: key.current,
          clarificationResponse: clarification && response.trim() ? response.trim() : undefined,
        }).unwrap();
        setWaiting(false);
        setDone(true);
        onSubmitted?.();
        return;
      } catch (e) {
        const err = asApiError(e);
        if (err.code === 'IDEMPOTENCY_IN_PROGRESS' && attempt < 3) {
          setWaiting(true);
          await sleep((err.retryAfter ?? 1) * 1000);
          continue;
        }
        setWaiting(false);
        if (NEW_KEY_CODES.has(err.code)) key.current = newIdempotencyKey();
        setError(err);
        return;
      }
    }
  };

  return (
    <Dialog open onClose={isLoading ? undefined : onClose} aria-labelledby="submit-title" fullWidth maxWidth="sm">
      <DialogTitle id="submit-title">{done ? 'Expense submitted' : clarification ? 'Resubmit expense' : 'Submit expense'}</DialogTitle>
      <DialogContent>
        {done ? (
          <Alert severity="success" role="status">Submitted. Risk assessment pending; the result is not known yet.</Alert>
        ) : (
          <>
            <Typography>{r.merchant} - <MoneyText value={r.amount} /> on {r.transactionDate}</Typography>
            <Typography variant="body2" sx={{ my: 1 }}>After submitting, this revision is frozen and goes to review.</Typography>
            {clarification && (
              <TextField label="Response to the reviewer (optional)" multiline minRows={2} fullWidth value={response} onChange={(e) => setResponse(e.target.value)} slotProps={{ htmlInput: { maxLength: 2000 } }} />
            )}
            {waiting && <Alert severity="info" role="status" sx={{ mt: 1 }}>The same request is still being processed. Waiting for it to finish.</Alert>}
            {error && <ErrorState error={error} title="The expense was not submitted" />}
          </>
        )}
      </DialogContent>
      <DialogActions>
        {done ? <Button onClick={onClose} variant="contained">Close</Button> : (
          <>
            <Button onClick={onClose} disabled={isLoading}>Cancel</Button>
            <Button variant="contained" onClick={run} disabled={isLoading} startIcon={isLoading ? <CircularProgress size={16} aria-hidden /> : undefined}>
              {error ? 'Retry submit' : clarification ? 'Resubmit' : 'Submit'}
            </Button>
          </>
        )}
      </DialogActions>
    </Dialog>
  );
}
