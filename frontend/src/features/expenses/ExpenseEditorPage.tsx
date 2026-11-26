import { useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { PageHeader } from '@/shared/ui/PageHeader';
import { LoadingState } from '@/shared/ui/states';
import { asApiError } from '@/shared/api/problems';
import type { ApiError } from '@/shared/api/types';
import { useTenant } from '@/entities/tenant/context';
import { useListCategoriesQuery } from '@/features/admin/api';
import { useCreateExpenseMutation } from './api';
import { ExpenseForm } from './ExpenseForm';
import { fromRevision, toExpenseInput } from './schema';

export default function ExpenseEditorPage() {
  const { tenantId, defaultCurrency } = useTenant();
  const nav = useNavigate();
  const categories = useListCategoriesQuery({ tenantId, active: true });
  const [create, { isLoading }] = useCreateExpenseMutation();
  const [error, setError] = useState<ApiError | null>(null);
  if (categories.isLoading) return <LoadingState label="Loading categories" />;
  return (
    <>
      <PageHeader title="New expense" crumbs={[{ label: 'My expenses', to: `/t/${tenantId}/expenses` }, { label: 'New expense' }]} />
      <ExpenseForm
        initial={fromRevision(null, defaultCurrency)}
        categories={categories.data ?? []}
        busy={isLoading}
        error={error}
        onSave={async (v, thenSubmit) => {
          setError(null);
          try {
            const e = await create({ tenantId, body: toExpenseInput(v) }).unwrap();
            nav(`/t/${tenantId}/expenses/${e.id}`, { replace: true, state: { openSubmit: thenSubmit } });
          } catch (x) {
            const err = asApiError(x);
            setError(err);
            throw err;
          }
        }}
      />
    </>
  );
}
