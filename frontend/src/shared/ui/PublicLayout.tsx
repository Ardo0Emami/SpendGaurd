import type { ReactNode } from 'react';
import { Box, Container, Paper, Typography } from '@mui/material';
import { PageHeader } from './PageHeader';
import { LiveRegion } from './LiveRegion';

/** Layout for public pages (login, bootstrap, invitation landing, credential reset). */
export function PublicLayout({ title, children }: { title: string; children: ReactNode }) {
  return (
    <Box component="main" id="main" sx={{ minHeight: '100vh', display: 'flex', alignItems: 'center', bgcolor: 'background.default' }}>
      <Container maxWidth="sm">
        <Typography variant="overline" component="p" color="text.secondary">SpendGuard AI</Typography>
        <Paper sx={{ p: 3 }}>
          <PageHeader title={title} />
          {children}
        </Paper>
      </Container>
      <LiveRegion />
    </Box>
  );
}
