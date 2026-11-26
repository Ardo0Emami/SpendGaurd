import { useState } from 'react';
import { useForm } from 'react-hook-form';
import { zodResolver } from '@hookform/resolvers/zod';
import { z } from 'zod';
import {
  Button, Checkbox, FormControl, FormControlLabel, FormGroup, FormHelperText, FormLabel, MenuItem, Paper, Stack, Table, TableBody, TableCell,
  TableContainer, TableHead, TableRow, TextField, Typography,
} from '@mui/material';
import { PageHeader } from '@/shared/ui/PageHeader';
import { EmptyState, ErrorState, LoadingState } from '@/shared/ui/states';
import { EntityStatusChip } from '@/shared/ui/StatusChip';
import { Pager } from '@/shared/ui/Pager';
import { FormDialog } from '@/shared/ui/FormDialog';
import { ConfirmDialog } from '@/shared/ui/ConfirmDialog';
import { TokenPanel } from '@/shared/ui/TokenPanel';
import { applyFieldErrors } from '@/shared/ui/FormErrors';
import { asApiError } from '@/shared/api/problems';
import type { ApiError, Invitation, MemberRow } from '@/shared/api/types';
import { useTenant } from '@/entities/tenant/context';
import { humanize } from '@/shared/lib/text';
import {
  useActivateMemberMutation, useDeactivateMemberMutation, useInviteMutation, useListEmployeeRolesQuery, useListMembersQuery, useListOrgUnitsQuery,
  usePatchMemberMutation, useReissueInvitationMutation, useRevokeInvitationMutation, useSetRolesMutation,
} from './api';

const ROLES = ['TENANT_ADMIN', 'EMPLOYEE', 'REVIEWER', 'AUDITOR'] as const;
const inviteSchema = z.object({
  email: z.string().trim().email('Enter a valid email address'),
  displayName: z.string().trim().min(1, 'Enter a name').max(200),
  employeeRole: z.string().min(1, 'Choose a grade'),
  orgUnitId: z.string().optional(),
});

function RoleCheckboxGroup({ value, onChange, error }: { value: string[]; onChange: (v: string[]) => void; error?: string }) {
  return (
    <FormControl component="fieldset" error={!!error}>
      <FormLabel component="legend">Roles (required)</FormLabel>
      <FormGroup>
        {ROLES.map((r) => (
          <FormControlLabel
            key={r}
            label={humanize(r)}
            control={<Checkbox checked={value.includes(r)} onChange={(e) => onChange(e.target.checked ? [...value, r] : value.filter((x) => x !== r))} />}
          />
        ))}
      </FormGroup>
      {error && <FormHelperText>{error}</FormHelperText>}
    </FormControl>
  );
}

type Dlg =
  | { kind: 'invite' } | { kind: 'roles' | 'edit' | 'deactivate' | 'activate' | 'reissue' | 'revoke'; m: MemberRow } | null;

