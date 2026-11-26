import { useState } from 'react';
import { Link as RouterLink } from 'react-router-dom';
import { useForm } from 'react-hook-form';
import { zodResolver } from '@hookform/resolvers/zod';
import { z } from 'zod';
import { Button, Link, Paper, Table, TableBody, TableCell, TableContainer, TableHead, TableRow, TextField } from '@mui/material';
import { PageHeader } from '@/shared/ui/PageHeader';
import { EmptyState, ErrorState, LoadingState } from '@/shared/ui/states';
import { Pager } from '@/shared/ui/Pager';
import { FormDialog } from '@/shared/ui/FormDialog';
import { asApiError } from '@/shared/api/problems';
import type { ApiError } from '@/shared/api/types';
import { useTenant, useHasRole } from '@/entities/tenant/context';
import { useCreatePolicyMutation, useListPoliciesQuery } from '@/features/admin/api';

const schema = z.object({ name: z.string().trim().min(1, 'Enter a name').max(200), description: z.string().max(2000).optional() });

export default function PoliciesPage() {
  const { tenantId } = useTenant();
  const canManage = useHasRole('TENANT_ADMIN');
  const [page, setPage] = useState(0);
  const [size, setSize] = useState(20);
  const { data, isLoading, error, refetch } = useListPoliciesQuery({ tenantId, page, size });
  const [create, c] = useCreatePolicyMutation();
  const [open, setOpen] = useState(false);
  const [err, setErr] = useState<ApiError | null>(null);
  const { register, handleSubmit, reset, setError: setField, formState: { errors } } = useForm<z.infer<typeof schema>>({ resolver: zodResolver(schema) });
  const onSubmit = handleSubmit(async (v) => {
    setErr(null);
    try { await create({ tenantId, ...v, description: v.description || undefined }).unwrap(); setOpen(false); reset(); } catch (e) {
      const x = asApiError(e);
      setErr(x);
      if (x.code === 'DUPLICATE_RESOURCE') setField('name', { type: 'server', message: 'A policy with this name already exists' }, { shouldFocus: true });
    }
  });
  return (
    <>
      <PageHeader title="Policies" actions={canManage ? <Button variant="contained" onClick={() => { setErr(null); setOpen(true); }}>Create policy</Button> : undefined} />
      {!canManage && <p>Read-only view of published policy versions.</p>}
      {isLoading && <LoadingState label="Loading policies" />}
      {error && <ErrorState error={error} onRetry={refetch} />}
      {data && (data.items.length === 0 ? (
        <EmptyState title="No policies yet" hint={canManage ? 'Create a policy, add a draft with rules and publish it.' : undefined} />
      ) : (
        <Paper>
          <TableContainer>
            <Table size="small" aria-label="Policies">
              <TableHead><TableRow><TableCell scope="col">Name</TableCell><TableCell scope="col">Description</TableCell></TableRow></TableHead>
              <TableBody>
                {data.items.map((p) => (
                  <TableRow key={p.id} hover>
                    <TableCell><Link component={RouterLink} to={p.id}>{p.name}</Link></TableCell>
                    <TableCell>{p.description ?? ''}</TableCell>
                  </TableRow>
                ))}
              </TableBody>
            </Table>
          </TableContainer>
          <Pager page={data.page} size={data.size} total={data.totalItems} onPage={setPage} onSize={(s) => { setSize(s); setPage(0); }} />
        </Paper>
      ))}
      <FormDialog open={open} title="Create policy" submitLabel="Create" onClose={() => setOpen(false)} onSubmit={onSubmit} busy={c.isLoading} error={err}>
        <TextField id="field-name" label="Name" required {...register('name')} error={!!errors.name} helperText={errors.name?.message} />
        <TextField id="field-description" label="Description" multiline minRows={2} {...register('description')} error={!!errors.description} helperText={errors.description?.message} />
      </FormDialog>
    </>
  );
}
