import type { ReactElement, ReactNode } from 'react';
import { Box, Chip, Divider, Link as MuiLink, List, ListItem, Stack, Typography } from '@mui/material';
import { Link } from 'react-router-dom';
import CancelIcon from '@mui/icons-material/Cancel';
import CheckCircleIcon from '@mui/icons-material/CheckCircle';
import HelpOutlineIcon from '@mui/icons-material/HelpOutline';
import ContentCopyIcon from '@mui/icons-material/ContentCopy';
import WarningAmberIcon from '@mui/icons-material/WarningAmber';
import InfoOutlinedIcon from '@mui/icons-material/InfoOutlined';
import HourglassEmptyIcon from '@mui/icons-material/HourglassEmpty';
import RemoveCircleOutlineIcon from '@mui/icons-material/RemoveCircleOutline';
import GavelIcon from '@mui/icons-material/Gavel';
import QueryStatsIcon from '@mui/icons-material/QueryStats';
import AutoAwesomeIcon from '@mui/icons-material/AutoAwesome';
import ListAltIcon from '@mui/icons-material/ListAlt';
import type { DuplicateAssessment, EvidenceSummary, Explanation, MlAssessment, PolicyAssessment } from '@/shared/api/types';
import { MoneyText } from '@/shared/ui/MoneyText';
import { formatTimestamp } from '@/shared/lib/dates';
import { humanize } from './logic';

/** Each signal has its own border style, icon and heading so none can be mistaken for another (doc 11 section 8). */
type Kind = 'policy' | 'duplicate' | 'ml' | 'evidence' | 'ai';
const BORDER: Record<Kind, string> = { policy: 'solid', duplicate: 'dashed', ml: 'dotted', evidence: 'double', ai: 'solid' };

export function SignalFrame({ kind, title, authority, icon, children, id }: {
  kind: Kind; title: string; authority: string; icon: ReactElement; children: ReactNode; id?: string;
}) {
  const hid = `signal-${kind}-title`;
  return (
    <Box
      component="section"
      id={id}
      data-testid={`signal-${kind}`}
      aria-labelledby={hid}
      sx={(t) => ({
        border: kind === 'ai' ? `2px solid ${t.palette.secondary.main}` : `1px solid ${t.palette.divider}`,
        borderLeft: `6px ${BORDER[kind]} ${kind === 'ai' ? t.palette.secondary.main : t.palette.text.secondary}`,
        borderRadius: 1,
        bgcolor: kind === 'ai' ? 'action.hover' : 'background.paper',
        p: 2,
        mb: 2,
      })}
    >
      <Stack direction="row" spacing={1} alignItems="center" flexWrap="wrap">
        {icon}
        <Typography id={hid} variant="h6" component="h2">{title}</Typography>
        <Typography variant="caption" color="text.secondary">({authority})</Typography>
      </Stack>
      <Box sx={{ mt: 1 }}>{children}</Box>
    </Box>
  );
}

function Verdict({ icon, label, detail }: { icon: ReactElement; label: string; detail?: ReactNode }) {
  return (
    <Stack direction="row" spacing={1} alignItems="flex-start">
      {icon}
      <Box>
        <Typography variant="subtitle1" component="p" sx={{ fontWeight: 700 }}>{label}</Typography>
        {detail && <Typography variant="body2" component="div">{detail}</Typography>}
      </Box>
    </Stack>
  );
}

// ---------------------------------------------------------------- Policy

export function policyLabel(p: PolicyAssessment | null): string {
  if (!p) return 'Not evaluated';
  if (p.overall === 'VIOLATION') return 'Violation';
  if (p.overall === 'COMPLIANT') return 'Within limits';
  return 'Not evaluated';
}

