import { useState } from 'react';
import { Alert, Button, FormControl, FormControlLabel, FormLabel, Paper, Radio, RadioGroup, Stack, TextField, Typography } from '@mui/material';
import { ErrorState, LoadingState } from '@/shared/ui/states';
import { asApiError, messageFor } from '@/shared/api/problems';
import type { ApiError, Signal, Usefulness } from '@/shared/api/types';
import { humanize } from '@/shared/lib/text';
import { useGetFeedbackQuery, usePostFeedbackMutation } from './api';

const SIGNALS: { signal: Signal; label: string }[] = [
  { signal: 'POLICY', label: 'Policy' }, { signal: 'DUPLICATE', label: 'Duplicate check' }, { signal: 'ML', label: 'ML risk' },
];

/** Per-signal usefulness, separate from the decision (AC-06.7). Feedback is immutable: recorded signals are read-only. */
export function FeedbackPanel({ tenantId, expenseId, revisionNo, canAct, mlModelVersion, mlScored }: {
  tenantId: string; expenseId: string; revisionNo: number; canAct: boolean; mlModelVersion?: string | null; mlScored: boolean;
}) {
  const q = useGetFeedbackQuery({ tenantId, expenseId, revisionNo });
  const [post, { isLoading }] = usePostFeedbackMutation();
  const [choice, setChoice] = useState<Partial<Record<Signal, Usefulness>>>({});
  const [comment, setComment] = useState<Partial<Record<Signal, string>>>({});
  const [error, setError] = useState<ApiError | null>(null);
  const [done, setDone] = useState(false);

  if (q.isLoading) return <LoadingState label="Loading feedback" />;
  if (q.error && !q.data) return <ErrorState error={q.error} onRetry={q.refetch} />;
  const recorded = new Map((q.data ?? []).map((f) => [f.signal, f]));
  const items = SIGNALS.filter((s) => choice[s.signal] && !recorded.has(s.signal)).map((s) => ({ signal: s.signal, usefulness: choice[s.signal] as Usefulness, comment: comment[s.signal]?.trim() || undefined }));

  const submit = async () => {
    setError(null); setDone(false);
    try { await post({ tenantId, expenseId, revisionNo, items }).unwrap(); setChoice({}); setComment({}); setDone(true); } catch (e) { setError(asApiError(e)); }
  };

  return (
    <Paper component="section" aria-labelledby="feedback-title" sx={{ p: 2, mb: 2 }}>
      <Typography id="feedback-title" variant="h6" component="h2">Reviewer feedback</Typography>
      <Typography variant="body2" color="text.secondary" sx={{ mb: 1 }}>
        Rate whether each signal was useful. This is independent of your decision and is not a fraud label. Feedback cannot be changed once recorded.
      </Typography>
      {!canAct && <Alert severity="info">You cannot give feedback on your own expense.</Alert>}
      <Stack spacing={2}>
        {SIGNALS.map(({ signal, label }) => {
          const rec = recorded.get(signal);
          const disabledMl = signal === 'ML' && !mlScored;
          return (
            <FormControl key={signal} component="fieldset" disabled={!canAct || !!rec || disabledMl}>
              <FormLabel component="legend">{label}</FormLabel>
              {rec ? (
                <Typography variant="body2">Recorded: {humanize(rec.usefulness)}{rec.comment ? ` - ${rec.comment}` : ''}{rec.modelVersion ? ` (model ${rec.modelVersion})` : ''}</Typography>
              ) : disabledMl ? (
                <Typography variant="body2">No ML score to rate (unavailable assessments cannot be rated).</Typography>
              ) : (
                <>
                  <RadioGroup row value={choice[signal] ?? ''} onChange={(e) => setChoice((c) => ({ ...c, [signal]: e.target.value as Usefulness }))}>
                    <FormControlLabel value="USEFUL" control={<Radio />} label="Useful" />
                    <FormControlLabel value="NOT_USEFUL" control={<Radio />} label="Not useful" />
                    <FormControlLabel value="INCONCLUSIVE" control={<Radio />} label="Inconclusive" />
                  </RadioGroup>
                  {choice[signal] && <TextField size="small" label={`Note on ${label} (optional)`} value={comment[signal] ?? ''} onChange={(e) => setComment((c) => ({ ...c, [signal]: e.target.value }))} slotProps={{ htmlInput: { maxLength: 500 } }} />}
                  {signal === 'ML' && mlModelVersion && <Typography variant="caption">Recorded against ML model {mlModelVersion}</Typography>}
                </>
              )}
            </FormControl>
          );
        })}
      </Stack>
      {error && <Alert severity="error" role="alert" sx={{ mt: 1 }}>{messageFor(error)}</Alert>}
      <Stack aria-live="polite" role="status">{done && <Typography variant="body2" sx={{ mt: 1 }}>Feedback recorded.</Typography>}</Stack>
      <Button sx={{ mt: 2 }} variant="outlined" disabled={!canAct || items.length === 0 || isLoading} onClick={submit}>Record feedback</Button>
    </Paper>
  );
}
