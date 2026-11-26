import { useEffect, useRef, type ReactNode } from 'react';
import { Breadcrumbs, Link as MuiLink, Stack, Typography } from '@mui/material';
import { Link } from 'react-router-dom';

export interface Crumb { label: string; to?: string }

export function PageHeader({ title, crumbs, actions }: { title: string; crumbs?: Crumb[]; actions?: ReactNode }) {
  const ref = useRef<HTMLHeadingElement>(null);
  // Route change: focus moves to the h1 (doc 11 section 12).
  useEffect(() => { ref.current?.focus({ preventScroll: true }); }, []);
  return (
    <Stack sx={{ mb: 2 }} spacing={0.5}>
      {crumbs && crumbs.length > 0 && (
        <Breadcrumbs aria-label="Breadcrumb">
          {crumbs.map((c) => c.to
            ? <MuiLink key={c.label} component={Link} to={c.to} underline="hover" color="inherit">{c.label}</MuiLink>
            : <Typography key={c.label} color="text.primary">{c.label}</Typography>)}
        </Breadcrumbs>
      )}
      <Stack direction="row" justifyContent="space-between" alignItems="center" flexWrap="wrap" gap={1}>
        <Typography variant="h4" component="h1" ref={ref} tabIndex={-1} sx={{ outline: 'none' }}>{title}</Typography>
        {actions && <Stack direction="row" spacing={1}>{actions}</Stack>}
      </Stack>
    </Stack>
  );
}
