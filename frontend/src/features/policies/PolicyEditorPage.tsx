import { useEffect, useMemo, useState } from 'react';
import { useBlocker, useParams, useSearchParams } from 'react-router-dom';
import { Alert, Box, Button, List, ListItem, ListItemButton, ListItemText, Paper, Stack, Table, TableBody, TableCell, TableContainer, TableHead, TableRow, TextField, Typography } from '@mui/material';
import LockIcon from '@mui/icons-material/Lock';
import EditNoteIcon from '@mui/icons-material/EditNote';
import { PageHeader } from '@/shared/ui/PageHeader';
import { EmptyState, ErrorState, LoadingState } from '@/shared/ui/states';
import { EntityStatusChip } from '@/shared/ui/StatusChip';
import { FormDialog } from '@/shared/ui/FormDialog';
import { ConfirmDialog } from '@/shared/ui/ConfirmDialog';
import { FormErrorSummary } from '@/shared/ui/FormErrors';
import { MoneyText } from '@/shared/ui/MoneyText';
import { asApiError } from '@/shared/api/problems';
import type { ApiError, PolicyVersion, PolicyVersionSummary, Rule } from '@/shared/api/types';
import { useHasRole, useTenant } from '@/entities/tenant/context';
import { todayIso } from '@/shared/lib/dates';
import {
  useCreateDraftMutation, useDeleteDraftMutation, useGetPolicyQuery, useGetPolicyVersionQuery, useListCategoriesQuery, useListEmployeeRolesQuery,
  useListOrgUnitsQuery, usePublishVersionMutation, useSaveDraftMutation,
} from '@/features/admin/api';
import { RuleDialog } from './RuleDialog';

const label = (v: PolicyVersionSummary, i: number) => `Version ${v.versionNo ?? i + 1}`;
const publisher = (p: PolicyVersionSummary['publishedBy']) => (typeof p === 'string' ? p : (p?.displayName ?? ''));

