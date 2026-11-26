import { useRef } from 'react';
import { useForm, type Resolver } from 'react-hook-form';
import { zodResolver } from '@hookform/resolvers/zod';
import { Button, Stack, TextField } from '@mui/material';
import { FormErrorSummary, applyFieldErrors } from '@/shared/ui/FormErrors';
import type { ApiError, Category } from '@/shared/api/types';
import { SUPPORTED_CURRENCIES } from '@/shared/lib/money';
import { expenseSchema, type ExpenseFormValues } from './schema';

const FIELDS = ['transactionDate', 'category', 'merchant', 'amount', 'currency', 'country', 'description', 'receiptRef'];
const SERVER_FIELD: Record<string, string> = { 'amount.amount': 'amount', 'amount.currency': 'currency' };

export function ExpenseForm({ initial, categories, readOnly, busy, error, onSave, submitLabel = 'Submit' }: {
  initial: ExpenseFormValues; categories: Category[]; readOnly?: boolean; busy?: boolean; error?: ApiError | null;
  onSave: (v: ExpenseFormValues, thenSubmit: boolean) => Promise<void> | void; submitLabel?: string;
}) {
  const mode = useRef<'draft' | 'submit'>('draft');
  // Drafts are lenient, Submit is strict (Doc/10 section 4.1): the resolver reads the clicked button.
  const resolver: Resolver<ExpenseFormValues> = (values, ctx, opts) => zodResolver(expenseSchema(mode.current === 'submit'))(values, ctx, opts) as ReturnType<Resolver<ExpenseFormValues>>;
  const { register, handleSubmit, setError, formState: { errors } } = useForm<ExpenseFormValues>({ resolver, defaultValues: initial });

  const run = (thenSubmit: boolean) => {
    mode.current = thenSubmit ? 'submit' : 'draft';
    return handleSubmit(async (v) => {
      try { await onSave(v, thenSubmit); } catch (e) {
        const err = e as ApiError;
        if (err?.errors) applyFieldErrors(setError, { ...err, errors: err.errors.map((x) => ({ ...x, field: SERVER_FIELD[x.field] ?? x.field })) }, FIELDS);
      }
    })();
  };
  const ro = { readOnly: !!readOnly };
  const err = (f: keyof ExpenseFormValues) => ({ error: !!errors[f], helperText: errors[f]?.message });

  return (
    <form onSubmit={(e) => { e.preventDefault(); void run(false); }} noValidate aria-busy={busy}>
      <FormErrorSummary error={error} labels={{ 'amount.amount': 'Amount', transactionDate: 'Transaction date' }} />
      <Stack spacing={2} sx={{ maxWidth: 560 }}>
        <TextField id="field-transactionDate" label="Transaction date" type="date" required slotProps={{ inputLabel: { shrink: true }, input: ro }} {...register('transactionDate')} {...err('transactionDate')} />
        <TextField id="field-category" label="Category" select required slotProps={{ select: { native: true, disabled: !!readOnly }, inputLabel: { shrink: true } }} {...register('category')} {...err('category')}>
          <option value="">Choose a category</option>
          {categories.map((c) => <option key={c.id} value={c.code}>{c.displayName}</option>)}
        </TextField>
        <TextField id="field-merchant" label="Merchant" required slotProps={{ input: ro }} {...register('merchant')} {...err('merchant')} />
        <Stack direction="row" spacing={2}>
          <TextField id="field-amount" label="Amount" required sx={{ flexGrow: 1 }} slotProps={{ input: ro, htmlInput: { inputMode: 'decimal', autoComplete: 'off' } }} {...register('amount')} {...err('amount')} />
          <TextField id="field-currency" label="Currency" select required sx={{ minWidth: 120 }} slotProps={{ select: { native: true, disabled: !!readOnly }, inputLabel: { shrink: true } }} {...register('currency')}>
            {SUPPORTED_CURRENCIES.map((c) => <option key={c} value={c}>{c}</option>)}
          </TextField>
        </Stack>
        <TextField id="field-country" label="Country (ISO 2-letter)" required slotProps={{ input: ro }} {...register('country')} {...err('country')} />
        <TextField id="field-description" label="Description" required multiline minRows={2} slotProps={{ input: ro }} {...register('description')} {...err('description')} />
        <TextField id="field-receiptRef" label="Receipt reference" slotProps={{ input: ro }} {...register('receiptRef')} {...err('receiptRef')} />
        {!readOnly && (
          <Stack direction="row" spacing={1}>
            <Button type="submit" variant="outlined" disabled={busy}>Save draft</Button>
            <Button type="button" variant="contained" disabled={busy} onClick={() => void run(true)}>{submitLabel}</Button>
          </Stack>
        )}
      </Stack>
    </form>
  );
}
