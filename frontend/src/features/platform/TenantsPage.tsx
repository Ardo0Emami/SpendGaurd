import { useState } from 'react';
import { Link as RouterLink } from 'react-router-dom';
import { useForm } from 'react-hook-form';
import { zodResolver } from '@hookform/resolvers/zod';
import { z } from 'zod';
import { Button, Link, MenuItem, Paper, Stack, Table, TableBody, TableCell, TableContainer, TableHead, TableRow, TextField } from '@mui/material';
import { PageHeader } from '@/shared/ui/PageHeader';
import { EmptyState, ErrorState, LoadingState } from '@/shared/ui/states';
import { EntityStatusChip } from '@/shared/ui/StatusChip';
import { Pager } from '@/shared/ui/Pager';
import { FormDialog } from '@/shared/ui/FormDialog';
import { applyFieldErrors } from '@/shared/ui/FormErrors';
import { TokenPanel } from '@/shared/ui/TokenPanel';
import { ConfirmDialog } from '@/shared/ui/ConfirmDialog';
import { asApiError } from '@/shared/api/problems';
import type { ApiError, TenantCreated, TenantSummary } from '@/shared/api/types';
import { SUPPORTED_CURRENCIES } from '@/shared/lib/money';
import { useActivateTenantMutation, useCreateTenantMutation, useListTenantsQuery, useSuspendTenantMutation } from './api';

const zones = (): string[] => {
  try { return (Intl as unknown as { supportedValuesOf: (k: string) => string[] }).supportedValuesOf('timeZone'); } catch { return ['UTC', 'America/Toronto']; }
};

const schema = z.object({
  slug: z.string().trim().min(2, 'Use at least 2 characters').max(63).regex(/^[a-z0-9]+(-[a-z0-9]+)*$/, 'Lower-case letters, digits and single hyphens only'),
  displayName: z.string().trim().min(1, 'Enter a name').max(200),
  defaultCurrency: z.string().min(1, 'Choose a currency'),
  timeZone: z.string().min(1, 'Choose a time zone'),
  adminEmail: z.string().trim().email('Enter a valid email address'),
  adminName: z.string().trim().min(1, 'Enter a name').max(200),
});
type Values = z.infer<typeof schema>;

export function CreateTenantDialog({ open, onClose }: { open: boolean; onClose: () => void }) {
  const [create, { isLoading }] = useCreateTenantMutation();
  const [error, setError] = useState<ApiError | null>(null);
  const [created, setCreated] = useState<TenantCreated | null>(null);
  const { register, handleSubmit, setError: setField, reset, formState: { errors } } = useForm<Values>({
    resolver: zodResolver(schema),
    defaultValues: { defaultCurrency: 'CAD', timeZone: 'America/Toronto' },
  });
  const close = () => { setCreated(null); setError(null); reset(); onClose(); };
  const onSubmit = handleSubmit(async (v) => {
    setError(null);
    try {
      setCreated(await create({
        slug: v.slug, displayName: v.displayName, defaultCurrency: v.defaultCurrency, timeZone: v.timeZone,
        initialAdmin: { email: v.adminEmail, displayName: v.adminName },
      }).unwrap());
    } catch (e) {
      const err = asApiError(e);
      setError(err);
      if (err.code === 'DUPLICATE_RESOURCE') setField('slug', { type: 'server', message: 'This slug is already taken' }, { shouldFocus: true });
      applyFieldErrors(setField, err, ['slug', 'displayName']);
    }
  });
  if (created) {
    return (
      <FormDialog open={open} title="Tenant created" submitLabel="Done" onClose={close} onSubmit={(e) => { e.preventDefault(); close(); }}>
        <p>Tenant <strong>{created.displayName}</strong> was created. Its first administrator has an invitation.</p>
        <TokenPanel token={created.initialAdmin.invitation.token} expiresAt={created.initialAdmin.invitation.expiresAt} kind="invitation" linkPath="/invitations/accept" />
      </FormDialog>
    );
  }
  return (
    <FormDialog open={open} title="Create tenant" submitLabel="Create tenant" onClose={close} onSubmit={onSubmit} busy={isLoading} error={error}>
      <TextField id="field-slug" label="Slug" required {...register('slug')} error={!!errors.slug} helperText={errors.slug?.message ?? 'Permanent. Lower-case letters, digits and hyphens.'} />
      <TextField id="field-displayName" label="Display name" required {...register('displayName')} error={!!errors.displayName} helperText={errors.displayName?.message} />
      <TextField id="field-defaultCurrency" select label="Default currency" required slotProps={{ select: { native: true } }} {...register('defaultCurrency')} helperText="Permanent.">
        {SUPPORTED_CURRENCIES.map((c) => <option key={c} value={c}>{c}</option>)}
      </TextField>
      <TextField id="field-timeZone" select label="Time zone" required slotProps={{ select: { native: true } }} {...register('timeZone')} helperText="Permanent. Used to interpret effective dates.">
        {zones().map((z) => <option key={z} value={z}>{z}</option>)}
      </TextField>
      <TextField id="field-adminEmail" label="First administrator email" type="email" required {...register('adminEmail')} error={!!errors.adminEmail} helperText={errors.adminEmail?.message} />
      <TextField id="field-adminName" label="First administrator name" required {...register('adminName')} error={!!errors.adminName} helperText={errors.adminName?.message} />
    </FormDialog>
  );
}

