import { useState } from 'react';
import { useParams } from 'react-router-dom';
import { Chip, Paper, Table, TableCell, TableContainer, TableHead, TableRow, TextField, Typography } from '@mui/material';
import { PageHeader } from '@/shared/ui/PageHeader';
import { CursorRows } from '@/shared/ui/CursorChain';
import { formatTimestamp } from '@/shared/lib/dates';
import { humanize } from '@/shared/lib/text';
import type { AuditEvent } from '@/shared/api/types';
import { useTenant } from '@/entities/tenant/context';
import { useListRevisionsQuery } from '@/features/expenses/api';
import { OutcomeChip } from './AuditLog';
import { useGetJourneyQuery } from './api';

/** Expense journey (AUDITOR only, D12 read model 2): read-only reconstruction, oldest first. No action buttons are rendered. */
export default function JourneyPage() {
  const { tenantId, timeZone } = useTenant();
  const { expenseId = '' } = useParams();
  const [rev, setRev] = useState('');
  const revs = useListRevisionsQuery({ tenantId, expenseId });
  const latest = Math.max(0, ...(revs.data ?? []).map((r) => r.revisionNo));
  const revNo = rev && /^\d+$/.test(rev) ? parseInt(rev, 10) : undefined;
  const usePage = (cursor?: string) => useGetJourneyQuery({ tenantId, expenseId, revisionNo: revNo, cursor });
  return (
    <>
      <PageHeader title="Expense journey" crumbs={[{ label: 'Audit log', to: `/t/${tenantId}/audit/events` }, { label: 'Journey' }]} />
      <Typography variant="body2" sx={{ mb: 2 }}>Expense {expenseId}. Read-only reconstruction from submission to final decision, oldest first.</Typography>
      <TextField label="Revision (optional)" size="small" value={rev} onChange={(e) => setRev(e.target.value)} slotProps={{ htmlInput: { inputMode: 'numeric' } }} sx={{ mb: 2 }} />
      <Paper>
        <TableContainer>
          <Table size="small" aria-label="Expense journey" key={rev}>
            <TableHead><TableRow>{['Time', 'Event', 'Revision', 'Outcome', 'Details'].map((h) => <TableCell key={h} scope="col">{h}</TableCell>)}</TableRow></TableHead>
            <CursorRows<AuditEvent>
              useQuery={usePage}
              cols={5}
              emptyText="No journey events for this expense"
              row={(ev) => (
                <TableRow key={ev.id}>
                  <TableCell>{formatTimestamp(ev.occurredAt, timeZone)}</TableCell>
                  <TableCell>{humanize(ev.action)}</TableCell>
                  <TableCell>
                    {ev.revisionNo ?? '-'} {ev.revisionNo != null && latest > 0 && ev.revisionNo < latest && <Chip size="small" variant="outlined" label="Superseded" />}
                  </TableCell>
                  <TableCell><OutcomeChip outcome={ev.outcome} /></TableCell>
                  <TableCell>
                    <details>
                      <summary>Show</summary>
                      <pre style={{ overflow: 'auto', maxWidth: 480 }}>{JSON.stringify({ before: ev.before ?? null, after: ev.after ?? null, correlationId: ev.correlationId }, null, 2)}</pre>
                    </details>
                  </TableCell>
                </TableRow>
              )}
            />
          </Table>
        </TableContainer>
      </Paper>
    </>
  );
}
