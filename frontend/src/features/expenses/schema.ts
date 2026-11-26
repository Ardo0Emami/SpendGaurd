import { z } from 'zod';
import type { ExpenseInput, Revision } from '@/shared/api/types';
import { isPositiveAmount, isValidAmountFormat, minorUnits } from '@/shared/lib/money';
import { todayIso } from '@/shared/lib/dates';

export interface ExpenseFormValues {
  transactionDate: string; category: string; merchant: string; amount: string; currency: string; country: string; description: string; receiptRef: string;
}

/**
 * strict = submit rules (Doc/07 T3): mandatory fields, positive amount, scale for the currency, no future date (UX hint; the server decides).
 * lenient = draft rules: type and format only. Amounts are validated by string rules; never parsed to a float.
 */
export function expenseSchema(strict: boolean) {
  return z
    .object({
      transactionDate: z.string(), category: z.string(), merchant: z.string().max(200, 'Use at most 200 characters'), amount: z.string().trim(),
      currency: z.string(), country: z.string().trim(), description: z.string().max(2000, 'Use at most 2000 characters'), receiptRef: z.string().max(100, 'Use at most 100 characters'),
    })
    .superRefine((v, ctx) => {
      const add = (path: keyof ExpenseFormValues, message: string) => ctx.addIssue({ code: 'custom', path: [path], message });
      if (strict && !v.transactionDate) add('transactionDate', 'Enter the transaction date');
      else if (v.transactionDate && !/^\d{4}-\d{2}-\d{2}$/.test(v.transactionDate)) add('transactionDate', 'Use the format YYYY-MM-DD');
      else if (strict && v.transactionDate > todayIso()) add('transactionDate', 'The transaction date cannot be in the future');
      if (strict && !v.category) add('category', 'Choose a category');
      if (strict && !v.merchant.trim()) add('merchant', 'Enter the merchant');
      if (strict && !v.amount) add('amount', 'Enter the amount');
      else if (v.amount && !isValidAmountFormat(v.amount, v.currency)) {
        add('amount', minorUnits(v.currency) === 0 ? `${v.currency} has no decimal places` : `Digits with at most ${minorUnits(v.currency)} decimal places, for example 12.50`);
      } else if (strict && v.amount && !isPositiveAmount(v.amount)) add('amount', 'The amount must be greater than zero');
      if (strict && !v.description.trim()) add('description', 'Enter a business description');
      if (strict && !v.country) add('country', 'Enter the 2-letter country code');
      else if (v.country && !/^[A-Za-z]{2}$/.test(v.country)) add('country', 'Use a 2-letter country code, for example CA');
    });
}

/** Blank optional values are omitted (omitted = not provided in requests, Doc/10 section 1.1). */
export function toExpenseInput(v: ExpenseFormValues): ExpenseInput {
  const out: ExpenseInput = {};
  if (v.transactionDate) out.transactionDate = v.transactionDate;
  if (v.category) out.category = v.category;
  if (v.merchant.trim()) out.merchant = v.merchant;
  if (v.amount) out.amount = { amount: v.amount, currency: v.currency };
  if (v.country) out.country = v.country.toUpperCase();
  if (v.description.trim()) out.description = v.description;
  if (v.receiptRef.trim()) out.receiptRef = v.receiptRef;
  return out;
}

export function fromRevision(r: Revision | null | undefined, defaultCurrency = 'CAD'): ExpenseFormValues {
  return {
    transactionDate: r?.transactionDate ?? '', category: r?.category ?? '', merchant: r?.merchant ?? '', amount: r?.amount?.amount ?? '',
    currency: r?.amount?.currency ?? defaultCurrency, country: r?.country ?? '', description: r?.description ?? '', receiptRef: r?.receiptRef ?? '',
  };
}
