import { Alert, Paper } from '@mui/material';
import { PageHeader } from '@/shared/ui/PageHeader';
import { ErrorState, LoadingState } from '@/shared/ui/states';
import { KeyValues } from '@/shared/ui/KeyValues';
import { useOpsOverviewQuery } from './api';

/** Cross-tenant operational aggregates only (counts, latency); no financial or per-tenant record data. */
export default function OpsPage() {
  const { data, isLoading, error, refetch } = useOpsOverviewQuery({});
  return (
    <>
      <PageHeader title="Operations overview" />
      <Alert severity="info" sx={{ mb: 2 }}>Aggregates only. No financial or per-tenant record data is shown here.</Alert>
      {isLoading && <LoadingState label="Loading operations overview" />}
      {error && <ErrorState error={error} onRetry={refetch} />}
      {data && <Paper sx={{ p: 2 }}><KeyValues data={data} /></Paper>}
    </>
  );
}
