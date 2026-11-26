import type { FormEventHandler, ReactNode } from 'react';
import { Button, CircularProgress, Dialog, DialogActions, DialogContent, DialogTitle, Stack } from '@mui/material';
import type { ApiError } from '@/shared/api/types';
import { FormErrorSummary } from './FormErrors';

/** Modal form: focus is trapped and restored by MUI; the error summary takes focus on failure. */
export function FormDialog({ open, title, submitLabel, onClose, onSubmit, busy, error, children, labels, maxWidth = 'sm' }: {
  open: boolean; title: string; submitLabel: string; onClose: () => void; onSubmit: FormEventHandler<HTMLFormElement>; busy?: boolean;
  error?: ApiError | null; children: ReactNode; labels?: Record<string, string>; maxWidth?: 'xs' | 'sm' | 'md' | 'lg';
}) {
  return (
    <Dialog
      open={open}
      onClose={busy ? undefined : onClose}
      fullWidth
      maxWidth={maxWidth}
      aria-labelledby="form-dialog-title"
      slotProps={{ paper: { component: 'form', onSubmit, noValidate: true } as object }}
    >
      <DialogTitle id="form-dialog-title">{title}</DialogTitle>
      <DialogContent>
        <FormErrorSummary error={error} labels={labels} />
        <Stack spacing={2} sx={{ pt: 1 }}>{children}</Stack>
      </DialogContent>
      <DialogActions>
        <Button onClick={onClose} disabled={busy}>Cancel</Button>
        <Button type="submit" variant="contained" disabled={busy} startIcon={busy ? <CircularProgress size={16} aria-hidden /> : undefined}>
          {submitLabel}
        </Button>
      </DialogActions>
    </Dialog>
  );
}
