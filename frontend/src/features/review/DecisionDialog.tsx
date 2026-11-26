import { useEffect, useRef, useState } from 'react';
import {
  Alert, AlertTitle, Button, Checkbox, CircularProgress, Dialog, DialogActions, DialogContent, DialogTitle, FormControl, FormControlLabel, FormGroup,
  FormLabel, Radio, RadioGroup, TextField, Typography,
} from '@mui/material';
import WarningAmberIcon from '@mui/icons-material/WarningAmber';
import { ErrorState, LoadingState } from '@/shared/ui/states';
import { asApiError, messageFor } from '@/shared/api/problems';
import type { AckCode, ApiError, AssessmentBundle, Decision, DecisionType, Expense } from '@/shared/api/types';
import { ackLabel, requiredAcks } from '@/entities/assessment/logic';
import { mlLabel, policyLabel } from '@/entities/assessment/SignalPanels';
import { MoneyText } from '@/shared/ui/MoneyText';
import { useDecideMutation, useGetBundleQuery } from './api';

const MAX_REASON = 2000;
const CONFIRM_LABEL: Record<DecisionType, string> = { APPROVE: 'Confirm approval', REJECT: 'Confirm rejection', REQUEST_CLARIFICATION: 'Send clarification request' };

function summarize(b: AssessmentBundle | undefined): Record<string, string> {
  if (!b) return {};
  return {
    Policy: policyLabel(b.policy),
    Duplicate: b.duplicate ? (b.duplicate.status === 'POSSIBLE_DUPLICATE' ? 'Possible duplicate' : 'No match') : 'Unavailable',
    'ML risk': mlLabel(b.ml),
  };
}

export interface DecisionDialogProps {
  tenantId: string;
  expense: Expense;
  revisionNo: number;
  /** Only the explanation currently shown AND current (D4); omitted otherwise. */
  viewedExplanationId?: string;
  onClose: () => void;
  onDecided: (d: Decision) => void;
}

/**
 * Decision protocol (D1, D9, D18; Doc/11 section 7.4.2). The evidenceToken is opaque: kept from the bundle the reviewer is looking at,
 * never computed or inspected. Acknowledgements are required only for APPROVE; a reason is required for every decision.
 */
