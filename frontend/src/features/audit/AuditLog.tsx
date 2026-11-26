import { useState } from 'react';
import { Link as RouterLink, useNavigate } from 'react-router-dom';
import { Button, Dialog, DialogActions, DialogContent, DialogTitle, Link, Paper, Stack, Table, TableCell, TableContainer, TableHead, TableRow, TextField, Typography } from '@mui/material';
import CheckCircleIcon from '@mui/icons-material/CheckCircle';
import BlockIcon from '@mui/icons-material/Block';
import SyncProblemIcon from '@mui/icons-material/SyncProblem';
import ErrorIcon from '@mui/icons-material/Error';
import { PageHeader } from '@/shared/ui/PageHeader';
import { StatusChip } from '@/shared/ui/StatusChip';
import { CursorRows } from '@/shared/ui/CursorChain';
import { formatTimestamp } from '@/shared/lib/dates';
import { humanize } from '@/shared/lib/text';
import type { AuditEvent } from '@/shared/api/types';
import { useTenant } from '@/entities/tenant/context';
import { useListAuditEventsQuery } from './api';

const ADMIN_TYPES = ['TENANT', 'MEMBERSHIP', 'INVITATION', 'ROLE', 'ORG_UNIT', 'CATEGORY', 'POLICY', 'POLICY_VERSION', 'AUTH'];
const ALL_TYPES = [...ADMIN_TYPES, 'EXPENSE', 'ASSESSMENT', 'ML_ASSESSMENT', 'DECISION', 'EXPLANATION', 'FEEDBACK'];

export function OutcomeChip({ outcome }: { outcome: AuditEvent['outcome'] }) {
  switch (outcome) {
    case 'SUCCESS': return <StatusChip label="Success" icon={<CheckCircleIcon />} color="success" />;
    case 'DENIED': return <StatusChip label="Denied" icon={<BlockIcon />} color="warning" />;
    case 'CONFLICT': return <StatusChip label="Conflict" icon={<SyncProblemIcon />} color="warning" />;
    default: return <StatusChip label="Failure" icon={<ErrorIcon />} color="error" />;
  }
}

export function AuditDetailsDialog({ event, onClose }: { event: AuditEvent | null; onClose: () => void }) {
  return (
    <Dialog open={!!event} onClose={onClose} fullWidth maxWidth="md" aria-labelledby="audit-detail-title">
      <DialogTitle id="audit-detail-title">{event ? humanize(event.action) : ''}</DialogTitle>
      <DialogContent>
        {event && (
          <>
            <Typography variant="body2">Outcome: {event.outcome.toLowerCase()} · Correlation id: {event.correlationId ?? '-'}</Typography>
            <Typography variant="subtitle2" sx={{ mt: 2 }}>Before (redacted by the server)</Typography>
            <pre style={{ overflow: 'auto' }}>{JSON.stringify(event.before ?? null, null, 2)}</pre>
            <Typography variant="subtitle2">After (redacted by the server)</Typography>
            <pre style={{ overflow: 'auto' }}>{JSON.stringify(event.after ?? null, null, 2)}</pre>
          </>
        )}
      </DialogContent>
      <DialogActions><Button onClick={onClose}>Close</Button></DialogActions>
    </Dialog>
  );
}

