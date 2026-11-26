import { useState } from 'react';
import { useForm } from 'react-hook-form';
import { zodResolver } from '@hookform/resolvers/zod';
import { z } from 'zod';
import { Alert, Button, Dialog, DialogActions, DialogContent, DialogTitle, Paper, Table, TableBody, TableCell, TableContainer, TableHead, TableRow, TextField } from '@mui/material';
import { PageHeader } from '@/shared/ui/PageHeader';
import { EmptyState, ErrorState, LoadingState } from '@/shared/ui/states';
import { EntityStatusChip } from '@/shared/ui/StatusChip';
import { FormDialog } from '@/shared/ui/FormDialog';
import { ConfirmDialog } from '@/shared/ui/ConfirmDialog';
import { KeyValues } from '@/shared/ui/KeyValues';
import { asApiError } from '@/shared/api/problems';
import type { ApiError, ModelVersion } from '@/shared/api/types';
import { useActivateModelMutation, useListModelsQuery, useRegisterModelMutation, useRetireModelMutation } from './api';

const schema = z.object({
  version: z.string().trim().min(1, 'Enter the model version name'),
  sha256: z.string().trim().regex(/^[a-fA-F0-9]{64}$/, 'Enter the 64-character SHA-256 hex digest'),
  threshold: z.string().trim().regex(/^(0(\.\d+)?|1(\.0+)?)$/, 'Enter a threshold between 0 and 1'),
  featureSchemaVersion: z.string().trim().min(1, 'Enter the feature schema version'),
  artifactUri: z.string().trim().min(1, 'Enter the artifact URI'),
  metadata: z.string().trim().refine((s) => { try { return typeof JSON.parse(s || '{}') === 'object'; } catch { return false; } }, 'Enter valid JSON'),
});
type Values = z.infer<typeof schema>;

const concurrency = (m: ModelVersion) => m.rowVersion ?? m.version; // ambiguity: see README (opaque token name for models)

