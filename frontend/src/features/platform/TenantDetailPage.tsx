import { useState } from 'react';
import { useParams } from 'react-router-dom';
import { Button, Paper, Stack, TextField, Typography } from '@mui/material';
import { PageHeader } from '@/shared/ui/PageHeader';
import { ErrorState, LoadingState } from '@/shared/ui/states';
import { EntityStatusChip } from '@/shared/ui/StatusChip';
import { FormDialog } from '@/shared/ui/FormDialog';
import { asApiError } from '@/shared/api/problems';
import type { ApiError } from '@/shared/api/types';
import { formatTimestamp } from '@/shared/lib/dates';
import { useGetTenantQuery, useRenameTenantMutation } from './api';
import { LifecycleDialog } from './TenantsPage';

/** Lifecycle metadata only; platform administrators never see financial data. */
export default function TenantDetailPage() {
  const { tenantId = '' } = useParams();
  const { data: t, isLoading, error, refetch } = useGetTenantQuery(tenantId);
  const [rename, r] = useRenameTenantMutation();
  const [editing, setEditing] = useState(false);
  const [name, setName] = useState('');
  const [err, setErr] = useState<ApiError | null>(null);
  const [life, setLife] = useState<'suspend' | 'activate' | null>(null);
  if (isLoading) return <LoadingState label="Loading tenant" />;
  if (error || !t) return <ErrorState error={error} onRetry={refetch} />;
  return (
    <>
      <PageHeader title={t.displayName} crumbs={[{ label: 'Tenants', to: '/platform/tenants' }, { label: t.slug }]}
        actions={<>
          <Button onClick={() => { setName(t.displayName); setErr(null); setEditing(true); }}>Rename</Button>
          {t.status === 'ACTIVE'
            ? <Button color="warning" onClick={() => setLife('suspend')}>Suspend</Button>
            : <Button onClick={() => setLife('activate')}>Reactivate</Button>}
        </>}
      />
      <Paper sx={{ p: 2 }}>
        <Stack component="dl" spacing={1} sx={{ m: 0 }}>
          {[
            ['Status', <EntityStatusChip key="s" status={t.status} />], ['Slug', t.slug], ['Default currency', t.defaultCurrency], ['Time zone', t.timeZone],
            ['Created', formatTimestamp(t.createdAt)], ['Suspended', t.suspendedAt ? formatTimestamp(t.suspendedAt) : 'Not suspended'],
          ].map(([k, v]) => (
            <div key={String(k)}><Typography component="dt" variant="caption" color="text.secondary">{k}</Typography><Typography component="dd" sx={{ m: 0 }}>{v}</Typography></div>
          ))}
        </Stack>
      </Paper>
      <FormDialog
        open={editing}
        title="Rename tenant"
        submitLabel="Save"
        onClose={() => setEditing(false)}
        busy={r.isLoading}
        error={err}
        onSubmit={async (e) => {
          e.preventDefault();
          try { await rename({ id: t.id, displayName: name.trim(), expectedVersion: t.version }).unwrap(); setEditing(false); } catch (x) { setErr(asApiError(x)); }
        }}
      >
        <TextField id="field-displayName" label="Display name" required value={name} onChange={(e) => setName(e.target.value)} />
      </FormDialog>
      {life && <LifecycleDialog tenant={t} kind={life} onClose={() => setLife(null)} />}
    </>
  );
}
