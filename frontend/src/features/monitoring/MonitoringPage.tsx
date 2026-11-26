import { useMemo, useState, type ReactNode } from 'react';
import Grid from '@mui/material/Grid2';
import { Alert, Box, Paper, Stack, Table, TableBody, TableCell, TableContainer, TableHead, TableRow, TextField, Typography } from '@mui/material';
import { PageHeader } from '@/shared/ui/PageHeader';
import { EmptyState, ErrorState, LoadingState, UnavailableState } from '@/shared/ui/states';
import { CursorRows } from '@/shared/ui/CursorChain';
import { addDaysIso, formatTimestamp, todayIso } from '@/shared/lib/dates';
import { humanize } from '@/shared/lib/text';
import type { InferenceAttempt, Latency, MonitoringSummary, Rate } from '@/shared/api/types';
import { useTenant } from '@/entities/tenant/context';
import { useListTenantModelsQuery } from '@/features/platform/api';
import { useGetMonitoringQuery, useListInferenceAttemptsQuery } from '@/features/audit/api';

export const DISCLAIMER = 'Reviewer feedback is not fraud ground truth and these figures are not model accuracy. Policy violations are not counted as ML true positives.';
const pct = (v: number) => new Intl.NumberFormat('en', { style: 'percent', maximumFractionDigits: 1 }).format(v);

/** A rate with its denominator printed. A null value or zero denominator is "Unavailable" with the reason, never 0%. */
export function RateView({ rate, noun, reason }: { rate: Rate | undefined; noun: string; reason: string }) {
  if (!rate || rate.value === null || rate.status === 'UNAVAILABLE' || rate.denominator === 0) {
    return <UnavailableState title="Unavailable">{reason}</UnavailableState>;
  }
  return (
    <Typography>
      <strong>{pct(rate.value)}</strong>
      <Typography component="span" variant="body2" color="text.secondary"> ({rate.numerator} of {rate.denominator} {rate.denominatorLabel ?? noun})</Typography>
    </Typography>
  );
}

function Card({ title, children, id }: { title: string; children: ReactNode; id: string }) {
  return (
    <Paper component="section" aria-labelledby={id} sx={{ p: 2, height: '100%' }}>
      <Typography id={id} variant="h6" component="h2" sx={{ mb: 1 }}>{title}</Typography>
      {children}
    </Paper>
  );
}

function LatencyView({ l }: { l: Latency | undefined }) {
  if (!l || l.status === 'UNAVAILABLE' || l.p50 == null) return <UnavailableState title="Unavailable">No succeeded attempt in this period.</UnavailableState>;
  return (
    <Typography variant="body2">
      p50 {l.p50} ms · p95 {l.p95 ?? 'unavailable'}{l.p95 != null ? ' ms' : ''} · p99 {l.p99 != null ? `${l.p99} ms` : 'unavailable (needs 100 samples)'} · max {l.max ?? 'unavailable'}{l.max != null ? ' ms' : ''}
      {l.sampleSize != null ? ` · ${l.sampleSize} samples` : ''}
    </Typography>
  );
}

function Drift({ d }: { d: MonitoringSummary['drift'] }) {
  const insufficient = d.status === 'INSUFFICIENT_DATA' || d.score == null;
  return (
    <>
      {insufficient ? (
        <UnavailableState title="Insufficient reference data">
          {d.currentN} current assessments; at least {d.minimumCurrentN} are needed, and a reference distribution must exist. No drift value is shown.
        </UnavailableState>
      ) : (
        <Typography>{d.metric} <strong>{d.score}</strong> - {humanize(d.status)} ({d.currentN} current assessments{d.reference ? `; reference ${d.reference.split}, n ${d.reference.n}` : ''})</Typography>
      )}
      {d.features && d.features.length > 0 && !insufficient && (
        <Box component="ul" sx={{ m: 0, pl: 3 }}>{d.features.map((f) => <li key={f.name}>{f.name}: {f.psi ?? 'unavailable'} ({humanize(f.status)})</li>)}</Box>
      )}
      {d.caveat && <Typography variant="caption" component="p" color="text.secondary">{d.caveat}</Typography>}
    </>
  );
}

