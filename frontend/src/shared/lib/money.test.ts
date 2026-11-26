import { describe, expect, it } from 'vitest';
import { amountPattern, formatMoney, groupAmount, isPositiveAmount, isValidAmountFormat, minorUnits } from './money';

describe('money (string-only)', () => {
  it('formats API strings verbatim with grouping of the integer part only', () => {
    expect(formatMoney({ amount: '350.00', currency: 'CAD' })).toBe('CAD 350.00');
    expect(formatMoney({ amount: '1234567.50', currency: 'CAD' })).toBe('CAD 1,234,567.50');
    expect(formatMoney({ amount: '0.10', currency: 'USD' })).toBe('USD 0.10');
    expect(formatMoney({ amount: '12000', currency: 'JPY' })).toBe('JPY 12,000');
  });

  it('never loses precision beyond float range', () => {
    expect(groupAmount('123456789012345.6789')).toBe('123,456,789,012,345.6789');
  });

  it('keeps unknown shapes untouched rather than guessing', () => {
    expect(groupAmount('abc')).toBe('abc');
    expect(formatMoney(null)).toBe('');
  });

  it('validates scale per currency (CAD 2, JPY 0, BHD 3)', () => {
    expect(minorUnits('CAD')).toBe(2);
    expect(minorUnits('JPY')).toBe(0);
    expect(minorUnits('BHD')).toBe(3);
    expect(isValidAmountFormat('350.00', 'CAD')).toBe(true);
    expect(isValidAmountFormat('350.001', 'CAD')).toBe(false);
    expect(isValidAmountFormat('350.5', 'JPY')).toBe(false);
    expect(isValidAmountFormat('350', 'JPY')).toBe(true);
    expect(isValidAmountFormat('1.234', 'BHD')).toBe(true);
    expect(isValidAmountFormat('-1.00', 'CAD')).toBe(false);
    expect(isValidAmountFormat('1e3', 'CAD')).toBe(false);
    expect(amountPattern('CAD').test('1234567890123456')).toBe(false); // more than 15 integer digits
  });

  it('judges positivity by digits, boundary values 350.00 / 350.01 / 0.00', () => {
    expect(isPositiveAmount('350.01')).toBe(true);
    expect(isPositiveAmount('0.01')).toBe(true);
    expect(isPositiveAmount('0.00')).toBe(false);
    expect(isPositiveAmount('0')).toBe(false);
  });
});