export default function PolicyEditorPage() {
  const { tenantId, timeZone } = useTenant();
  const { policyId = '' } = useParams();
  const canEdit = useHasRole('TENANT_ADMIN');
  const [sp, setSp] = useSearchParams();
  const policy = useGetPolicyQuery({ tenantId, policyId });
  const [createDraft, cd] = useCreateDraftMutation();
  const [newDraftOpen, setNewDraftOpen] = useState(false);
  const [effective, setEffective] = useState('');
  const [err, setErr] = useState<ApiError | null>(null);

  const versions = useMemo(() => [...(policy.data?.versions ?? [])].sort((a, b) => b.effectiveFrom.localeCompare(a.effectiveFrom)), [policy.data]);
  const selectedId = sp.get('version') ?? versions.find((v) => v.status === 'DRAFT')?.id ?? versions[0]?.id;
  const hasDraft = versions.some((v) => v.status === 'DRAFT');

  if (policy.isLoading) return <LoadingState label="Loading policy" />;
  if (policy.error || !policy.data) return <ErrorState error={policy.error} onRetry={policy.refetch} />;

  const startDraft = async (e: React.FormEvent) => {
    e.preventDefault();
    setErr(null);
    try {
      const copyFromVersionId = selectedId && versions.find((v) => v.id === selectedId)?.status === 'PUBLISHED' ? selectedId : undefined;
      const d = await createDraft({ tenantId, policyId, effectiveFrom: effective, copyFromVersionId }).unwrap();
      setNewDraftOpen(false);
      setSp({ version: d.id });
    } catch (x) { setErr(asApiError(x)); }
  };

  return (
    <>
      <PageHeader
        title={policy.data.name}
        crumbs={[{ label: 'Policies', to: `/t/${tenantId}/admin/policies` }, { label: policy.data.name }]}
        actions={canEdit ? (
          <Button variant="outlined" disabled={hasDraft} onClick={() => { setErr(null); setEffective(todayIso()); setNewDraftOpen(true); }}>
            {selectedId && versions.find((v) => v.id === selectedId)?.status === 'PUBLISHED' ? 'New draft from this version' : 'New draft'}
          </Button>
        ) : undefined}
      />
      {hasDraft && canEdit && <Alert severity="info" sx={{ mb: 2 }}>This policy already has an open draft. Publish or delete it before creating another.</Alert>}
      <Stack direction={{ xs: 'column', md: 'row' }} spacing={2} alignItems="flex-start">
        <Paper sx={{ width: { xs: '100%', md: 280 }, flexShrink: 0 }} component="nav" aria-label="Version timeline">
          <Typography variant="subtitle1" component="h2" sx={{ p: 2, pb: 0 }}>Version timeline</Typography>
          {versions.length === 0 ? <EmptyState title="No versions yet" /> : (
            <List>
              {versions.map((v, i) => (
                <ListItem key={v.id} disablePadding>
                <ListItemButton selected={v.id === selectedId} onClick={() => setSp({ version: v.id })} aria-current={v.id === selectedId ? 'true' : undefined}>
                  <ListItemText
                    primary={<>{label(v, versions.length - 1 - i)} <EntityStatusChip status={v.status} /></>}
                    secondary={<>
                      {v.status === 'PUBLISHED' ? <LockIcon fontSize="inherit" aria-hidden /> : <EditNoteIcon fontSize="inherit" aria-hidden />}{' '}
                      Effective {v.effectiveFrom}{v.status === 'PUBLISHED' ? ` · Immutable${v.publishedAt ? `, published ${v.publishedAt.slice(0, 10)}` : ''}${publisher(v.publishedBy) ? ` by ${publisher(v.publishedBy)}` : ''}` : ''}
                    </>}
                    slotProps={{ primary: { component: 'div' }, secondary: { component: 'div' } }}
                  />
                </ListItemButton>
                </ListItem>
              ))}
            </List>
          )}
        </Paper>
        <Box sx={{ flexGrow: 1, minWidth: 0, width: '100%' }}>
          {selectedId ? <VersionPane key={selectedId} tenantId={tenantId} policyId={policyId} versionId={selectedId} canEdit={canEdit} timeZone={timeZone} laterExists={(eff) => versions.some((v) => v.status === 'PUBLISHED' && v.effectiveFrom > eff)} /> : <EmptyState title="Select or create a version" />}
        </Box>
      </Stack>
      <FormDialog open={newDraftOpen} title="New draft version" submitLabel="Create draft" onClose={() => setNewDraftOpen(false)} onSubmit={startDraft} busy={cd.isLoading} error={err}>
        <TextField
          id="field-effectiveFrom"
          label="Effective from"
          type="date"
          required
          value={effective}
          onChange={(e) => setEffective(e.target.value)}
          slotProps={{ inputLabel: { shrink: true } }}
          helperText={`Applies to the transaction date${timeZone ? `, tenant time zone ${timeZone}` : ''}. Must be after the latest published version.`}
        />
      </FormDialog>
    </>
  );
}

function VersionPane({ tenantId, policyId, versionId, canEdit, timeZone, laterExists }: {
  tenantId: string; policyId: string; versionId: string; canEdit: boolean; timeZone?: string; laterExists: (effectiveFrom: string) => boolean;
}) {
  const q = useGetPolicyVersionQuery({ tenantId, policyId, versionId });
  if (q.isLoading) return <LoadingState label="Loading version" />;
  if (q.error || !q.data) return <ErrorState error={q.error} onRetry={q.refetch} />;
  const editable = canEdit && q.data.status === 'DRAFT';
  return editable
    ? <DraftEditor key={`${q.data.id}:${q.data.version}`} v={q.data} tenantId={tenantId} policyId={policyId} timeZone={timeZone} laterExists={laterExists} />
    : <ReadOnly v={q.data} />;
}