function Histogram({ bins }: { bins: MonitoringSummary['riskDistribution']['scoreHistogram'] }) {
  const max = Math.max(1, ...bins.map((b) => b.count));
  return (
    <TableContainer>
      <Table size="small" aria-label="Score distribution (text alternative of the chart)">
        <TableHead><TableRow><TableCell scope="col">Score range</TableCell><TableCell scope="col">Assessments</TableCell><TableCell scope="col">Bar (visual)</TableCell></TableRow></TableHead>
        <TableBody>
          {bins.map((b) => (
            <TableRow key={`${b.from}-${b.to}`}>
              <TableCell>{b.from} to {b.to}</TableCell><TableCell>{b.count}</TableCell>
              <TableCell aria-hidden sx={{ width: '40%' }}>
                <Box sx={{ height: 12, width: `${(b.count / max) * 100}%`, background: 'repeating-linear-gradient(45deg, currentColor 0 3px, transparent 3px 6px)', border: '1px solid currentColor' }} />
              </TableCell>
            </TableRow>
          ))}
        </TableBody>
      </Table>
    </TableContainer>
  );
}

export function MonitoringView({ s }: { s: MonitoringSummary }) {
  const inf = s.inference;
  const unavailable = inf.assessmentsByStatus.UNAVAILABLE ?? 0;
  const levels = s.feedback.usefulness;
  return (
    <>
      <Alert severity="info" sx={{ mb: 2 }}>{DISCLAIMER}</Alert>
      <Typography variant="body2" sx={{ mb: 2 }}>
        Feedback recorded up to {formatTimestamp(s.feedbackAsOf)}. Cohort: {s.cohort.size} succeeded assessment(s) completed in the period{s.cohort.includesSuperseded ? ', including superseded rows' : ''}.
      </Typography>
      <Grid container spacing={2}>
        <Grid size={{ xs: 12, md: 6 }}>
          <Card id="m-inference" title="Inference">
            {inf.attemptsTotal === 0 ? <EmptyState title="No inference in this period" /> : (
              <>
                <Typography>Attempted {inf.attemptsTotal} · Succeeded {inf.attemptsSucceeded} · Failed {inf.attemptsFailed} · Unavailable {unavailable}</Typography>
                <Typography variant="caption" component="p">Failed and unavailable attempts are counted separately and never merged into success.</Typography>
                <Typography variant="subtitle2" component="h3" sx={{ mt: 1 }}>Success rate</Typography>
                <RateView rate={inf.successRate} noun="attempts" reason="No attempts in this period." />
                <Typography variant="subtitle2" component="h3" sx={{ mt: 1 }}>Latency</Typography>
                <LatencyView l={inf.latencyMs} />
              </>
            )}
          </Card>
        </Grid>
        <Grid size={{ xs: 12, md: 6 }}>
          <Card id="m-risk" title="Risk distribution">
            <Typography variant="caption" component="p">Succeeded assessments only. Failed or pending assessments are excluded.</Typography>
            {s.cohort.size === 0 ? <UnavailableState title="Unavailable">No succeeded assessments in this period.</UnavailableState> : (
              <>
                <Typography>{Object.entries(s.riskDistribution.levels).map(([k, v]) => `${humanize(k)}: ${v}`).join(' · ')}</Typography>
                <Typography variant="subtitle2" component="h3" sx={{ mt: 1 }}>Elevated share</Typography>
                <RateView rate={s.riskDistribution.elevatedRate} noun="assessments" reason="No succeeded assessments in this period." />
                <Typography variant="subtitle2" component="h3" sx={{ mt: 1 }}>Qualified share</Typography>
                <RateView rate={s.riskDistribution.qualifiedShare} noun="assessments" reason="No succeeded assessments in this period." />
                {s.riskDistribution.scoreHistogram.length > 0 && <Histogram bins={s.riskDistribution.scoreHistogram} />}
              </>
            )}
          </Card>
        </Grid>
        <Grid size={{ xs: 12, md: 6 }}>
          <Card id="m-coverage" title="Feedback coverage">
            <RateView rate={s.feedback.coverage} noun="assessments" reason="No assessments in the period." />
            <Typography variant="caption" component="p">{s.feedback.coverage.label ?? 'Cohort assessments with at least one ML feedback record'}. Coverage says how much was rated, not how useful it was.</Typography>
          </Card>
        </Grid>
        <Grid size={{ xs: 12, md: 6 }}>
          <Card id="m-usefulness" title="Usefulness rate per risk level">
            {Object.keys(levels).length === 0 ? <UnavailableState title="Unavailable">No rated feedback in this period.</UnavailableState> : (
              <Stack spacing={1}>
                {Object.entries(levels).map(([level, u]) => (
                  <Box key={level}>
                    <Typography variant="subtitle2" component="h3">{humanize(level)}</Typography>
                    <Typography variant="body2">USEFUL {u.useful} of {u.useful + u.notUseful} rated</Typography>
                    <RateView rate={u.usefulRate} noun="useful + not useful" reason="No rated feedback (only inconclusive or none)." />
                  </Box>
                ))}
              </Stack>
            )}
            <Typography variant="body2" sx={{ mt: 1 }}>Inconclusive (counted separately, not in the rate): {s.feedback.inconclusive}</Typography>
          </Card>
        </Grid>
        <Grid size={12}>
          <Card id="m-drift" title="Drift"><Drift d={s.drift} /></Card>
        </Grid>
      </Grid>
      <Typography variant="caption" component="p" sx={{ mt: 2 }}>{s.feedback.disclaimer}</Typography>
    </>
  );
}

