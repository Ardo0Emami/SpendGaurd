import { Box, List, ListItem, Typography } from '@mui/material';
import SendIcon from '@mui/icons-material/Send';
import SwapHorizIcon from '@mui/icons-material/SwapHoriz';
import GavelIcon from '@mui/icons-material/Gavel';
import ChatBubbleOutlineIcon from '@mui/icons-material/ChatBubbleOutline';
import { EmptyState, ErrorState, LoadingState } from '@/shared/ui/states';
import type { HistoryItem } from '@/shared/api/types';
import { formatTimestamp } from '@/shared/lib/dates';
import { humanize } from '@/shared/lib/text';
import { expenseStatusLabel } from '@/shared/ui/StatusChip';
import { policyLabel, mlLabel } from '@/entities/assessment/SignalPanels';
import { useGetHistoryQuery } from './api';

function describe(i: HistoryItem): { icon: React.ReactElement; text: string } {
  switch (i.kind) {
    case 'REVISION_SUBMITTED': return { icon: <SendIcon fontSize="small" aria-hidden />, text: `Revision ${i.revisionNo} submitted` };
    case 'STATUS_CHANGED': return { icon: <SwapHorizIcon fontSize="small" aria-hidden />, text: `Status changed${i.fromStatus ? ` from ${expenseStatusLabel(i.fromStatus)}` : ''} to ${expenseStatusLabel(i.toStatus ?? '')}` };
    case 'DECISION': return { icon: <GavelIcon fontSize="small" aria-hidden />, text: `Decision: ${humanize(i.decision ?? 'unknown')} (revision ${i.revisionNo})` };
    default: return { icon: <ChatBubbleOutlineIcon fontSize="small" aria-hidden />, text: `Message (revision ${i.revisionNo})` };
  }
}

export function WorkflowHistoryTimeline({ items, timeZone }: { items: HistoryItem[]; timeZone?: string }) {
  if (items.length === 0) return <EmptyState title="No history yet" />;
  return (
    <List aria-label="Workflow history" disablePadding>
      {items.map((i, idx) => {
        const d = describe(i);
        const s = i.assessmentSummary;
        return (
          <ListItem key={`${i.occurredAt}-${idx}`} divider sx={{ display: 'block' }}>
            <Box sx={{ display: 'flex', gap: 1, alignItems: 'center' }}>
              {d.icon}<Typography variant="body2" sx={{ fontWeight: 600 }}>{d.text}</Typography>
              <Typography variant="caption" color="text.secondary">{formatTimestamp(i.occurredAt, timeZone)}{i.actor ? ` · ${i.actor.displayName}` : ''}</Typography>
            </Box>
            {i.reason && <Typography variant="body2">Reason: {i.reason}</Typography>}
            {i.message && <Typography variant="body2">Message: {i.message}</Typography>}
            {s && (
              <Typography variant="caption" component="p" color="text.secondary">
                Assessment summary - Policy: {policyLabel(s.policy ? { overall: s.policy.overall as 'VIOLATION', incomplete: s.policy.incomplete, reasons: [] } : null)}
                {s.duplicate ? `; Duplicate: ${s.duplicate.status === 'POSSIBLE_DUPLICATE' ? 'Possible duplicate' : 'No match'}` : ''}
                {s.ml ? `; ML: ${mlLabel(s.ml)}` : ''}
              </Typography>
            )}
          </ListItem>
        );
      })}
    </List>
  );
}

/** Workflow history (D12 read model 1). The employee variant contains no duplicate, ML or explanation content; the UI never asks for it. */
export function HistoryPanel({ tenantId, expenseId, timeZone }: { tenantId: string; expenseId: string; timeZone?: string }) {
  const q = useGetHistoryQuery({ tenantId, expenseId });
  if (q.isLoading) return <LoadingState label="Loading history" />;
  if (q.error) return <ErrorState error={q.error} onRetry={q.refetch} />;
  return <WorkflowHistoryTimeline items={q.data?.items ?? []} timeZone={timeZone} />;
}
