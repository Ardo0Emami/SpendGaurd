import { useState, type ReactNode } from 'react';
import { Alert, AlertTitle, Box, Button, Collapse, Skeleton, Stack, Typography } from '@mui/material';
import ErrorOutlineIcon from '@mui/icons-material/ErrorOutline';
import RemoveCircleOutlineIcon from '@mui/icons-material/RemoveCircleOutline';
import InboxOutlinedIcon from '@mui/icons-material/InboxOutlined';
import type { ApiError } from '@/shared/api/types';
import { asApiError, messageFor } from '@/shared/api/problems';

export const visuallyHidden = {
  position: 'absolute', width: 1, height: 1, p: 0, m: -1, overflow: 'hidden', clip: 'rect(0 0 0 0)', whiteSpace: 'nowrap', border: 0,
} as const;

export function LoadingState({ label = 'Loading', rows = 3 }: { label?: string; rows?: number }) {
  return (
    <Box role="status" aria-busy="true">
      <Typography component="span" sx={visuallyHidden}>{label}…</Typography>
      {Array.from({ length: rows }, (_, i) => (
        <Skeleton key={i} variant="rounded" height={28} sx={{ mb: 1, '@media (prefers-reduced-motion: reduce)': { animation: 'none' } }} />
      ))}
    </Box>
  );
}

export function EmptyState({ title, hint, action }: { title: string; hint?: string; action?: ReactNode }) {
  return (
    <Stack alignItems="center" spacing={1} sx={{ py: 4, textAlign: 'center' }}>
      <InboxOutlinedIcon aria-hidden color="disabled" fontSize="large" />
      <Typography variant="subtitle1" component="p">{title}</Typography>
      {hint && <Typography variant="body2" color="text.secondary">{hint}</Typography>}
      {action}
    </Stack>
  );
}

export function ErrorState({ error, onRetry, title }: { error: unknown; onRetry?: () => void; title?: string }) {
  const e: ApiError = asApiError(error);
  const [open, setOpen] = useState(false);
  return (
    <Alert
      severity="error"
      icon={<ErrorOutlineIcon aria-hidden />}
      role="alert"
      action={onRetry && <Button color="inherit" size="small" onClick={onRetry}>Retry</Button>}
    >
      <AlertTitle>{title ?? 'Something went wrong'}</AlertTitle>
      {messageFor(e)}
      <Box>
        <Button size="small" color="inherit" onClick={() => setOpen((o) => !o)} aria-expanded={open} sx={{ px: 0, textTransform: 'none' }}>
          Details
        </Button>
        <Collapse in={open}>
          <Typography variant="caption" component="div">Code: {e.code}</Typography>
          {e.correlationId && <Typography variant="caption" component="div">Correlation id: {e.correlationId}</Typography>}
        </Collapse>
      </Box>
    </Alert>
  );
}

/** Optional dependency is not available: dash-circle icon and text, never a zero. */
export function UnavailableState({ title, children }: { title: string; children?: ReactNode }) {
  return (
    <Stack direction="row" spacing={1} alignItems="flex-start">
      <RemoveCircleOutlineIcon aria-hidden color="disabled" />
      <Box>
        <Typography variant="subtitle2" component="p">{title}</Typography>
        {children && <Typography variant="body2" color="text.secondary" component="div">{children}</Typography>}
      </Box>
    </Stack>
  );
}
