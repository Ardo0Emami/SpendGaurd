// String-only money helpers. No parseFloat / Number / toFixed (doc 11 section 10, enforced by ESLint).
import type { Money } from '@/shared/api/types';

const MINOR_UNITS: Record<string, number> = { CAD: 2, USD: 2, EUR: 2, GBP: 2, CHF: 2, AUD: 2, JPY: 0, KRW: 0, BHD: 3, KWD: 3 };
export const SUPPORTED_CURRENCIES = Object.keys(MINOR_UNITS);

export function minorUnits(currency: string): number {
  return MINOR_UNITS[currency.toUpperCase()] ?? 2;
}

/** Group the integer part with commas by string manipulation; the decimal part is kept verbatim. */
export function groupAmount(amount: string): string {
  const m = /^(-?)(\d+)(\.\d+)?$/.exec(amount);
  if (!m) return amount;
  const int = (m[2] ?? '').replace(/\B(?=(\d{3})+(?!\d))/g, ',');
  return `${m[1]}${int}${m[3] ?? ''}`;
}

export function formatMoney(m: Money | null | undefined): string {
  return m ? `${m.currency} ${groupAmount(m.amount)}` : '';
}

export function amountPattern(currency: string): RegExp {
  const n = minorUnits(currency);
  return n === 0 ? /^\d{1,15}$/ : new RegExp(String.raw`^\d{1,15}(\.\d{1,${n}})?$`);
}

export function isValidAmountFormat(amount: string, currency: string): boolean {
  return amountPattern(currency).test(amount);
}

/** Positive means at least one non-zero digit (no float parsing). */
export function isPositiveAmount(amount: string): boolean {
  return /[1-9]/.test(amount);
}