export function PolicyPanel({ policy }: { policy: PolicyAssessment | null }) {
  const v = policy?.overall;
  return (
    <SignalFrame kind="policy" title="Policy" authority="authoritative, deterministic" icon={<GavelIcon aria-hidden />}>
      {!policy && <Verdict icon={<HelpOutlineIcon color="warning" aria-hidden />} label="Not evaluated" detail="No policy assessment exists for this revision." />}
      {policy && v === 'VIOLATION' && (
        <Verdict icon={<CancelIcon color="error" aria-hidden />} label="Violation - Exceeds limit" detail={policyVersionLine(policy)} />
      )}
      {policy && v === 'COMPLIANT' && (
        <Verdict icon={<CheckCircleIcon color="success" aria-hidden />} label="Within limits" detail={policyVersionLine(policy)} />
      )}
      {policy && v === 'NOT_EVALUATED' && (
        <Verdict
          icon={<HelpOutlineIcon color="warning" aria-hidden />}
          label="Not evaluated"
          detail={policy.reasons.length ? `Reason: ${policy.reasons.map(humanize).join(', ')}` : 'No applicable policy or matching rule.'}
        />
      )}
      {policy && policy.incomplete && v !== 'NOT_EVALUATED' && (
        <Typography variant="body2" sx={{ mt: 1 }}>
          Incomplete evaluation{policy.reasons.length ? `: ${policy.reasons.map(humanize).join(', ')}` : ''}
        </Typography>
      )}
      {policy?.ruleResults && policy.ruleResults.length > 0 && (
        <Box component="details" sx={{ mt: 1 }}>
          <summary>View all rule results ({policy.ruleResults.length})</summary>
          <List dense>
            {policy.ruleResults.map((r) => (
              <ListItem key={r.ruleId} sx={{ display: 'block' }}>
                <Typography variant="body2" component="span">
                  Rule {Object.values(r.ruleSnapshot).map((x) => (x == null ? 'any' : String(x))).join(' / ')}: {humanize(r.outcome)}. Amount{' '}
                  <MoneyText value={r.expenseAmount} /> Limit <MoneyText value={r.limit} />
                  {r.excess && <> Excess <MoneyText value={r.excess} /></>}
                </Typography>
              </ListItem>
            ))}
          </List>
        </Box>
      )}
    </SignalFrame>
  );
}

function policyVersionLine(p: PolicyAssessment): ReactNode {
  const worst = p.ruleResults?.find((r) => r.excess) ?? p.ruleResults?.[0];
  return (
    <>
      {p.policyVersion && <>Policy version effective {p.policyVersion.effectiveFrom}. </>}
      {worst && (
        <>
          Amount <MoneyText value={worst.expenseAmount} /> Limit <MoneyText value={worst.limit} />
          {worst.excess && <> Excess <MoneyText value={worst.excess} /></>}
        </>
      )}
    </>
  );
}

// ---------------------------------------------------------------- Duplicate

export function DuplicatePanel({ duplicate, matchHref }: { duplicate: DuplicateAssessment | null; matchHref?: (expenseId: string) => string | undefined }) {
  return (
    <SignalFrame kind="duplicate" title="Duplicate check" authority="advisory, deterministic" icon={<ContentCopyIcon aria-hidden />}>
      {!duplicate && <Verdict icon={<RemoveCircleOutlineIcon color="disabled" aria-hidden />} label="Unavailable" detail="No duplicate assessment is available." />}
      {duplicate?.status === 'NO_MATCH' && (
        <Verdict
          icon={<InfoOutlinedIcon color="info" aria-hidden />}
          label="No match"
          detail="No matching submitted expense found (employee, merchant, category, date, currency, amount)."
        />
      )}
      {duplicate?.status === 'POSSIBLE_DUPLICATE' && (
        <Verdict
          icon={<WarningAmberIcon color="warning" aria-hidden />}
          label={`Possible duplicate${duplicate.matchType === 'EXACT_BASELINE' ? ' (exact baseline)' : ''}`}
          detail={
            <List dense disablePadding>
              {duplicate.matches.map((m) => {
                const href = matchHref?.(m.expenseId);
                return (
                  <ListItem key={`${m.expenseId}-${m.revisionNo}`} disableGutters>
                    Matches expense{' '}
                    {href ? <MuiLink component={Link} to={href}>{m.expenseId}</MuiLink> : m.expenseId} (revision {m.revisionNo}
                    {m.status ? `, ${humanize(m.status)}` : ''})
                  </ListItem>
                );
              })}
            </List>
          }
        />
      )}
    </SignalFrame>
  );
}

// ---------------------------------------------------------------- ML

const fmtScore = (n: number): string => new Intl.NumberFormat('en', { maximumFractionDigits: 2, minimumFractionDigits: 2 }).format(n);

/** Text label of the ML signal. Unavailable, pending or failed assessments never produce a score or a risk level. */
export function mlLabel(ml: { status: string; riskLevel: string | null } | null | undefined): string {
  if (!ml) return 'Unavailable';
  switch (ml.status) {
    case 'PENDING': return 'Scoring pending';
    case 'FAILED': return 'Scoring failed';
    case 'SUCCEEDED': return ml.riskLevel === 'ELEVATED' ? 'Elevated risk' : ml.riskLevel === 'LOW' ? 'Low risk' : 'Unavailable';
    default: return 'Unavailable';
  }
}