export default function ModelVersionsPage() {
  const { data, isLoading, error, refetch } = useListModelsQuery();
  const [register_, reg] = useRegisterModelMutation();
  const [activate, act] = useActivateModelMutation();
  const [retire, ret] = useRetireModelMutation();
  const [open, setOpen] = useState(false);
  const [err, setErr] = useState<ApiError | null>(null);
  const [target, setTarget] = useState<{ m: ModelVersion; kind: 'activate' | 'retire' } | null>(null);
  const [detail, setDetail] = useState<ModelVersion | null>(null);
  const { register, handleSubmit, reset, formState: { errors } } = useForm<Values>({ resolver: zodResolver(schema), defaultValues: { metadata: '{}' } });

  const onSubmit = handleSubmit(async (v) => {
    setErr(null);
    try {
      await register_({
        version: v.version, sha256: v.sha256.toLowerCase(), threshold: JSON.parse(v.threshold) as number,
        featureSchemaVersion: v.featureSchemaVersion, artifactUri: v.artifactUri, metadata: JSON.parse(v.metadata || '{}') as Record<string, unknown>,
      }).unwrap();
      setOpen(false);
      reset();
    } catch (e) { setErr(asApiError(e)); }
  });

  return (
    <>
      <PageHeader title="Model versions" actions={<Button variant="contained" onClick={() => { setErr(null); setOpen(true); }}>Register model</Button>} />
      {isLoading && <LoadingState label="Loading model versions" />}
      {error && <ErrorState error={error} onRetry={refetch} />}
      {data && (data.length === 0 ? <EmptyState title="No model versions registered" hint="Until one is activated, new expenses get no ML risk score (shown as unavailable)." /> : (
        <Paper>
          <TableContainer>
            <Table size="small" aria-label="Model versions">
              <TableHead><TableRow>{['Version', 'SHA-256', 'Threshold', 'Feature schema', 'Status', 'Actions'].map((h) => <TableCell key={h} scope="col">{h}</TableCell>)}</TableRow></TableHead>
              <TableBody>
                {data.map((m) => (
                  <TableRow key={m.id}>
                    <TableCell>{m.version}</TableCell>
                    <TableCell><code title={m.sha256}>{m.sha256.slice(0, 12)}</code></TableCell>
                    <TableCell>{String(m.threshold)}</TableCell>
                    <TableCell>{m.featureSchemaVersion}</TableCell>
                    <TableCell><EntityStatusChip status={m.status} /></TableCell>
                    <TableCell>
                      <Button size="small" onClick={() => setDetail(m)}>Details</Button>
                      {m.status !== 'ACTIVE' && m.status !== 'RETIRED' && <Button size="small" onClick={() => setTarget({ m, kind: 'activate' })}>Activate</Button>}
                      {m.status !== 'RETIRED' && <Button size="small" color="warning" onClick={() => setTarget({ m, kind: 'retire' })}>Retire</Button>}
                    </TableCell>
                  </TableRow>
                ))}
              </TableBody>
            </Table>
          </TableContainer>
        </Paper>
      ))}
      <FormDialog open={open} title="Register model version" submitLabel="Register" onClose={() => setOpen(false)} onSubmit={onSubmit} busy={reg.isLoading} error={err} maxWidth="md">
        <TextField id="field-version" label="Version" required {...register('version')} error={!!errors.version} helperText={errors.version?.message} />
        <TextField id="field-sha256" label="SHA-256" required {...register('sha256')} error={!!errors.sha256} helperText={errors.sha256?.message} />
        <TextField id="field-threshold" label="Threshold" required inputMode="decimal" {...register('threshold')} error={!!errors.threshold} helperText={errors.threshold?.message} />
        <TextField id="field-featureSchemaVersion" label="Feature schema version" required {...register('featureSchemaVersion')} error={!!errors.featureSchemaVersion} helperText={errors.featureSchemaVersion?.message} />
        <TextField id="field-artifactUri" label="Artifact URI" required {...register('artifactUri')} error={!!errors.artifactUri} helperText={errors.artifactUri?.message} />
        <TextField id="field-metadata" label="Metadata (JSON)" multiline minRows={3} {...register('metadata')} error={!!errors.metadata} helperText={errors.metadata?.message} />
      </FormDialog>
      {target && (
        <ConfirmDialog
          open
          title={target.kind === 'activate' ? `Activate ${target.m.version}?` : `Retire ${target.m.version}?`}
          confirmLabel={target.kind === 'activate' ? 'Activate' : 'Retire'}
          busy={act.isLoading || ret.isLoading}
          error={act.error ?? ret.error}
          onClose={() => setTarget(null)}
          onConfirm={async () => {
            try {
              const a = { id: target.m.id, expectedVersion: concurrency(target.m) };
              if (target.kind === 'activate') await activate(a).unwrap(); else await retire(a).unwrap();
              setTarget(null);
            } catch { /* shown in dialog */ }
          }}
        >
          <Alert severity="info">
            {target.kind === 'activate'
              ? 'Affects new inference only. The previous active model is retired; historical assessments are unchanged. The artifact is verified first.'
              : 'Historical assessments are unchanged.'}
          </Alert>
        </ConfirmDialog>
      )}
      <Dialog open={!!detail} onClose={() => setDetail(null)} aria-labelledby="model-detail" fullWidth maxWidth="sm">
        <DialogTitle id="model-detail">{detail?.version}</DialogTitle>
        <DialogContent>
          <Alert severity="warning" sx={{ mb: 1 }}>Evaluation metrics, where present, are measured on SYNTHETIC data.</Alert>
          <KeyValues data={detail ? { sha256: detail.sha256, threshold: detail.threshold, featureSchemaVersion: detail.featureSchemaVersion, status: detail.status, ...(detail.metadata ?? {}) } : null} />
        </DialogContent>
        <DialogActions><Button onClick={() => setDetail(null)}>Close</Button></DialogActions>
      </Dialog>
    </>
  );
}
