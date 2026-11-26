import { Link as RouterLink, useSearchParams } from 'react-router-dom';
import { Button, Checkbox, FormControlLabel, Link, Paper, Stack, Table, TableBody, TableCell, TableContainer, TableHead, TableRow, TextField, Typography } from '@mui/material';
import { PageHeader } from '@/shared/ui/PageHeader';
import { EmptyState, ErrorState, LoadingState } from '@/shared/ui/states';
import { EXPENSE_STATUSES, ExpenseStatusChip, expenseStatusLabel } from '@/shared/ui/StatusChip';
import { MoneyText } from '@/shared/ui/MoneyText';
import { Pager } from '@/shared/ui/Pager';
import { formatTimestamp } from '@/shared/lib/dates';
import { SignalBadges } from '@/entities/assessment/SignalBadges';
import { useTenant } from '@/entities/tenant/context';
import { useListCategoriesQuery } from '@/features/admin/api';
import { useListQueueQuery } from './api';

const AMOUNT = /^\d{0,15}(\.\d{1,4})?$/;

export default function ReviewQueuePage() {
  const { tenantId, timeZone } = useTenant();
  const [sp, setSp] = useSearchParams();
  const g = (k: string) => sp.get(k) ?? '';
  const page = parseInt(g('page') || '0', 10) || 0;
  const size = parseInt(g('size') || '20', 10) || 20;
  const set = (patch: Record<string, string | null>) => {
    const n = new URLSearchParams(sp);
    for (const [k, v] of Object.entries(patch)) { if (v) n.set(k, v); else n.delete(k); }
    if (!('page' in patch)) n.delete('page');
    setSp(n, { replace: true });
  };
  const categories = useListCategoriesQuery({ tenantId });
  const amountMinBad = !AMOUNT.test(g('amountMin'));
  const amountMaxBad = !AMOUNT.test(g('amountMax'));
  const { data, isLoading, error, refetch } = useListQueueQuery(
    {
      tenantId, status: [g('status') || 'SUBMITTED'], category: g('category') || undefined, transactionDateFrom: g('from') || undefined,
      transactionDateTo: g('to') || undefined, hasViolation: g('violation') ? true : undefined, possibleDuplicate: g('duplicate') ? true : undefined,
      riskLevel: g('elevated') ? 'ELEVATED' : undefined, mlStatus: g('mlStatus') || undefined,
      amountMin: !amountMinBad ? g('amountMin') || undefined : undefined, amountMax: !amountMaxBad ? g('amountMax') || undefined : undefined,
      sort: g('sort') || 'submittedAt,asc', page, size,
    },
    { pollingInterval: 30_000, skipPollingIfUnfocused: true },
  );
  const filtered = ['category', 'from', 'to', 'violation', 'duplicate', 'elevated', 'mlStatus', 'amountMin', 'amountMax', 'status'].some((k) => g(k));

  return (
    <>
      <PageHeader title="Review queue" />
      <Paper sx={{ p: 2, mb: 2 }} component="form" role="search" aria-label="Filter the review queue" onSubmit={(e) => e.preventDefault()}>
        <Stack direction="row" flexWrap="wrap" useFlexGap spacing={2} alignItems="flex-start">
          <TextField select label="Status" size="small" value={g('status') || 'SUBMITTED'} onChange={(e) => set({ status: e.target.value === 'SUBMITTED' ? null : e.target.value })} slotProps={{ select: { native: true } }}>
            {EXPENSE_STATUSES.filter((s) => s !== 'DRAFT').map((s) => <option key={s} value={s}>{expenseStatusLabel(s)}</option>)}
          </TextField>
          <TextField select label="Category" size="small" value={g('category')} onChange={(e) => set({ category: e.target.value || null })} slotProps={{ select: { native: true }, inputLabel: { shrink: true } }}>
            <option value="">All categories</option>
            {(categories.data ?? []).map((c) => <option key={c.id} value={c.code}>{c.displayName}</option>)}
          </TextField>
          <TextField label="Date from" type="date" size="small" value={g('from')} onChange={(e) => set({ from: e.target.value || null })} slotProps={{ inputLabel: { shrink: true } }} />
          <TextField label="Date to" type="date" size="small" value={g('to')} onChange={(e) => set({ to: e.target.value || null })} slotProps={{ inputLabel: { shrink: true } }} />
          <TextField label="Amount from" size="small" value={g('amountMin')} onChange={(e) => set({ amountMin: e.target.value || null })} error={amountMinBad} helperText={amountMinBad ? 'Digits with an optional decimal part' : undefined} slotProps={{ htmlInput: { inputMode: 'decimal' } }} />
          <TextField label="Amount to" size="small" value={g('amountMax')} onChange={(e) => set({ amountMax: e.target.value || null })} error={amountMaxBad} helperText={amountMaxBad ? 'Digits with an optional decimal part' : undefined} slotProps={{ htmlInput: { inputMode: 'decimal' } }} />
          <TextField select label="ML status" size="small" value={g('mlStatus')} onChange={(e) => set({ mlStatus: e.target.value || null })} slotProps={{ select: { native: true }, inputLabel: { shrink: true } }}>
            <option value="">Any</option><option value="PENDING">Pending</option><option value="FAILED">Failed</option><option value="UNAVAILABLE">Unavailable</option><option value="SUCCEEDED">Scored</option>
          </TextField>
          <TextField select label="Sort" size="small" value={g('sort') || 'submittedAt,asc'} onChange={(e) => set({ sort: e.target.value === 'submittedAt,asc' ? null : e.target.value })} slotProps={{ select: { native: true } }}
            helperText={g('sort').startsWith('riskScore') ? 'Unavailable scores sort last' : undefined}>
            <option value="submittedAt,asc">Oldest submitted first</option><option value="amount,desc">Amount, high to low</option>
            <option value="transactionDate,desc">Transaction date, newest</option><option value="riskScore,desc">Risk score, high to low</option>
          </TextField>
        </Stack>
        <Stack direction="row" flexWrap="wrap" sx={{ mt: 1 }}>
          <FormControlLabel label="Has policy violation" control={<Checkbox checked={!!g('violation')} onChange={(e) => set({ violation: e.target.checked ? '1' : null })} />} />
          <FormControlLabel label="Possible duplicate" control={<Checkbox checked={!!g('duplicate')} onChange={(e) => set({ duplicate: e.target.checked ? '1' : null })} />} />
          <FormControlLabel label="ML elevated" control={<Checkbox checked={!!g('elevated')} onChange={(e) => set({ elevated: e.target.checked ? '1' : null })} />} />
          {filtered && <Button onClick={() => setSp({}, { replace: true })}>Clear filters</Button>}
        </Stack>
      </Paper>
      <Typography variant="body2" color="text.secondary" sx={{ mb: 1 }}>Your own expenses are not listed.</Typography>
      {isLoading && <LoadingState label="Loading the review queue" />}
      {error && <ErrorState error={error} onRetry={refetch} />}
      {data && (data.items.length === 0 ? (
        <EmptyState title={filtered ? 'No expenses match these filters' : 'The queue is empty'} hint={filtered ? undefined : 'Submitted expenses will appear here.'} action={filtered ? <Button onClick={() => setSp({}, { replace: true })}>Clear filters</Button> : undefined} />
      ) : (
        <Paper>
          <TableContainer>
            <Table size="small" aria-label="Review queue">
              <TableHead><TableRow>{['Submitted', 'Employee', 'Merchant', 'Amount', 'Status', 'Signals'].map((h) => <TableCell key={h} scope="col">{h}</TableCell>)}</TableRow></TableHead>
              <TableBody>
                {data.items.map((i) => (
                  <TableRow key={i.id} hover>
                    <TableCell>{formatTimestamp(i.submittedAt, timeZone)}</TableCell>
                    <TableCell>{i.employee?.displayName ?? '-'}</TableCell>
                    <TableCell><Link component={RouterLink} to={i.id}>{i.merchant ?? 'Expense'}</Link><Typography variant="caption" component="div">{i.category} · {i.transactionDate}</Typography></TableCell>
                    <TableCell><MoneyText value={i.amount} /></TableCell>
                    <TableCell><ExpenseStatusChip status={i.status} /></TableCell>
                    <TableCell><SignalBadges item={i} /></TableCell>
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
