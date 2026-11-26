import { useState, type ReactNode } from 'react';
import { Button, TableBody, TableCell, TableRow } from '@mui/material';
import type { CursorPage } from '@/shared/api/types';
import { EmptyState, ErrorState, LoadingState } from './states';

interface QueryResult<T> { data?: CursorPage<T>; isLoading: boolean; error?: unknown; refetch: () => void }

/**
 * Cursor pagination as a chain of pages: each page owns its query, "Load more" mounts the next page.
 * Renders <tbody> elements, so it must be placed inside a <Table>.
 */
export function CursorRows<T>({ useQuery, cols, row, emptyText, cursor, first = true }: {
  useQuery: (cursor?: string) => QueryResult<T>;
  cols: number;
  row: (item: T) => ReactNode;
  emptyText: string;
  cursor?: string;
  first?: boolean;
}) {
  const q = useQuery(cursor);
  const [more, setMore] = useState(false);
  if (q.isLoading) return <TableBody><TableRow><TableCell colSpan={cols}><LoadingState /></TableCell></TableRow></TableBody>;
  if (q.error) return <TableBody><TableRow><TableCell colSpan={cols}><ErrorState error={q.error} onRetry={q.refetch} /></TableCell></TableRow></TableBody>;
  const items = q.data?.items ?? [];
  const next = q.data?.nextCursor ?? null;
  return (
    <>
      <TableBody>
        {items.length === 0 && first && <TableRow><TableCell colSpan={cols}><EmptyState title={emptyText} /></TableCell></TableRow>}
        {items.map((it) => row(it))}
        {next && !more && <TableRow><TableCell colSpan={cols}><Button onClick={() => setMore(true)}>Load more</Button></TableCell></TableRow>}
      </TableBody>
      {next && more && <CursorRows useQuery={useQuery} cols={cols} row={row} emptyText={emptyText} cursor={next} first={false} />}
    </>
  );
}
