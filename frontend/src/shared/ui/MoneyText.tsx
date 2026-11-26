import { formatMoney } from '@/shared/lib/money';
import type { Money } from '@/shared/api/types';

export function MoneyText({ value }: { value: Money | null | undefined }) {
  return value ? <span className="money">{formatMoney(value)}</span> : <span>-</span>;
}