export default function MonitoringPage() {
  const { tenantId } = useTenant();
  const today = useMemo(todayIso, []);
  const [from, setFrom] = useState(addDaysIso(today, -30));
  const [to, setTo] = useState(addDaysIso(today, 1)); // exclusive upper bound: tomorrow, so that today's assessments are inside the default window
  const [model, setModel] = useState('');
  const models = useListTenantModelsQuery(tenantId);
  const filters = { tenantId, from, to, modelVersion: model || undefined };
  const q = useGetMonitoringQuery(filters);
  const usePage = (cursor?: string) => useListInferenceAttemptsQuery({ tenantId, from, to, modelVersion: model || undefined, cursor });
  return (
    <>
      <PageHeader title="Model monitoring" />
      <Paper sx={{ p: 2, mb: 2 }} component="form" role="search" aria-label="Monitoring filters" onSubmit={(e) => e.preventDefault()}>
        <Stack direction={{ xs: 'column', sm: 'row' }} spacing={2}>
          <TextField label="From" type="date" size="small" value={from} onChange={(e) => setFrom(e.target.value)} slotProps={{ inputLabel: { shrink: true } }} />
          <TextField label="To (exclusive)" type="date" size="small" value={to} onChange={(e) => setTo(e.target.value)} slotProps={{ inputLabel: { shrink: true } }} />
          <TextField select label="Model version" size="small" value={model} onChange={(e) => setModel(e.target.value)} slotProps={{ select: { native: true }, inputLabel: { shrink: true } }}>
            <option value="">All versions</option>
            {(models.data ?? []).map((m) => <option key={m.id} value={m.version}>{m.version}{m.status === 'ACTIVE' ? ' (active)' : ''}</option>)}
          </TextField>
        </Stack>
      </Paper>
      {q.isLoading && <LoadingState label="Loading monitoring data" rows={4} />}
      {q.error && <ErrorState error={q.error} onRetry={q.refetch} />}
      {q.data && <MonitoringView s={q.data} />}
      <Typography variant="h6" component="h2" sx={{ mt: 3, mb: 1 }}>Inference attempts</Typography>
      <Paper>
        <TableContainer>
          <Table size="small" aria-label="Inference attempts" key={`${from}${to}${model}`}>
            <TableHead><TableRow>{['Time', 'Status', 'Expense', 'Error code', 'Latency'].map((h) => <TableCell key={h} scope="col">{h}</TableCell>)}</TableRow></TableHead>
            <CursorRows<InferenceAttempt>
              useQuery={usePage}
              cols={5}
              emptyText="No inference attempts in this period"
              row={(a) => (
                <TableRow key={`${a.id ?? a.expenseId}-${a.createdAt}`}>
                  <TableCell>{formatTimestamp(a.createdAt)}</TableCell><TableCell>{humanize(a.status)}</TableCell>
                  <TableCell>{a.expenseId ? `${a.expenseId} (rev ${a.revisionNo ?? '-'})` : '-'}</TableCell>
                  <TableCell>{a.errorCode ?? '-'}</TableCell><TableCell>{a.latencyMs != null ? `${a.latencyMs} ms` : 'Unavailable'}</TableCell>
                </TableRow>
              )}
            />
          </Table>
        </TableContainer>
      </Paper>
    </>
  );
}
