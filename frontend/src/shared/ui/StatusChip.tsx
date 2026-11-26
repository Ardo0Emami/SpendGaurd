import type { ReactElement } from 'react';
import { Chip, type ChipProps } from '@mui/material';
import EditNoteIcon from '@mui/icons-material/EditNote';
import SendIcon from '@mui/icons-material/Send';
import HelpOutlineIcon from '@mui/icons-material/HelpOutline';
import CheckCircleIcon from '@mui/icons-material/CheckCircle';
import CancelIcon from '@mui/icons-material/Cancel';
import PauseCircleOutlineIcon from '@mui/icons-material/PauseCircleOutline';
import MailOutlineIcon from '@mui/icons-material/MailOutline';
import BlockIcon from '@mui/icons-material/Block';

/** Status is always icon + text (+ colour); colour alone is never the carrier (AC-12.5). */
export function StatusChip({ label, icon, color = 'default' }: { label: string; icon: ReactElement; color?: ChipProps['color'] }) {
  return <Chip size="small" variant="outlined" color={color} icon={icon} label={label} />;
}

type Def = { label: string; icon: ReactElement; color: ChipProps['color'] };
const EXPENSE: Record<string, Def> = {
  DRAFT: { label: 'Draft', icon: <EditNoteIcon />, color: 'default' },
  SUBMITTED: { label: 'Submitted', icon: <SendIcon />, color: 'info' },
  NEEDS_CLARIFICATION: { label: 'Needs clarification', icon: <HelpOutlineIcon />, color: 'warning' },
  APPROVED: { label: 'Approved', icon: <CheckCircleIcon />, color: 'success' },
  REJECTED: { label: 'Rejected', icon: <CancelIcon />, color: 'error' },
};
export const EXPENSE_STATUSES = Object.keys(EXPENSE);
export const expenseStatusLabel = (s: string): string => EXPENSE[s]?.label ?? 'Unknown';

export function ExpenseStatusChip({ status }: { status: string }) {
  const s = EXPENSE[status];
  return s ? <StatusChip {...s} /> : <StatusChip label="Unknown" icon={<HelpOutlineIcon />} />;
}

const GENERIC: Record<string, Def> = {
  ACTIVE: { label: 'Active', icon: <CheckCircleIcon />, color: 'success' },
  SUSPENDED: { label: 'Suspended', icon: <PauseCircleOutlineIcon />, color: 'warning' },
  INVITED: { label: 'Invited', icon: <MailOutlineIcon />, color: 'info' },
  DEACTIVATED: { label: 'Deactivated', icon: <BlockIcon />, color: 'default' },
  REGISTERED: { label: 'Registered', icon: <EditNoteIcon />, color: 'info' },
  RETIRED: { label: 'Retired', icon: <BlockIcon />, color: 'default' },
  PUBLISHED: { label: 'Published', icon: <CheckCircleIcon />, color: 'success' },
  DRAFT: { label: 'Draft', icon: <EditNoteIcon />, color: 'default' },
};
export function EntityStatusChip({ status }: { status: string }) {
  const s = GENERIC[status];
  return s ? <StatusChip {...s} /> : <StatusChip label={status.replace(/_/g, ' ').toLowerCase()} icon={<HelpOutlineIcon />} />;
}
