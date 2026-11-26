import { useEffect, useRef } from 'react';
import { Alert, Link, List, ListItem } from '@mui/material';
import type { FieldPath, FieldValues, UseFormSetError } from 'react-hook-form';
import type { ApiError } from '@/shared/api/types';
import { messageFor } from '@/shared/api/problems';

/** Error summary that receives focus on submit failure (doc 11 section 12). */
export function FormErrorSummary({ error, labels }: { error: ApiError | null | undefined; labels?: Record<string, string> }) {
  const ref = useRef<HTMLDivElement>(null);
  useEffect(() => { if (error) ref.current?.focus(); }, [error]);
  if (!error) return null;
  return (
    <Alert severity="error" role="alert" ref={ref} tabIndex={-1} sx={{ mb: 2 }}>
      {messageFor(error)}
      {error.errors && error.errors.length > 0 && (
        <List dense disablePadding>
          {error.errors.map((fe, i) => (
            <ListItem key={`${fe.field}-${i}`} disableGutters sx={{ display: 'list-item', ml: 2 }}>
              <Link
                href={`#field-${fe.field}`}
                onClick={(ev) => { ev.preventDefault(); document.getElementById(`field-${fe.field}`)?.focus(); }}
              >
                {labels?.[fe.field] ?? fe.field}
              </Link>
              : {fe.message}
            </ListItem>
          ))}
        </List>
      )}
      {error.correlationId && <small>Correlation id: {error.correlationId}</small>}
    </Alert>
  );
}

/** Map server `errors[].field` onto RHF fields; unknown fields stay in the summary. */
export function applyFieldErrors<T extends FieldValues>(setError: UseFormSetError<T>, error: ApiError, known: string[]): void {
  let first = true;
  for (const fe of error.errors ?? []) {
    if (!known.includes(fe.field)) continue;
    setError(fe.field as FieldPath<T>, { type: 'server', message: fe.message }, { shouldFocus: first });
    first = false;
  }
}