export function LifecycleDialog({ tenant, kind, onClose }: { tenant: TenantSummary; kind: 'suspend' | 'activate'; onClose: () => void }) {
  const [suspend, s] = useSuspendTenantMutation();
  const [activate, a] = useActivateTenantMutation();
  const [reason, setReason] = useState('');
  const busy = s.isLoading || a.isLoading;
  const run = async () => {
    try {
      if (kind === 'suspend') await suspend({ id: tenant.id, reason: reason.trim(), expectedVersion: tenant.version }).unwrap();
      else await activate({ id: tenant.id, expectedVersion: tenant.version }).unwrap();
      onClose();
    } catch { /* shown by the dialog */ }
  };
  return (
    <ConfirmDialog
      open
      title={kind === 'suspend' ? `Suspend ${tenant.displayName}?` : `Reactivate ${tenant.displayName}?`}
      confirmLabel={kind === 'suspend' ? 'Suspend tenant' : 'Reactivate tenant'}
      destructive={kind === 'suspend'}
      onClose={onClose}
      onConfirm={run}
      busy={busy}
      error={s.error ?? a.error}
      confirmDisabled={kind === 'suspend' && !reason.trim()}
    >
      <p>
        {kind === 'suspend'
          ? 'All users of this tenant lose access immediately. Data is retained.'
          : 'Users of this tenant regain access with their previous roles.'}
      </p>
      {kind === 'suspend' && <TextField label="Reason" required fullWidth value={reason} onChange={(e) => setReason(e.target.value)} />}
    </ConfirmDialog>
  );
}

export default function TenantsPage() {
  const [status, setStatus] = useState('');
  const [q, setQ] = useState('');
  const [page, setPage] = useState(0);
  const [size, setSize] = useState(20);
  const [open, setOpen] = useState(false);
  const [life, setLife] = useState<{ t: TenantSummary; kind: 'suspend' | 'activate' } | null>(null);
  const { data, isLoading, error, refetch } = useListTenantsQuery({ status: status || undefined, q: q || undefined, page, size });
  return (
    <>
      <PageHeader title="Tenants" actions={<Button variant="contained" onClick={() => setOpen(true)}>Create tenant</Button>} />
      <Stack direction={{ xs: 'column', sm: 'row' }} spacing={2} sx={{ mb: 2 }} component="form" role="search" aria-label="Filter tenants" onSubmit={(e) => e.preventDefault()}>
        <TextField select label="Status" size="small" value={status} onChange={(e) => { setStatus(e.target.value); setPage(0); }} sx={{ minWidth: 160 }}>
          <MenuItem value="">All</MenuItem><MenuItem value="ACTIVE">Active</MenuItem><MenuItem value="SUSPENDED">Suspended</MenuItem>
        </TextField>
        <TextField label="Search" size="small" value={q} onChange={(e) => { setQ(e.target.value); setPage(0); }} />
      </Stack>
      {isLoading && <LoadingState label="Loading tenants" />}
      {error && <ErrorState error={error} onRetry={refetch} />}
      {data && (data.items.length === 0 ? (
        <EmptyState title="No tenants match" hint="Create the first tenant to get started." />
      ) : (
        <Paper>
          <TableContainer>
            <Table size="small" aria-label="Tenants">
              <TableHead>
                <TableRow>{['Slug', 'Name', 'Status', 'Currency', 'Time zone', 'Actions'].map((h) => <TableCell key={h} scope="col">{h}</TableCell>)}</TableRow>
              </TableHead>
              <TableBody>
                {data.items.map((t) => (
                  <TableRow key={t.id} hover>
                    <TableCell>{t.slug}</TableCell>
                    <TableCell><Link component={RouterLink} to={`/platform/tenants/${t.id}`}>{t.displayName}</Link></TableCell>
                    <TableCell><EntityStatusChip status={t.status} /></TableCell>
                    <TableCell>{t.defaultCurrency}</TableCell>
                    <TableCell>{t.timeZone}</TableCell>
                    <TableCell>
                      {t.status === 'ACTIVE'
                        ? <Button size="small" onClick={() => setLife({ t, kind: 'suspend' })}>Suspend</Button>
                        : <Button size="small" onClick={() => setLife({ t, kind: 'activate' })}>Reactivate</Button>}
                    </TableCell>
                  </TableRow>
                ))}
              </TableBody>
            </Table>
          </TableContainer>
          <Pager page={data.page} size={data.size} total={data.totalItems} onPage={setPage} onSize={(s) => { setSize(s); setPage(0); }} />
        </Paper>
      ))}
      <CreateTenantDialog open={open} onClose={() => setOpen(false)} />
      {life && <LifecycleDialog tenant={life.t} kind={life.kind} onClose={() => setLife(null)} />}
    </>
  );
}