export function DecisionDialog({ tenantId, expense, revisionNo, viewedExplanationId, onClose, onDecided }: DecisionDialogProps) {
  const bundleQ = useGetBundleQuery({ tenantId, expenseId: expense.id, revisionNo });
  const bundle = bundleQ.data;
  const [decide, { isLoading }] = useDecideMutation();

  const [decision, setDecision] = useState<DecisionType | ''>('');
  const [reason, setReason] = useState('');
  const [acks, setAcks] = useState<Set<AckCode>>(new Set());
  const [serverRequired, setServerRequired] = useState<AckCode[] | null>(null);
  const [banner, setBanner] = useState<string[] | null>(null);
  const [error, setError] = useState<ApiError | null>(null);

  const prev = useRef<AssessmentBundle | undefined>(undefined);
  // Evidence changed (409 EVIDENCE_CHANGED or a background refetch): clear every acknowledgement, keep the reason, explain what changed.
  useEffect(() => {
    if (!bundle) return;
    const before = prev.current;
    prev.current = bundle;
    if (before && before.evidenceToken !== bundle.evidenceToken) {
      const a = summarize(before);
      const b = summarize(bundle);
      setAcks(new Set());
      setServerRequired(null);
      setBanner(Object.keys(b).filter((k) => a[k] !== b[k]).map((k) => `${k}: ${a[k]} changed to ${b[k]}`));
    }
  }, [bundle]);

  const required: AckCode[] = bundle ? (serverRequired ?? requiredAcks(bundle)) : [];
  const trimmed = reason.trim();
  const missing = required.filter((c) => !acks.has(c));
  const approving = decision === 'APPROVE';
  const blockedBy = !bundle ? 'Evidence is still loading.' : !decision ? 'Choose a decision.' : !trimmed ? 'Enter a reason.'
    : approving && missing.length > 0 ? 'Acknowledge every listed signal to approve.' : '';

  const onEvidenceChanged = async () => {
    const before = prev.current;
    const r = await bundleQ.refetch();
    if (r.data && before && r.data.evidenceToken === before.evidenceToken) {
      setAcks(new Set()); // token unchanged locally (the refetch already ran): still re-ask
      setServerRequired(null);
      setBanner(['The evidence for this revision was updated.']);
    }
  };

  const confirm = async () => {
    if (!bundle || !decision || blockedBy) return;
    setError(null);
    try {
      const d = await decide({
        tenantId, expenseId: expense.id,
        body: {
          decision, revisionNo, expectedVersion: expense.version, evidenceToken: bundle.evidenceToken, reason: trimmed,
          ...(viewedExplanationId ? { viewedExplanationId } : {}),
          ...(approving ? { acknowledgedSignals: required.filter((c) => acks.has(c)) } : {}),
        },
      }).unwrap();
      onDecided(d);
    } catch (e) {
      const err = asApiError(e);
      if (err.code === 'EVIDENCE_CHANGED') { await onEvidenceChanged(); return; }
      if (err.code === 'ACKNOWLEDGEMENT_REQUIRED' && Array.isArray(err.extra.requiredAcknowledgements)) setServerRequired(err.extra.requiredAcknowledgements as AckCode[]);
      setError(err);
    }
  };

  const reasonError = error?.errors?.find((x) => x.field === 'reason');
  const generalError = error && !(error.code === 'VALIDATION_FAILED' && reasonError && error.errors?.length === 1) ? error : null;

  return (
    <Dialog open onClose={isLoading ? undefined : onClose} aria-labelledby="decision-title" fullWidth maxWidth="sm" disableRestoreFocus>
      <DialogTitle id="decision-title">
        Record decision · Revision {revisionNo} · <MoneyText value={expense.currentRevision.amount} />
      </DialogTitle>
      <DialogContent>
        {bundleQ.isLoading && <LoadingState label="Loading current evidence" />}
        {bundleQ.error && !bundle && <ErrorState error={bundleQ.error} onRetry={bundleQ.refetch} title="The current evidence could not be loaded" />}
        {banner && (
          <Alert severity="warning" icon={<WarningAmberIcon aria-hidden />} role="alert" sx={{ mb: 2 }} data-testid="evidence-changed">
            <AlertTitle>Evidence changed</AlertTitle>
            Evidence changed while you were deciding. Review the updated evidence and confirm again.
            {banner.length > 0 && <ul>{banner.map((l) => <li key={l}>{l}</li>)}</ul>}
          </Alert>
        )}
        {bundle && (
          <>
            <FormControl sx={{ mb: 2 }} required>
              <FormLabel id="decision-label">Decision (required)</FormLabel>
              <RadioGroup aria-labelledby="decision-label" value={decision} onChange={(e) => setDecision(e.target.value as DecisionType)}>
                <FormControlLabel value="APPROVE" control={<Radio />} label="Approve" />
                <FormControlLabel value="REJECT" control={<Radio />} label="Reject" />
                <FormControlLabel value="REQUEST_CLARIFICATION" control={<Radio />} label="Request clarification" />
              </RadioGroup>
            </FormControl>

            {required.length > 0 && (
              <FormControl component="fieldset" sx={{ mb: 2 }} disabled={!approving}>
                <FormLabel component="legend" sx={{ '&.Mui-disabled': { color: 'text.secondary' } }}>Signals requiring acknowledgement before approval</FormLabel>
                <FormGroup>
                  {required.map((c) => (
                    <FormControlLabel
                      key={c}
                      label={ackLabel(c, bundle)}
                      control={<Checkbox checked={acks.has(c)} onChange={(e) => setAcks((s) => { const n = new Set(s); if (e.target.checked) n.add(c); else n.delete(c); return n; })} />}
                    />
                  ))}
                </FormGroup>
                {!approving && <Typography variant="caption">Acknowledgements are only needed to approve.</Typography>}
              </FormControl>
            )}

            <TextField
              id="field-reason"
              label="Reason / rationale"
              required
              multiline
              minRows={3}
              fullWidth
              value={reason}
              onChange={(e) => setReason(e.target.value)}
              error={!!reasonError}
              helperText={`${reasonError?.message ?? 'Required for every decision.'} ${reason.length}/${MAX_REASON}`}
              slotProps={{ htmlInput: { maxLength: MAX_REASON } }}
            />
            <Typography variant="caption" component="p" sx={{ mt: 1 }}>This decision is audited. Approve and reject are final for this revision.</Typography>
            {generalError && (
              <Alert severity="error" role="alert" sx={{ mt: 2 }}>
                {error?.code === 'ACKNOWLEDGEMENT_REQUIRED' && Array.isArray(error.extra.missingAcknowledgements)
                  ? `${messageFor(error)} Missing: ${(error.extra.missingAcknowledgements as string[]).join(', ')}.`
                  : messageFor(generalError)}
                {generalError.correlationId && <small> Correlation id: {generalError.correlationId}</small>}
              </Alert>
            )}
          </>
        )}
      </DialogContent>
      <DialogActions sx={{ flexWrap: 'wrap' }}>
        {blockedBy && <Typography id="confirm-hint" variant="caption" sx={{ flexGrow: 1, pl: 2 }}>{blockedBy}</Typography>}
        <Button onClick={onClose} disabled={isLoading}>Cancel</Button>
        <Button
          variant="contained"
          onClick={confirm}
          disabled={!!blockedBy || isLoading}
          aria-describedby={blockedBy ? 'confirm-hint' : undefined}
          startIcon={isLoading ? <CircularProgress size={16} aria-hidden /> : undefined}
        >
          {decision ? CONFIRM_LABEL[decision] : 'Confirm'}
        </Button>
      </DialogActions>
    </Dialog>
  );
}