export function AuditLog({ admin }: { admin: boolean }) {
  const { tenantId, timeZone } = useTenant();
  const nav = useNavigate();
  const [f, setF] = useState({ from: '', to: '', resourceType: '', action: '', outcome: '', actorId: '', correlationId: '' });
  const [detail, setDetail] = useState<AuditEvent | null>(null);
  const [expenseId, setExpenseId] = useState('');
  const set = (k: keyof typeof f) => (e: React.ChangeEvent<HTMLInputElement>) => setF((s) => ({ ...s, [k]: e.target.value }));
  const args = {
    from: f.from ? `${f.from}T00:00:00.000Z` : undefined, to: f.to ? `${f.to}T23:59:59.999Z` : undefined, resourceType: f.resourceType || undefined,
    action: f.action.trim() || undefined, outcome: f.outcome || undefined, actorId: f.actorId.trim() || undefined, correlationId: f.correlationId.trim() || undefined,
  };
  const usePage = (cursor?: string) => useListAuditEventsQuery({ tenantId, ...args, cursor });
  return (
    <>
      <PageHeader title={admin ? 'Administrative audit events' : 'Audit log'} />
      {admin && <Typography variant="body2" sx={{ mb: 2 }}>Administrative changes only: memberships, invitations, roles, policies, categories. No expense content is shown here.</Typography>}
      <Paper sx={{ p: 2, mb: 2 }} component="form" role="search" aria-label="Filter audit events" onSubmit={(e) => e.preventDefault()}>
        <Stack direction="row" flexWrap="wrap" useFlexGap spacing={2}>
          <TextField label="From (UTC date)" type="date" size="small" value={f.from} onChange={set('from')} slotProps={{ inputLabel: { shrink: true } }} />
          <TextField label="To (UTC date)" type="date" size="small" value={f.to} onChange={set('to')} slotProps={{ inputLabel: { shrink: true } }} />
          <TextField select label="Resource type" size="small" value={f.resourceType} onChange={set('resourceType')} slotProps={{ select: { native: true }, inputLabel: { shrink: true } }}>
            <option value="">All</option>{(admin ? ADMIN_TYPES : ALL_TYPES).map((t) => <option key={t} value={t}>{humanize(t)}</option>)}
          </TextField>
          <TextField label="Action" size="small" value={f.action} onChange={set('action')} helperText="For example EXPENSE_APPROVED" />
          <TextField select label="Outcome" size="small" value={f.outcome} onChange={set('outcome')} slotProps={{ select: { native: true }, inputLabel: { shrink: true } }}>
            <option value="">All</option>{['SUCCESS', 'DENIED', 'CONFLICT', 'FAILURE'].map((o) => <option key={o} value={o}>{humanize(o)}</option>)}
          </TextField>
          <TextField label="Actor id" size="small" value={f.actorId} onChange={set('actorId')} />
          <TextField label="Correlation id" size="small" value={f.correlationId} onChange={set('correlationId')} />
        </Stack>
      </Paper>
      {!admin && (
        <Stack direction="row" spacing={1} sx={{ mb: 2 }} component="form" onSubmit={(e) => { e.preventDefault(); if (expenseId.trim()) nav(`/t/${tenantId}/audit/expenses/${expenseId.trim()}`); }}>
          <TextField label="Open expense journey by expense id" size="small" value={expenseId} onChange={(e) => setExpenseId(e.target.value)} sx={{ minWidth: 320 }} />
          <Button type="submit" variant="outlined">Open journey</Button>
        </Stack>
      )}
      <Paper>
        <TableContainer>
          <Table size="small" aria-label="Audit events" key={JSON.stringify(args)}>
            <TableHead>
              <TableRow>{['Time', 'Action', 'Outcome', 'Resource', 'Actor', 'Details'].map((h) => <TableCell key={h} scope="col">{h}</TableCell>)}</TableRow>
            </TableHead>
            <CursorRows<AuditEvent>
              useQuery={usePage}
              cols={6}
              emptyText="No audit events match these filters"
              row={(ev) => (
                <TableRow key={ev.id}>
                  <TableCell>{formatTimestamp(ev.occurredAt, timeZone)}</TableCell>
                  <TableCell>{humanize(ev.action)}</TableCell>
                  <TableCell><OutcomeChip outcome={ev.outcome} /></TableCell>
                  <TableCell>
                    {humanize(ev.resourceType)}
                    {!admin && ev.expenseId && <> · <Link component={RouterLink} to={`/t/${tenantId}/audit/expenses/${ev.expenseId}`}>Journey</Link></>}
                  </TableCell>
                  <TableCell>{ev.actorType === 'SYSTEM' ? 'System' : (ev.actorId ?? '-')}</TableCell>
                  <TableCell><Button size="small" onClick={() => setDetail(ev)}>View</Button></TableCell>
                </TableRow>
              )}
            />
          </Table>
        </TableContainer>
      </Paper>
      <AuditDetailsDialog event={detail} onClose={() => setDetail(null)} />
    </>
  );
}