function RulesTable({ rules, actions }: { rules: Rule[]; actions?: (r: Rule, i: number) => React.ReactNode }) {
  const any = (x: string | null) => x ?? 'Any';
  const { tenantId } = useTenant();
  const units = useListOrgUnitsQuery(tenantId);
  return (
    <TableContainer>
      <Table size="small" aria-label="Rules">
        <TableHead>
          <TableRow>{['Category', 'Country', 'Employee role', 'Org unit', 'Limit', ...(actions ? ['Actions'] : [])].map((h) => <TableCell key={h} scope="col">{h}</TableCell>)}</TableRow>
        </TableHead>
        <TableBody>
          {rules.length === 0 && <TableRow><TableCell colSpan={6}><EmptyState title="No rules yet" hint="Add at least one rule before publishing." /></TableCell></TableRow>}
          {rules.map((r, i) => (
            <TableRow key={r.id ?? `new-${i}`}>
              <TableCell>{any(r.category)}</TableCell><TableCell>{any(r.country)}</TableCell><TableCell>{any(r.employeeRole)}</TableCell>
              <TableCell>{r.orgUnitId ? (units.data?.find((u) => u.id === r.orgUnitId)?.name ?? 'Unknown unit') : 'Any'}</TableCell>
              <TableCell><MoneyText value={r.limit} /></TableCell>
              {actions && <TableCell>{actions(r, i)}</TableCell>}
            </TableRow>
          ))}
        </TableBody>
      </Table>
    </TableContainer>
  );
}

function ReadOnly({ v }: { v: PolicyVersion }) {
  return (
    <Paper sx={{ p: 2 }}>
      <Stack direction="row" spacing={1} alignItems="center" sx={{ mb: 1 }}>
        <LockIcon aria-hidden />
        <Typography variant="h6" component="h2">{v.status === 'PUBLISHED' ? 'Published, immutable' : 'Draft (read-only)'} - effective {v.effectiveFrom}</Typography>
      </Stack>
      <RulesTable rules={v.rules} />
    </Paper>
  );
}

