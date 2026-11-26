import { useState } from 'react';
import { useForm } from 'react-hook-form';
import { zodResolver } from '@hookform/resolvers/zod';
import { z } from 'zod';
import { Button, Paper, Table, TableBody, TableCell, TableContainer, TableHead, TableRow, TextField } from '@mui/material';
import { PageHeader } from '@/shared/ui/PageHeader';
import { EmptyState, ErrorState, LoadingState } from '@/shared/ui/states';
import { FormDialog } from '@/shared/ui/FormDialog';
import { ConfirmDialog } from '@/shared/ui/ConfirmDialog';
import { TokenPanel } from '@/shared/ui/TokenPanel';
import { asApiError } from '@/shared/api/problems';
import type { ApiError, PlatformAdmin } from '@/shared/api/types';
import {
  useCreatePlatformAdminMutation, useDeletePlatformAdminMutation, useListPlatformAdminsQuery, useResetCredentialsMutation,
} from './api';

const schema = z.object({ email: z.string().trim().email('Enter a valid email address'), displayName: z.string().trim().min(1, 'Enter a name') });

export default function PlatformAdminsPage() {
  const { data, isLoading, error, refetch } = useListPlatformAdminsQuery();
  const [create, c] = useCreatePlatformAdminMutation();
  const [remove, d] = useDeletePlatformAdminMutation();
  const [reset, rs] = useResetCredentialsMutation();
  const [open, setOpen] = useState(false);
  const [err, setErr] = useState<ApiError | null>(null);
  const [token, setToken] = useState<{ token: string; expiresAt?: string } | null>(null);
  const [target, setTarget] = useState<{ a: PlatformAdmin; kind: 'delete' | 'reset' } | null>(null);
  const { register, handleSubmit, reset: resetForm, formState: { errors } } = useForm<z.infer<typeof schema>>({ resolver: zodResolver(schema) });

  const onSubmit = handleSubmit(async (v) => {
    setErr(null);
    try {
      const res = await create(v).unwrap();
      setToken(res.credentialSetup);
      setOpen(false);
      resetForm();
    } catch (e) { setErr(asApiError(e)); }
  });

  return (
    <>
      <PageHeader title="Platform administrators" actions={<Button variant="contained" onClick={() => { setErr(null); setOpen(true); }}>Add administrator</Button>} />
      {token && <TokenPanel token={token.token} expiresAt={token.expiresAt} kind="credential" linkPath="/credential-reset" />}
      {isLoading && <LoadingState label="Loading administrators" />}
      {error && <ErrorState error={error} onRetry={refetch} />}
      {data && (data.length === 0 ? <EmptyState title="No platform administrators" /> : (
        <Paper sx={{ mt: 2 }}>
          <TableContainer>
            <Table size="small" aria-label="Platform administrators">
              <TableHead><TableRow>{['Name', 'Email', 'Actions'].map((h) => <TableCell key={h} scope="col">{h}</TableCell>)}</TableRow></TableHead>
              <TableBody>
                {data.map((a) => (
                  <TableRow key={a.userId}>
                    <TableCell>{a.displayName}</TableCell><TableCell>{a.email}</TableCell>
                    <TableCell>
                      <Button size="small" onClick={() => setTarget({ a, kind: 'reset' })}>Reset credentials</Button>
                      <Button size="small" color="error" onClick={() => setTarget({ a, kind: 'delete' })}>Remove</Button>
                    </TableCell>
                  </TableRow>
                ))}
              </TableBody>
            </Table>
          </TableContainer>
        </Paper>
      ))}
      <FormDialog open={open} title="Add platform administrator" submitLabel="Add" onClose={() => setOpen(false)} onSubmit={onSubmit} busy={c.isLoading} error={err}>
        <TextField id="field-email" label="Email" type="email" required {...register('email')} error={!!errors.email} helperText={errors.email?.message} />
        <TextField id="field-displayName" label="Name" required {...register('displayName')} error={!!errors.displayName} helperText={errors.displayName?.message} />
      </FormDialog>
      {target && (
        <ConfirmDialog
          open
          title={target.kind === 'delete' ? `Remove ${target.a.displayName}?` : `Reset credentials for ${target.a.displayName}?`}
          confirmLabel={target.kind === 'delete' ? 'Remove' : 'Reset credentials'}
          destructive
          busy={d.isLoading || rs.isLoading}
          error={d.error ?? rs.error}
          onClose={() => setTarget(null)}
          onConfirm={async () => {
            try {
              if (target.kind === 'delete') await remove(target.a.userId).unwrap();
              else setToken(await reset(target.a.userId).unwrap());
              setTarget(null);
            } catch { /* shown in dialog */ }
          }}
        >
          {target.kind === 'delete'
            ? 'This person loses platform administration access.'
            : 'All sessions and outstanding tokens of this user are invalidated. A one-time token is shown once.'}
        </ConfirmDialog>
      )}
    </>
  );
}
