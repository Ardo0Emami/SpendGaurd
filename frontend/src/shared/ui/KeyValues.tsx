import { Box, Typography } from '@mui/material';
import { humanizeKey } from '@/shared/lib/text';

/** Generic read-only renderer for server objects whose shape is open (model metadata, ops overview). Values are shown verbatim as text. */
export function KeyValues({ data }: { data: unknown }) {
  if (data === null || data === undefined) return <Typography variant="body2">-</Typography>;
  if (typeof data !== 'object') return <Typography variant="body2" component="span">{String(data)}</Typography>;
  const entries = Array.isArray(data) ? data.map((v, i) => [String(i + 1), v] as const) : Object.entries(data as Record<string, unknown>);
  return (
    <Box component="dl" sx={{ m: 0, pl: 1, borderLeft: 2, borderColor: 'divider' }}>
      {entries.map(([k, v]) => (
        <Box key={k} sx={{ mb: 0.5 }}>
          <Typography component="dt" variant="caption" color="text.secondary">{humanizeKey(k)}</Typography>
          <Box component="dd" sx={{ m: 0 }}><KeyValues data={v} /></Box>
        </Box>
      ))}
    </Box>
  );
}
