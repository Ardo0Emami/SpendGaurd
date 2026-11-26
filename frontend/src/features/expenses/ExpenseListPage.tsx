import { Link as RouterLink, useSearchParams } from 'react-router-dom';
import { Button, Checkbox, FormControlLabel, FormGroup, Link, Paper, Stack, Table, TableBody, TableCell, TableContainer, TableHead, TableRow, TextField } from '@mui/material';
import { PageHeader } from '@/shared/ui/PageHeader';
import { EmptyState, ErrorState, LoadingState } from '@/shared/ui/states';
import { EXPENSE_STATUSES, ExpenseStatusChip, expenseStatusLabel } from '@/shared/ui/StatusChip';
import { MoneyText } from '@/shared/ui/MoneyText';
import { Pager } from '@/shared/ui/Pager';
import { formatTimestamp } from '@/shared/lib/dates';
import { useTenant } from '@/entities/tenant/context';
import { useListCategoriesQuery } from '@/features/admin/api';
import { useListExpensesQuery } from './api';

export default function ExpenseListPage() {
  const { tenantId, timeZone } = useTenant();
  const [sp, setSp] = useSearchParams();
  const status = sp.get('status')?.split(',').filter(Boolean) ?? [];
  const category = sp.get('category') ?? '';
  const from = sp.get('from') ?? '';
  const to = sp.get('to') ?? '';
  const page = parseInt(sp.get('page') ?? '0', 10) || 0;
  const size = parseInt(sp.get('size') ?? '20', 10) || 20;
  const set = (patch: Record<string, string | null>) => {
    const n = new URLSearchParams(sp);
    for (const [k, v] of Object.entries(patch)) { if (v) n.set(k, v); else n.delete(k); }
    if (!('page' in patch)) n.delete('page');
    setSp(n, { replace: true });
  };
  const categories = useListCategoriesQuery({ tenantId });
  const { data, isLoading, error, refetch } = useListExpensesQuery(
    { tenantId, status: status.length ? status : undefined, category: category || undefined, transactionDateFrom: from || undefined, transactionDateTo: to || undefined, page, size, sort: 'updatedAt,desc' },
    { pollingInterval: 30_000, skipPollingIfUnfocused: true },
  );
  const filtered = status.length > 0 || !!category || !!from || !!to;

  return (
    <>
      <PageHeader title="My expenses" actions={<Button variant="contained" component={RouterLink} to="new">New expense</Button>} />
      <Paper sx={{ p: 2, mb: 2 }} component="form" role="search" aria-label="Filter expenses" onSubmit={(e) => e.preventDefault()}>
        <Stack direction={{ xs: 'column', md: 'row' }} spacing={2} alignItems={{ md: 'flex-end' }}>
          <FormGroup row aria-label="Status" role="group">
            {EXPENSE_STATUSES.map((s) => (
              <FormControlLabel
                key={s}
                label={expenseStatusLabel(s)}
                control={<Checkbox checked={status.includes(s)} onChange={(e) => set({ status: (e.target.checked ? [...status, s] : status.filter((x) => x !== s)).join(',') || null })} />}
              />
            ))}
          </FormGroup>
          <TextField select label="Category" size="small" value={category} onChange={(e) => set({ category: e.target.value || null })} slotProps={{ select: { native: true }, inputLabel: { shrink: true } }} sx={{ minWidth: 180 }}>
            <option value="">All categories</option>
            {(categories.data ?? []).map((c) => <option key={c.id} value={c.code}>{c.displayName}</option>)}
          </TextField>
          <TextField label="Date from" type="date" size="small" value={from} onChange={(e) => set({ from: e.target.value || null })} slotProps={{ inputLabel: { shrink: true } }} />
          <TextField label="Date to" type="date" size="small" value={to} onChange={(e) => set({ to: e.target.value || null })} slotProps={{ inputLabel: { shrink: true } }} />
          {filtered && <Button onClick={() => setSp({}, { replace: true })}>Clear filters</Button>}
        </Stack>
      </Paper>
      {isLoading && <LoadingState label="Loading expenses" />}
      {error && <ErrorState error={error} onRetry={refetch} />}
      {data && (data.items.length === 0 ? (
        filtered
          ? <EmptyState title="No expenses match these filters" action={<Button onClick={() => setSp({}, { replace: true })}>Clear filters</Button>} />
          : <EmptyState title="You have no expenses yet" action={<Button variant="contained" component={RouterLink} to="new">New expense</Button>} />
      ) : (
        <Paper>
          <TableContainer>
            <Table size="small" aria-label="My expenses">
              <TableHead><TableRow>{['Date', 'Merchant', 'Amount', 'Status', 'Last updated'].map((h) => <TableCell key={h} scope="col">{h}</TableCell>)}</TableRow></TableHead>
              <TableBody>
                {data.items.map((e) => (
                  <TableRow key={e.id} hover>
                    <TableCell>{e.transactionDate ?? 'No date'}</TableCell>
                    <TableCell><Link component={RouterLink} to={e.id}>{e.merchant || 'Untitled draft'}</Link></TableCell>
                    <TableCell><MoneyText value={e.amount} /></TableCell>
                    <TableCell><ExpenseStatusChip status={e.status} /></TableCell>
                    <TableCell>{formatTimestamp(e.updatedAt, timeZone)}</TableCell>
                  </TableRow>
                ))}
              </TableBody>
            </Table>
          </TableContainer>
          <Pager page={data.page} size={data.size} total={data.totalItems} onPage={(p) => set({ page: String(p) })} onSize={(s) => set({ size: String(s), page: null })} />
        </Paper>
      ))}
    </>
  );
}