function DraftEditor({ v, tenantId, policyId, timeZone, laterExists }: {
  v: PolicyVersion; tenantId: string; policyId: string; timeZone?: string; laterExists: (e: string) => boolean;
}) {
  const [rules, setRules] = useState<Rule[]>(v.rules);
  const [effectiveFrom, setEffectiveFrom] = useState(v.effectiveFrom);
  const [ruleDlg, setRuleDlg] = useState<{ index: number | null } | null>(null);
  const [publishOpen, setPublishOpen] = useState(false);
  const [deleteOpen, setDeleteOpen] = useState(false);
  const [err, setErr] = useState<ApiError | null>(null);
  const [save, s] = useSaveDraftMutation();
  const [publish, p] = usePublishVersionMutation();
  const [del, d] = useDeleteDraftMutation();
  const categories = useListCategoriesQuery({ tenantId, active: true });
  const grades = useListEmployeeRolesQuery(tenantId);
  const units = useListOrgUnitsQuery(tenantId);
  const [, setSp] = useSearchParams();

  const dirty = effectiveFrom !== v.effectiveFrom || JSON.stringify(rules.map(strip)) !== JSON.stringify(v.rules.map(strip));
  const blocker = useBlocker(dirty);
  useEffect(() => {
    if (!dirty) return;
    const h = (e: BeforeUnloadEvent) => { e.preventDefault(); };
    window.addEventListener('beforeunload', h);
    return () => window.removeEventListener('beforeunload', h);
  }, [dirty]);

  const onSave = async () => {
    setErr(null);
    try { await save({ tenantId, policyId, versionId: v.id, effectiveFrom, rules: rules.map(strip), expectedVersion: v.version }).unwrap(); } catch (e) { setErr(asApiError(e)); }
  };

  return (
    <Paper sx={{ p: 2 }}>
      <Typography variant="h6" component="h2">Draft</Typography>
      <FormErrorSummary error={err} />
      <Stack direction={{ xs: 'column', sm: 'row' }} spacing={2} sx={{ my: 2 }} alignItems={{ sm: 'flex-start' }}>
        <TextField
          id="field-effectiveFrom"
          label="Effective from"
          type="date"
          value={effectiveFrom}
          onChange={(e) => setEffectiveFrom(e.target.value)}
          slotProps={{ inputLabel: { shrink: true } }}
          helperText={`Applies to the transaction date${timeZone ? `, tenant time zone ${timeZone}` : ''}.`}
        />
        <Button variant="outlined" onClick={() => setRuleDlg({ index: null })}>Add rule</Button>
        <Button variant="contained" onClick={onSave} disabled={!dirty || s.isLoading}>Save draft</Button>
        <Button variant="contained" color="secondary" onClick={() => { setErr(null); setPublishOpen(true); }} disabled={dirty}>Publish</Button>
        <Button color="error" onClick={() => setDeleteOpen(true)}>Delete draft</Button>
      </Stack>
      {dirty && <Typography variant="body2" role="status">You have unsaved changes. Save the draft before publishing.</Typography>}
      <RulesTable
        rules={rules}
        actions={(_r, i) => (
          <>
            <Button size="small" onClick={() => setRuleDlg({ index: i })} aria-label={`Edit rule ${i + 1}`}>Edit</Button>
            <Button size="small" color="error" onClick={() => setRules(rules.filter((_x, j) => j !== i))} aria-label={`Remove rule ${i + 1}`}>Remove</Button>
          </>
        )}
      />
      {ruleDlg && (
        <RuleDialog
          initial={ruleDlg.index === null ? null : rules[ruleDlg.index] ?? null}
          categories={(categories.data ?? []).map((c) => c.code)}
          grades={grades.data ?? []}
          units={(units.data ?? []).map((u) => ({ id: u.id, name: u.name }))}
          onClose={() => setRuleDlg(null)}
          onSave={(r) => { setRules(ruleDlg.index === null ? [...rules, r] : rules.map((x, j) => (j === ruleDlg.index ? { ...x, ...r } : x))); setRuleDlg(null); }}
        />
      )}
      <ConfirmDialog
        open={publishOpen}
        title="Publish this version?"
        confirmLabel="Publish"
        busy={p.isLoading}
        error={err}
        onClose={() => setPublishOpen(false)}
        onConfirm={async () => {
          setErr(null);
          try { await publish({ tenantId, policyId, versionId: v.id, expectedVersion: v.version }).unwrap(); setPublishOpen(false); } catch (e) { setErr(asApiError(e)); }
        }}
      >
        <Typography>{rules.length} rule(s), effective {effectiveFrom}. Published versions are immutable.</Typography>
        {laterExists(effectiveFrom) && <Alert severity="warning" sx={{ mt: 1 }}>A later version already exists; this version applies only until that one takes effect.</Alert>}
      </ConfirmDialog>
      <ConfirmDialog
        open={deleteOpen}
        title="Delete this draft?"
        confirmLabel="Delete draft"
        destructive
        busy={d.isLoading}
        error={err}
        onClose={() => setDeleteOpen(false)}
        onConfirm={async () => {
          try { await del({ tenantId, policyId, versionId: v.id }).unwrap(); setDeleteOpen(false); setSp({}); } catch (e) { setErr(asApiError(e)); }
        }}
      >
        The draft and its rules are removed. Published versions are not affected.
      </ConfirmDialog>
      <ConfirmDialog
        open={blocker.state === 'blocked'}
        title="Leave without saving?"
        confirmLabel="Leave"
        destructive
        onClose={() => blocker.reset?.()}
        onConfirm={() => blocker.proceed?.()}
      >
        Your unsaved draft changes will be lost.
      </ConfirmDialog>
    </Paper>
  );
}

const strip = (r: Rule) => ({ category: r.category, country: r.country, employeeRole: r.employeeRole, orgUnitId: r.orgUnitId, limit: r.limit });