export default function MembersPage() {
  const { tenantId } = useTenant();
  const [status, setStatus] = useState('');
  const [q, setQ] = useState('');
  const [page, setPage] = useState(0);
  const [size, setSize] = useState(20);
  const { data, isLoading, error, refetch } = useListMembersQuery({ tenantId, status: status ? [status] : undefined, q: q || undefined, page, size });
  const orgUnits = useListOrgUnitsQuery(tenantId);
  const grades = useListEmployeeRolesQuery(tenantId);
  const [dlg, setDlg] = useState<Dlg>(null);
  const [err, setErr] = useState<ApiError | null>(null);
  const [token, setToken] = useState<Invitation | null>(null);
  const [roles, setRoles] = useState<string[]>([]);
  const [rolesError, setRolesError] = useState('');
  const [reason, setReason] = useState('');
  const [grade, setGrade] = useState('');
  const [unit, setUnit] = useState('');

  const [invite, inv] = useInviteMutation();
  const [reissue, rei] = useReissueInvitationMutation();
  const [revoke, rev] = useRevokeInvitationMutation();
  const [setRolesM, sr] = useSetRolesMutation();
  const [deactivate, dea] = useDeactivateMemberMutation();
  const [activate, act] = useActivateMemberMutation();
  const [patch, pat] = usePatchMemberMutation();
  const busy = inv.isLoading || rei.isLoading || rev.isLoading || sr.isLoading || dea.isLoading || act.isLoading || pat.isLoading;

  const form = useForm<z.infer<typeof inviteSchema>>({ resolver: zodResolver(inviteSchema) });
  const unitName = (id?: string | null) => orgUnits.data?.find((u) => u.id === id)?.name ?? (id ? 'Unknown unit' : 'None');

  const open = (d: Dlg) => {
    setErr(null); setRolesError(''); setReason('');
    if (d && d.kind !== 'invite') { setRoles(d.m.roles); setGrade(d.m.employeeRole ?? ''); setUnit(d.m.orgUnitId ?? ''); }
    if (d?.kind === 'invite') { setRoles(['EMPLOYEE']); form.reset({ employeeRole: '', orgUnitId: '' }); }
    setDlg(d);
  };

  const run = async (fn: () => Promise<unknown>, after?: () => void) => {
    setErr(null);
    try { await fn(); after?.(); setDlg(null); } catch (e) { setErr(asApiError(e)); }
  };

  const onInvite = form.handleSubmit(async (v) => {
    if (roles.length === 0) { setRolesError('Choose at least one role'); return; }
    setErr(null);
    try {
      setToken(await invite({ tenantId, email: v.email, displayName: v.displayName, employeeRole: v.employeeRole, roles, orgUnitId: v.orgUnitId || undefined }).unwrap());
      setDlg(null);
    } catch (e) {
      const x = asApiError(e);
      setErr(x);
      if (x.code === 'DUPLICATE_RESOURCE') form.setError('email', { type: 'server', message: 'A membership for this email already exists' }, { shouldFocus: true });
      applyFieldErrors(form.setError, x, ['email', 'displayName', 'employeeRole']);
    }
  });

  const m = dlg && dlg.kind !== 'invite' ? dlg.m : null;
  return (
    <>
      <PageHeader title="Members" actions={<Button variant="contained" onClick={() => open({ kind: 'invite' })}>Invite member</Button>} />
      {token && (
        <Stack sx={{ mb: 2 }}>
          <Typography variant="subtitle2" component="p">Invitation for {token.email}</Typography>
          <TokenPanel token={token.invitation.token} expiresAt={token.invitation.expiresAt} kind="invitation" linkPath="/invitations/accept" />
        </Stack>
      )}
      <Stack direction={{ xs: 'column', sm: 'row' }} spacing={2} sx={{ mb: 2 }} component="form" role="search" aria-label="Filter members" onSubmit={(e) => e.preventDefault()}>
        <TextField select label="Status" size="small" value={status} onChange={(e) => { setStatus(e.target.value); setPage(0); }} sx={{ minWidth: 180 }}>
          <MenuItem value="">All</MenuItem><MenuItem value="INVITED">Invited</MenuItem><MenuItem value="ACTIVE">Active</MenuItem><MenuItem value="DEACTIVATED">Deactivated</MenuItem>
        </TextField>
        <TextField label="Search name or email" size="small" value={q} onChange={(e) => { setQ(e.target.value); setPage(0); }} />
      </Stack>
      {isLoading && <LoadingState label="Loading members" />}
      {error && <ErrorState error={error} onRetry={refetch} />}
      {data && (data.items.length === 0 ? (
        <EmptyState title="No members match these filters" hint="Invite the first member to get started." />
      ) : (
        <Paper>
          <TableContainer>
            <Table size="small" aria-label="Members">
              <TableHead><TableRow>{['Name', 'Status', 'Roles', 'Grade', 'Unit', 'Actions'].map((h) => <TableCell key={h} scope="col">{h}</TableCell>)}</TableRow></TableHead>
              <TableBody>
                {data.items.map((r) => (
                  <TableRow key={r.id}>
                    <TableCell>{r.displayName}{r.email ? <Typography variant="caption" component="div">{r.email}</Typography> : null}</TableCell>
                    <TableCell>
                      <EntityStatusChip status={r.status} />
                      {r.status === 'INVITED' && r.invitationStatus === 'LOCKED' && <Typography variant="caption" component="div">Locked - reissue to continue</Typography>}
                      {r.status === 'INVITED' && r.invitationStatus === 'REVOKED' && <Typography variant="caption" component="div">Token revoked - reissue to continue</Typography>}
                      {r.status === 'INVITED' && r.invitationStatus === 'EXPIRED' && <Typography variant="caption" component="div">Token expired - reissue to continue</Typography>}
                    </TableCell>
                    <TableCell>{r.roles.map(humanize).join(', ') || '-'}</TableCell>
                    <TableCell>{r.employeeRole ?? '-'}</TableCell>
                    <TableCell>{unitName(r.orgUnitId)}</TableCell>
                    <TableCell>
                      {r.status === 'INVITED' && <>
                        <Button size="small" onClick={() => open({ kind: 'reissue', m: r })}>Reissue</Button>
                        <Button size="small" color="warning" onClick={() => open({ kind: 'revoke', m: r })}>Revoke</Button>
                      </>}
                      {r.status === 'ACTIVE' && <>
                        <Button size="small" onClick={() => open({ kind: 'edit', m: r })}>Edit</Button>
                        <Button size="small" onClick={() => open({ kind: 'roles', m: r })}>Roles</Button>
                      </>}
                      {r.status !== 'DEACTIVATED' && <Button size="small" color="error" onClick={() => open({ kind: 'deactivate', m: r })}>Deactivate</Button>}
                      {r.status === 'DEACTIVATED' && <Button size="small" onClick={() => open({ kind: 'activate', m: r })}>Reactivate</Button>}
                    </TableCell>
                  </TableRow>
                ))}
              </TableBody>
            </Table>
          </TableContainer>
          <Pager page={data.page} size={data.size} total={data.totalItems} onPage={setPage} onSize={(s) => { setSize(s); setPage(0); }} />
        </Paper>
      ))}

      <FormDialog open={dlg?.kind === 'invite'} title="Invite member" submitLabel="Create invitation" onClose={() => setDlg(null)} onSubmit={onInvite} busy={busy} error={err}>
        <Typography variant="body2">An invitation is a one-time token you hand to the invited person yourself. It creates no account.</Typography>
        <TextField id="field-email" label="Email" type="email" required {...form.register('email')} error={!!form.formState.errors.email} helperText={form.formState.errors.email?.message} />
        <TextField id="field-displayName" label="Name" required {...form.register('displayName')} error={!!form.formState.errors.displayName} helperText={form.formState.errors.displayName?.message} />
        <TextField id="field-employeeRole" select label="Grade" required slotProps={{ select: { native: true }, inputLabel: { shrink: true } }} {...form.register('employeeRole')} error={!!form.formState.errors.employeeRole} helperText={form.formState.errors.employeeRole?.message}>
          <option value="">Choose a grade</option>
          {(grades.data ?? []).map((g) => <option key={g} value={g}>{g}</option>)}
        </TextField>
        <TextField id="field-orgUnitId" select label="Org unit" slotProps={{ select: { native: true }, inputLabel: { shrink: true } }} {...form.register('orgUnitId')}>
          <option value="">None</option>
          {(orgUnits.data ?? []).map((u) => <option key={u.id} value={u.id}>{u.name}</option>)}
        </TextField>
        <RoleCheckboxGroup value={roles} onChange={setRoles} error={rolesError} />
      </FormDialog>

      <FormDialog
        open={dlg?.kind === 'roles'}
        title={`Roles for ${m?.displayName ?? ''}`}
        submitLabel="Save roles"
        onClose={() => setDlg(null)}
        busy={busy}
        error={err}
        onSubmit={(e) => { e.preventDefault(); if (!m) return; if (roles.length === 0) { setRolesError('Choose at least one role'); return; } void run(() => setRolesM({ tenantId, membershipId: m.id, roles, expectedVersion: m.version }).unwrap()); }}
      >
        <RoleCheckboxGroup value={roles} onChange={setRoles} error={rolesError} />
      </FormDialog>

      <FormDialog
        open={dlg?.kind === 'edit'}
        title={`Edit ${m?.displayName ?? ''}`}
        submitLabel="Save"
        onClose={() => setDlg(null)}
        busy={busy}
        error={err}
        onSubmit={(e) => { e.preventDefault(); if (m) void run(() => patch({ tenantId, membershipId: m.id, expectedVersion: m.version, employeeRole: grade || undefined, orgUnitId: unit || null }).unwrap()); }}
      >
        <TextField id="field-employeeRole" select label="Grade" value={grade} onChange={(e) => setGrade(e.target.value)} slotProps={{ select: { native: true }, inputLabel: { shrink: true } }}>
          <option value="">Unchanged</option>
          {(grades.data ?? []).map((g) => <option key={g} value={g}>{g}</option>)}
        </TextField>
        <TextField id="field-orgUnitId" select label="Org unit" value={unit} onChange={(e) => setUnit(e.target.value)} slotProps={{ select: { native: true }, inputLabel: { shrink: true } }}>
          <option value="">None</option>
          {(orgUnits.data ?? []).map((u) => <option key={u.id} value={u.id}>{u.name}</option>)}
        </TextField>
      </FormDialog>

      {m && dlg?.kind === 'deactivate' && (
        <ConfirmDialog open title={`Deactivate ${m.displayName}?`} confirmLabel="Deactivate" destructive busy={busy} error={err} onClose={() => setDlg(null)}
          onConfirm={() => run(() => deactivate({ tenantId, membershipId: m.id, reason: reason.trim() || undefined, expectedVersion: m.version }).unwrap())}>
          <p>Access ends on the next request. Any outstanding invitation token is invalidated.</p>
          <TextField label="Reason (optional)" fullWidth value={reason} onChange={(e) => setReason(e.target.value)} />
        </ConfirmDialog>
      )}
      {m && dlg?.kind === 'activate' && (
        <ConfirmDialog open title={`Reactivate ${m.displayName}?`} confirmLabel="Reactivate" busy={busy} error={err} onClose={() => setDlg(null)}
          onConfirm={() => run(() => activate({ tenantId, membershipId: m.id, expectedVersion: m.version }).unwrap())}>
          The member regains access with their previous roles.
        </ConfirmDialog>
      )}
      {m && dlg?.kind === 'reissue' && (
        <ConfirmDialog open title={`Reissue invitation for ${m.displayName}?`} confirmLabel="Reissue" busy={busy} error={err} onClose={() => setDlg(null)}
          onConfirm={() => run(async () => setToken(await reissue({ tenantId, membershipId: m.id, expectedVersion: m.version }).unwrap()))}>
          The previous token stops working immediately. The new token is shown once.
        </ConfirmDialog>
      )}
      {m && dlg?.kind === 'revoke' && (
        <ConfirmDialog open title={`Revoke invitation for ${m.displayName}?`} confirmLabel="Revoke" destructive busy={busy} error={err} onClose={() => setDlg(null)}
          onConfirm={() => run(() => revoke({ tenantId, membershipId: m.id, expectedVersion: m.version }).unwrap())}>
          The outstanding token stops working. The membership stays invited until you reissue or deactivate it.
        </ConfirmDialog>
      )}
    </>
  );
}