export function MlPanel({ ml, actions }: { ml: MlAssessment | null; actions?: ReactNode }) {
  const ok = ml?.status === 'SUCCEEDED' && ml.score != null && ml.riskLevel != null;
  return (
    <SignalFrame kind="ml" title="ML risk assessment" authority="advisory, statistical" icon={<QueryStatsIcon aria-hidden />}>
      {!ml && <Verdict icon={<RemoveCircleOutlineIcon color="disabled" aria-hidden />} label="Unavailable" detail="No ML assessment exists. No risk score available." />}
      {ml?.status === 'PENDING' && (
        <Verdict icon={<HourglassEmptyIcon color="disabled" aria-hidden />} label="Scoring pending" detail="Scoring in progress. No risk score is available yet." />
      )}
      {ml?.status === 'FAILED' && (
        <Verdict
          icon={<RemoveCircleOutlineIcon color="disabled" aria-hidden />}
          label="Scoring failed"
          detail={`${ml.errorCode ? `Error ${ml.errorCode}. ` : ''}No risk score available.`}
        />
      )}
      {ml?.status === 'UNAVAILABLE' && (
        <Verdict
          icon={<RemoveCircleOutlineIcon color="disabled" aria-hidden />}
          label="Unavailable"
          detail={`${ml.errorCode ? `Reason ${ml.errorCode}. ` : ''}No risk score available.`}
        />
      )}
      {ml?.status === 'SUCCEEDED' && !ok && <Verdict icon={<RemoveCircleOutlineIcon color="disabled" aria-hidden />} label="Unavailable" detail="No risk score available." />}
      {ml && ok && (
        <Verdict
          icon={ml.riskLevel === 'ELEVATED' ? <WarningAmberIcon color="warning" aria-hidden /> : <InfoOutlinedIcon color="info" aria-hidden />}
          label={mlLabel(ml)}
          detail={
            <>
              Score {fmtScore(ml.score as number)}
              {ml.threshold != null && <> (threshold {fmtScore(ml.threshold)})</>}, normalized score, not a probability.
              {ml.qualified && ml.qualifiers && ml.qualifiers.length > 0 && <> Qualifiers: {ml.qualifiers.map(humanize).join(', ')}.</>}
            </>
          }
        />
      )}
      {ml?.modelVersion && (
        <Typography variant="caption" color="text.secondary" component="p" sx={{ mt: 1 }}>
          Model {ml.modelVersion}, synthetic-trained, advisory.
          {ml.completedAt ? ` Assessed ${formatTimestamp(ml.completedAt)}.` : ''}
        </Typography>
      )}
      {ml && ok && ml.signals && ml.signals.length > 0 && (
        <List dense>
          {ml.signals.map((s, i) => (
            <ListItem key={`${s.group}-${i}`} sx={{ display: 'block' }}>
              <Typography variant="body2" component="p">
                <strong>Observed</strong> (direct observation, {humanize(s.group)}):{' '}
                {Object.entries(s.observations ?? {}).map(([k, v]) => `${humanize(k)} ${String(v)}`).join('; ')}
              </Typography>
              {s.inference && <Typography variant="body2" component="p"><strong>Inferred</strong> (statistical inference): {s.inference}</Typography>}
            </ListItem>
          ))}
        </List>
      )}
      {ml?.attempts && ml.attempts.length > 0 && (
        <Box component="details" sx={{ mt: 1 }}>
          <summary>Attempts ({ml.attempts.length})</summary>
          <List dense>
            {ml.attempts.map((a, i) => (
              <ListItem key={i}>
                {humanize(a.status ?? 'unknown')}{a.errorCode ? `, ${a.errorCode}` : ''}{a.latencyMs != null ? `, ${a.latencyMs} ms` : ''}
              </ListItem>
            ))}
          </List>
        </Box>
      )}
      {actions}
    </SignalFrame>
  );
}

// ---------------------------------------------------------------- Evidence summary

export function EvidenceSummaryPanel({ summary }: { summary: EvidenceSummary | null }) {
  return (
    <SignalFrame kind="evidence" title="Evidence summary" authority="deterministic, always shown" icon={<ListAltIcon aria-hidden />}>
      <Box data-testid="evidence-summary">
        {!summary || summary.items.length === 0 ? (
          <Typography variant="body2">No evidence facts available.</Typography>
        ) : (
          <Box component="ol" sx={{ pl: 3, m: 0 }}>
            {summary.items.map((f) => (
              <li key={f.evidenceRef} id={`evidence-${f.evidenceRef}`} tabIndex={-1}>
                <Typography variant="body2" component="span">
                  <strong>[{f.evidenceRef}]</strong> {f.fact}
                </Typography>
              </li>
            ))}
          </Box>
        )}
      </Box>
    </SignalFrame>
  );
}

// ---------------------------------------------------------------- AI explanation

const PRIORITY: Record<string, string> = { HIGH: 'High priority', MEDIUM: 'Medium priority', LOW: 'Low priority' };

