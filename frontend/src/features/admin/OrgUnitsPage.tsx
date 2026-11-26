import { useMemo, useState } from 'react';
import { Box, Button, List, ListItem, Paper, TextField, Typography } from '@mui/material';
import { PageHeader } from '@/shared/ui/PageHeader';
import { EmptyState, ErrorState, LoadingState } from '@/shared/ui/states';
import { FormDialog } from '@/shared/ui/FormDialog';
import { ConfirmDialog } from '@/shared/ui/ConfirmDialog';
import { asApiError } from '@/shared/api/problems';
import type { ApiError, OrgUnit } from '@/shared/api/types';
import { useTenant } from '@/entities/tenant/context';
import { useCreateOrgUnitMutation, useDeleteOrgUnitMutation, useListOrgUnitsQuery, useUpdateOrgUnitMutation } from './api';

interface Node extends OrgUnit { kids: Node[] }

function buildTree(units: OrgUnit[]): Node[] {
  const byId = new Map(units.map((u) => [u.id, { ...u, kids: [] as Node[] }]));
  const roots: Node[] = [];
  for (const n of byId.values()) {
    const p = n.parentId ? byId.get(n.parentId) : undefined;
    (p ? p.kids : roots).push(n);
  }
  return roots;
}

const descendants = (n: Node): Set<string> => new Set([n.id, ...n.kids.flatMap((k) => [...descendants(k)])]);

type Dlg = { kind: 'create'; parentId: string | null } | { kind: 'edit'; node: Node } | { kind: 'delete'; node: Node } | null;

export default function OrgUnitsPage() {
  const { tenantId } = useTenant();
  const { data, isLoading, error, refetch } = useListOrgUnitsQuery(tenantId);
  const [create, c] = useCreateOrgUnitMutation();
  const [update, u] = useUpdateOrgUnitMutation();
  const [del, d] = useDeleteOrgUnitMutation();
  const [dlg, setDlg] = useState<Dlg>(null);
  const [name, setName] = useState('');
  const [parentId, setParentId] = useState('');
  const [err, setErr] = useState<ApiError | null>(null);
  const tree = useMemo(() => buildTree(data ?? []), [data]);
  const flat = useMemo(() => { const out: Node[] = []; const walk = (ns: Node[]) => ns.forEach((n) => { out.push(n); walk(n.kids); }); walk(tree); return out; }, [tree]);

  const open = (x: Dlg) => {
    setErr(null);
    if (x?.kind === 'create') { setName(''); setParentId(x.parentId ?? ''); }
    if (x?.kind === 'edit') { setName(x.node.name); setParentId(x.node.parentId ?? ''); }
    setDlg(x);
  };
  const forbidden = dlg?.kind === 'edit' ? descendants(dlg.node) : new Set<string>();

  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!dlg || dlg.kind === 'delete') return;
    try {
      if (dlg.kind === 'create') await create({ tenantId, name: name.trim(), parentId: parentId || null }).unwrap();
      else await update({ tenantId, id: dlg.node.id, name: name.trim(), parentId: parentId || null, expectedVersion: dlg.node.version }).unwrap();
      setDlg(null);
    } catch (x) { setErr(asApiError(x)); }
  };

  const renderNodes = (nodes: Node[], depth = 0) => (
    <List disablePadding sx={{ pl: depth ? 3 : 0 }} role={depth ? 'group' : 'tree'} aria-label={depth ? undefined : 'Organisation units'}>
      {nodes.map((n) => (
        <Box key={n.id} component="li" sx={{ listStyle: 'none' }}>
          <ListItem divider secondaryAction={undefined} sx={{ gap: 1, flexWrap: 'wrap' }}>
            <Typography sx={{ flexGrow: 1 }}>{n.name}</Typography>
            <Button size="small" onClick={() => open({ kind: 'create', parentId: n.id })}>Add child</Button>
            <Button size="small" onClick={() => open({ kind: 'edit', node: n })} aria-label={`Rename or move ${n.name}`}>Rename or move</Button>
            <Button size="small" color="error" onClick={() => open({ kind: 'delete', node: n })} aria-label={`Delete ${n.name}`}>Delete</Button>
          </ListItem>
          {n.kids.length > 0 && renderNodes(n.kids, depth + 1)}
        </Box>
      ))}
    </List>
  );

  return (
    <>
      <PageHeader title="Organisation units" actions={<Button variant="contained" onClick={() => open({ kind: 'create', parentId: null })}>Add org unit</Button>} />
      {isLoading && <LoadingState label="Loading org units" />}
      {error && <ErrorState error={error} onRetry={refetch} />}
      {data && (tree.length === 0
        ? <EmptyState title="No org units yet" action={<Button onClick={() => open({ kind: 'create', parentId: null })}>Add the first unit</Button>} />
        : <Paper sx={{ p: 1 }}>{renderNodes(tree)}</Paper>)}
      <FormDialog
        open={dlg?.kind === 'create' || dlg?.kind === 'edit'}
        title={dlg?.kind === 'edit' ? 'Rename or move org unit' : 'Add org unit'}
        submitLabel="Save"
        onClose={() => setDlg(null)}
        onSubmit={submit}
        busy={c.isLoading || u.isLoading}
        error={err}
      >
        <TextField id="field-name" label="Name" required value={name} onChange={(e) => setName(e.target.value)} />
        <TextField id="field-parentId" select label="Parent unit" value={parentId} onChange={(e) => setParentId(e.target.value)} slotProps={{ select: { native: true }, inputLabel: { shrink: true } }}>
          <option value="">None (top level)</option>
          {flat.filter((n) => !forbidden.has(n.id)).map((n) => <option key={n.id} value={n.id}>{n.name}</option>)}
        </TextField>
      </FormDialog>
      {dlg?.kind === 'delete' && (
        <ConfirmDialog
          open
          title={`Delete ${dlg.node.name}?`}
          confirmLabel="Delete"
          destructive
          busy={d.isLoading}
          error={err}
          onClose={() => setDlg(null)}
          onConfirm={async () => { try { await del({ tenantId, id: dlg.node.id }).unwrap(); setDlg(null); } catch (x) { setErr(asApiError(x)); } }}
        >
          A unit with members or sub-units cannot be deleted.
        </ConfirmDialog>
      )}
    </>
  );
}
