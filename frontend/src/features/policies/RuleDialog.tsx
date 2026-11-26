import { useForm } from 'react-hook-form';
import { zodResolver } from '@hookform/resolvers/zod';
import { z } from 'zod';
import { TextField } from '@mui/material';
import { FormDialog } from '@/shared/ui/FormDialog';
import type { Rule } from '@/shared/api/types';
import { SUPPORTED_CURRENCIES, isPositiveAmount, isValidAmountFormat, minorUnits } from '@/shared/lib/money';

// Limit is validated against the currency's minor units by string rules only (no float parsing).
const schema = z
  .object({
    category: z.string(),
    country: z.string().trim().refine((s) => s === '' || /^[A-Za-z]{2}$/.test(s), 'Use a 2-letter country code or leave blank'),
    employeeRole: z.string(),
    orgUnitId: z.string(),
    amount: z.string().trim().min(1, 'Enter a limit'),
    currency: z.string().min(1, 'Choose a currency'),
  })
  .superRefine((v, ctx) => {
    if (v.amount && !isValidAmountFormat(v.amount, v.currency)) {
      ctx.addIssue({
        code: 'custom', path: ['amount'],
        message: minorUnits(v.currency) === 0 ? `${v.currency} has no decimal places` : `Digits with at most ${minorUnits(v.currency)} decimal places, for example 350.00`,
      });
    } else if (v.amount && !isPositiveAmount(v.amount)) {
      ctx.addIssue({ code: 'custom', path: ['amount'], message: 'The limit must be greater than zero' });
    }
  });
type Values = z.infer<typeof schema>;

export function RuleDialog({ initial, categories, grades, units, onSave, onClose }: {
  initial: Rule | null; categories: string[]; grades: string[]; units: { id: string; name: string }[]; onSave: (r: Rule) => void; onClose: () => void;
}) {
  const { register, handleSubmit, formState: { errors } } = useForm<Values>({
    resolver: zodResolver(schema),
    defaultValues: {
      category: initial?.category ?? '', country: initial?.country ?? '', employeeRole: initial?.employeeRole ?? '', orgUnitId: initial?.orgUnitId ?? '',
      amount: initial?.limit.amount ?? '', currency: initial?.limit.currency ?? 'CAD',
    },
  });
  const sel = { select: { native: true }, inputLabel: { shrink: true } } as const;
  return (
    <FormDialog
      open
      title={initial ? 'Edit rule' : 'Add rule'}
      submitLabel="Save rule"
      onClose={onClose}
      onSubmit={(e) => {
        e.stopPropagation();
        void handleSubmit((v) => onSave({
          ...(initial?.id ? { id: initial.id } : {}), category: v.category || null, country: v.country ? v.country.toUpperCase() : null,
          employeeRole: v.employeeRole || null, orgUnitId: v.orgUnitId || null, limit: { amount: v.amount, currency: v.currency },
        }))(e);
      }}
    >
      <TextField id="field-category" select label="Category" slotProps={sel} {...register('category')}>
        <option value="">Any</option>{categories.map((c) => <option key={c} value={c}>{c}</option>)}
      </TextField>
      <TextField id="field-country" label="Country" {...register('country')} error={!!errors.country} helperText={errors.country?.message ?? 'Blank means any country.'} />
      <TextField id="field-employeeRole" select label="Employee role" slotProps={sel} {...register('employeeRole')}>
        <option value="">Any</option>{grades.map((g) => <option key={g} value={g}>{g}</option>)}
      </TextField>
      <TextField id="field-orgUnitId" select label="Org unit" slotProps={sel} {...register('orgUnitId')}>
        <option value="">Any</option>{units.map((u) => <option key={u.id} value={u.id}>{u.name}</option>)}
      </TextField>
      <TextField id="field-limit.amount" label="Limit amount" required inputProps={{ inputMode: 'decimal' }} {...register('amount')} error={!!errors.amount} helperText={errors.amount?.message} />
      <TextField id="field-limit.currency" select label="Currency" required slotProps={sel} {...register('currency')}>
        {SUPPORTED_CURRENCIES.map((c) => <option key={c} value={c}>{c}</option>)}
      </TextField>
    </FormDialog>
  );
}
