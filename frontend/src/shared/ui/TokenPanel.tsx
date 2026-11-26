import { useState } from 'react';
import { Alert, Button, Stack, TextField, Typography } from '@mui/material';
import { formatTimestamp } from '@/shared/lib/dates';

/** One-time secret shown once; never persisted (no Redux persistence, no localStorage, no URL sent to the server). */
export function TokenPanel({ token, expiresAt, kind, linkPath }: { token: string; expiresAt?: string; kind: 'invitation' | 'credential'; linkPath?: string }) {
  const [copied, setCopied] = useState(false);
  const value = linkPath ? `${location.origin}${linkPath}#token=${token}` : token;
  const copy = async () => {
    try { await navigator.clipboard.writeText(value); setCopied(true); } catch { setCopied(false); }
  };
  return (
    <Alert severity="warning">
      <Typography variant="subtitle2" component="p">
        {kind === 'invitation'
          ? 'Hand this token to the invited person yourself. It is valid for 72 hours and cannot be shown again.'
          : 'Hand this one-time token to the user yourself. It cannot be shown again.'}
      </Typography>
      <Stack direction={{ xs: 'column', sm: 'row' }} spacing={1} sx={{ mt: 1 }}>
        <TextField
          label={linkPath ? 'Invitation link (token in the fragment)' : 'One-time token'}
          value={value}
          size="small"
          fullWidth
          slotProps={{ input: { readOnly: true } }}
        />
        <Button onClick={copy} variant="outlined">Copy</Button>
      </Stack>
      {expiresAt && <Typography variant="caption" component="p">Expires {formatTimestamp(expiresAt)}</Typography>}
      <span aria-live="polite">{copied ? 'Copied to clipboard' : ''}</span>
    </Alert>
  );
}
