import { useState } from 'react';
import { useForm } from 'react-hook-form';
import { zodResolver } from '@hookform/resolvers/zod';
import { z } from 'zod';
import { Button, Checkbox, FormControlLabel, Paper, Table, TableBody, TableCell, TableContainer, TableHead, TableRow, TextField } from '@mui/material';
import { PageHeader } from '@/shared/ui/PageHeader';
import { EmptyState, ErrorState, LoadingState } from '@/shared/ui/states';
import { FormDialog } from '@/shared/ui/FormDialog';
import { applyFieldErrors } from '@/shared/ui/FormErrors';
import { StatusChip } from '@/shared/ui/StatusChip';
import CheckCircleIcon from '@mui/icons-material/CheckCircle';
import BlockIcon from '@mui/icons-material/Block';
import { asApiError } from '@/shared/api/problems';
import type { ApiError, Category } from '@/shared/api/types';
import { useTenant } from '@/entities/tenant/context';
import { useCreateCategoryMutation, useListCategoriesQuery, useUpdateCategoryMutation } from './api';

const schema = z.object({
  code: z.string().regex(/^[A-Z][A-Z0-9_]{1,39}$/, 'Start with a capital letter; capitals, digits and underscores; 2 to 40 characters'),
  displayName: z.string().trim().min(1, 'Enter a name').max(200),
});

export default function CategoriesPage() {
  const { tenantId } = useTenant();
  const { data, isLoading, error, refetch } = useListCategoriesQuery({ tenantId });
  const [create, c] = useCreateCategoryMutation();
  const [update, u] = useUpdateCategoryMutation();
  const [open, setOpen] = useState(false);
  const [edit, setEdit] = useState<Category | null>(null);
  const [name, setName] = useState('');
  const [active, setActive] = useState(true);
  const [err, setErr] = useState<ApiError | null>(null);
  const { register, handleSubmit, reset, setError: setField, formState: { errors } } = useForm<z.infer<typeof schema>>({ resolver: zodResolver(schema) });

  const onCreate = handleSubmit(async (v) => {
    setErr(null);
    try { await create({ tenantId, ...v }).unwrap(); setOpen(false); reset(); } catch (e) {
      const x = asApiError(e);
      setErr(x);
      if (x.code === 'DUPLICATE_RESOURCE') setField('code', { type: 'server', message: 'This code already exists' }, { shouldFocus: true });
      applyFieldErrors(setField, x, ['code', 'displayName']);
    }
  });

  return (
    <>
      <PageHeader title="Expense categories" actions={<Button variant="contained" onClick={() => { setErr(null); setOpen(true); }}>Add category</Button>} />
      {isLoading && <LoadingState label="Loading categories" />}
      {error && <ErrorState error={error} onRetry={refetch} />}
      {data && (data.length === 0 ? <EmptyState title="No categories yet" hint="Employees need categories to file expenses." /> : (
        <Paper>
          <TableContainer>
            <Table size="small" aria-label="Categories">
              <TableHead><TableRow>{['Code', 'Name', 'Status', 'Actions'].map((h) => <TableCell key={h} scope="col">{h}</TableCell>)}</TableRow></TableHead>
              <TableBody>
                {data.map((cat) => (
                  <TableRow key={cat.id}>
                    <TableCell><code>{cat.code}</code></TableCell><TableCell>{cat.displayName}</TableCell>
                    <TableCell>{cat.active ? <StatusChip label="Active" icon={<CheckCircleIcon />} color="success" /> : <StatusChip label="Inactive" icon={<BlockIcon />} />}</TableCell>
                    <TableCell><Button size="small" onClick={() => { setErr(null); setEdit(cat); setName(cat.displayName); setActive(cat.active); }}>Edit</Button></TableCell>
                  </TableRow>
                ))}
              </TableBody>
            </Table>
          </TableContainer>
        </Paper>
      ))}
      <FormDialog open={open} title="Add category" submitLabel="Add" onClose={() => setOpen(false)} onSubmit={onCreate} busy={c.isLoading} error={err}>
        <TextField id="field-code" label="Code" required {...register('code')} error={!!errors.code} helperText={errors.code?.message ?? 'For example HOTEL. Cannot be changed later.'} />
        <TextField id="field-displayName" label="Name" required {...register('displayName')} error={!!errors.displayName} helperText={errors.displayName?.message} />
      </FormDialog>
      <FormDialog
        open={!!edit}
        title={`Edit ${edit?.code ?? ''}`}
        submitLabel="Save"
        onClose={() => setEdit(null)}
        busy={u.isLoading}
        error={err}
        onSubmit={async (e) => {
          e.preventDefault();
          if (!edit) return;
          try { await update({ tenantId, id: edit.id, displayName: name.trim(), active, expectedVersion: edit.version }).unwrap(); setEdit(null); } catch (x) { setErr(asApiError(x)); }
        }}
      >
        <TextField id="field-displayName" label="Name" required value={name} onChange={(e) => setName(e.target.value)} />
        <FormControlLabel control={<Checkbox checked={active} onChange={(e) => setActive(e.target.checked)} />} label="Active (selectable for new expenses)" />
      </FormDialog>
    </>
  );
}
