import { Box, Button, Stack, Typography } from '@mui/material';
import { useRouteError } from 'react-router-dom';

/** Per-route error boundary: a recovery card that logs nothing sensitive (no payload or body). */
export function RouteError() {
  const err = useRouteError();
  const message = err instanceof Error ? err.message : 'The page could not be displayed.';
  return (
    <Box role="alert" sx={{ p: 4, maxWidth: 560, mx: 'auto' }}>
      <Typography variant="h5" component="h1">Something went wrong</Typography>
      <Typography sx={{ my: 2 }}>{message}</Typography>
      <Stack direction="row" spacing={1}>
        <Button variant="contained" onClick={() => location.reload()}>Reload</Button>
        <Button href="/">Go home</Button>
      </Stack>
    </Box>
  );
}
