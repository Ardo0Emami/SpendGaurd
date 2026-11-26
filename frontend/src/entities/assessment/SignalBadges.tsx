import { Stack } from '@mui/material';
import CancelIcon from '@mui/icons-material/Cancel';
import CheckCircleIcon from '@mui/icons-material/CheckCircle';
import HelpOutlineIcon from '@mui/icons-material/HelpOutline';
import ContentCopyIcon from '@mui/icons-material/ContentCopy';
import InfoOutlinedIcon from '@mui/icons-material/InfoOutlined';
import WarningAmberIcon from '@mui/icons-material/WarningAmber';
import HourglassEmptyIcon from '@mui/icons-material/HourglassEmpty';
import RemoveCircleOutlineIcon from '@mui/icons-material/RemoveCircleOutline';
import type { ReviewQueueItem } from '@/shared/api/types';
import { StatusChip } from '@/shared/ui/StatusChip';
import { mlLabel, policyLabel } from './SignalPanels';

/** Compact signal columns of the review queue: three separate badges, each icon + text (never one merged "risk" badge). */
export function SignalBadges({ item }: { item: Pick<ReviewQueueItem, 'policy' | 'duplicate' | 'ml'> }) {
  const p = item.policy;
  const d = item.duplicate;
  const m = item.ml;
  return (
    <Stack spacing={0.5} alignItems="flex-start" data-testid="queue-signals">
      <StatusChip
        label={`Policy: ${policyLabel(p ? { overall: p.overall, incomplete: p.incomplete, reasons: [] } : null)}`}
        icon={p?.overall === 'VIOLATION' ? <CancelIcon /> : p?.overall === 'COMPLIANT' ? <CheckCircleIcon /> : <HelpOutlineIcon />}
        color={p?.overall === 'VIOLATION' ? 'error' : p?.overall === 'COMPLIANT' ? 'success' : 'warning'}
      />
      <StatusChip
        label={`Duplicate: ${d?.status === 'POSSIBLE_DUPLICATE' ? 'Possible duplicate' : d ? 'No match' : 'Unavailable'}`}
        icon={d?.status === 'POSSIBLE_DUPLICATE' ? <WarningAmberIcon /> : d ? <ContentCopyIcon /> : <RemoveCircleOutlineIcon />}
        color={d?.status === 'POSSIBLE_DUPLICATE' ? 'warning' : 'default'}
      />
      <StatusChip
        label={`ML: ${mlLabel(m)}${m?.status === 'SUCCEEDED' && m.score != null ? ` (score ${new Intl.NumberFormat('en', { minimumFractionDigits: 2, maximumFractionDigits: 2 }).format(m.score)})` : ''}`}
        icon={m?.status === 'PENDING' ? <HourglassEmptyIcon /> : m?.status === 'SUCCEEDED' ? (m.riskLevel === 'ELEVATED' ? <WarningAmberIcon /> : <InfoOutlinedIcon />) : <RemoveCircleOutlineIcon />}
        color={m?.status === 'SUCCEEDED' && m.riskLevel === 'ELEVATED' ? 'warning' : m?.status === 'SUCCEEDED' ? 'info' : 'default'}
      />
    </Stack>
  );
}