function jumpTo(ref: string) {
  const el = document.getElementById(`evidence-${ref}`);
  el?.scrollIntoView?.({ block: 'center' });
  el?.focus();
}

export function AiExplanationView({ e, actions }: { e: Explanation; actions?: ReactNode }) {
  const g = e.status === 'GENERATED';
  return (
    <SignalFrame kind="ai" title="AI explanation" authority="generated, advisory" icon={<AutoAwesomeIcon color="secondary" aria-hidden />}>
      <Chip size="small" color="secondary" icon={<AutoAwesomeIcon />} label="AI-generated, advisory" sx={{ mr: 1 }} />
      <Typography variant="body2" component="span">Not a decision. Not a fraud determination. Not authoritative.</Typography>
      <Typography variant="caption" component="p" color="text.secondary" sx={{ mt: 1 }}>
        {e.label} · provider {e.provider ?? 'unknown'} / {e.modelId ?? 'unknown'} · prompt {e.promptVersion ?? 'unknown'} · {formatTimestamp(e.createdAt)}
        {e.evidenceSnapshotHash ? ` · snapshot ${e.evidenceSnapshotHash.slice(0, 15)}` : ''}
      </Typography>
      <Stack direction="row" spacing={1} sx={{ my: 1 }}>
        {g && e.current && <Chip size="small" color="success" variant="outlined" icon={<CheckCircleIcon />} label="Current" />}
        {g && e.stale && (
          <Chip
            size="small"
            color="warning"
            variant="outlined"
            icon={<InfoOutlinedIcon />}
            label={e.staleReason === 'REVISION_SUPERSEDED' ? 'Superseded revision' : 'Out of date'}
          />
        )}
      </Stack>
      {g && e.stale && e.staleReason === 'EVIDENCE_CHANGED' && (
        <Typography variant="body2" role="status">Evidence changed since this explanation was generated.</Typography>
      )}
      {g && (
        <>
          <Typography variant="subtitle2" component="h3">AI-generated summary</Typography>
          <Typography variant="body2" sx={{ mb: 1 }}>{e.summary}</Typography>
          {(e.findings ?? []).map((f, i) => (
            <Box key={`${f.type}-${i}`} sx={{ mb: 1.5 }}>
              <Stack direction="row" spacing={1} alignItems="center" flexWrap="wrap">
                <Chip size="small" variant="outlined" label={PRIORITY[f.priority] ?? f.priority} />
                <Typography variant="subtitle2" component="h3">{humanize(f.type)}</Typography>
                {f.evidenceRefs.map((r) => (
                  <Chip key={r} size="small" label={r} component="button" clickable onClick={() => jumpTo(r)} aria-label={`Go to evidence ${r}`} />
                ))}
              </Stack>
              <Typography variant="body2" sx={{ mt: 0.5 }}>
                <strong>Fact (system-rendered, not AI):</strong> {f.fact}
              </Typography>
              {f.note && <Typography variant="body2"><strong>AI note:</strong> {f.note}</Typography>}
            </Box>
          ))}
          {e.recommendedChecks && e.recommendedChecks.length > 0 && (
            <>
              <Divider sx={{ my: 1 }} />
              <Typography variant="subtitle2" component="h3">Recommended checks (from the authorized list)</Typography>
              <List dense disablePadding>
                {e.recommendedChecks.map((c, i) => (
                  <ListItem key={`${c.code}-${i}`} disableGutters sx={{ display: 'list-item', ml: 2 }}>
                    {c.text}{c.note ? ` (AI note: ${c.note})` : ''}
                  </ListItem>
                ))}
              </List>
            </>
          )}
          {e.limitations && e.limitations.length > 0 && (
            <>
              <Typography variant="subtitle2" component="h3" sx={{ mt: 1 }}>Limitations</Typography>
              <List dense disablePadding>
                {e.limitations.map((l) => <ListItem key={l.code} disableGutters sx={{ display: 'list-item', ml: 2 }}>{l.text}</ListItem>)}
              </List>
            </>
          )}
        </>
      )}
      {e.status === 'WITHHELD' && (
        <Verdict
          icon={<RemoveCircleOutlineIcon color="disabled" aria-hidden />}
          label="Withheld"
          detail={`The AI explanation was withheld because it failed automatic checks (${e.reasons.map(humanize).join(', ') || 'no detail'}). No generated text is shown; the evidence summary above remains.`}
        />
      )}
      {e.status === 'UNAVAILABLE' && (
        <Verdict
          icon={<RemoveCircleOutlineIcon color="disabled" aria-hidden />}
          label="Unavailable"
          detail={`The AI explanation is unavailable (${e.reasons.map(humanize).join(', ') || 'no detail'}). The evidence summary above remains.`}
        />
      )}
      {actions}
    </SignalFrame>
  );
}
