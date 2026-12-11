import { formatMinor, formatPercent, formatRatio, formatSimHour, ppmToRate, rateToPpm } from './format';

describe('format', () => {
  it('formats minor units by moving the decimal point, per currency exponent', () => {
    expect(formatMinor(12345678, 'USD')).toBe('123,456.78 USD');
    expect(formatMinor(5, 'USD')).toBe('0.05 USD');
    expect(formatMinor(0, 'EGP')).toBe('0.00 EGP');
    expect(formatMinor(-150, 'USD')).toBe('-1.50 USD');
    expect(formatMinor(1500, 'JPY')).toBe('1,500 JPY');
    expect(formatMinor(1234, 'KWD')).toBe('1.234 KWD');
    expect(formatMinor(null, 'USD')).toBe('—');
  });

  it('handles amounts beyond float-exact cents without rounding', () => {
    // 90,071,992,547,409.91 USD: the largest safe integer, printed digit for digit
    expect(formatMinor(Number.MAX_SAFE_INTEGER, 'USD')).toBe('90,071,992,547,409.91 USD');
  });

  it('marks non-exact amounts instead of guessing or throwing during render', () => {
    expect(formatMinor(1.5, 'USD')).toBe('not exact');
    expect(formatMinor(2 ** 60, 'USD')).toBe('not exact');
  });

  it('formats rate strings as percent without float math', () => {
    expect(formatPercent('0.033000')).toBe('3.30%');
    expect(formatPercent('1.500000')).toBe('150.00%');
    expect(formatPercent('0.000020')).toBe('0.00%');
    expect(formatPercent('0.1')).toBe('10.00%');
    expect(formatPercent(null)).toBe('—');
  });

  it('truncates ratios to the given places', () => {
    expect(formatRatio('1.239999')).toBe('1.23');
    expect(formatRatio('0.500000', 1)).toBe('0.5');
    expect(formatRatio(null)).toBe('—');
  });

  it('round-trips integer millionths and 6-decimal rate strings', () => {
    expect(ppmToRate(33000)).toBe('0.033000');
    expect(ppmToRate(1500000)).toBe('1.500000');
    expect(ppmToRate(0)).toBe('0.000000');
    expect(rateToPpm('0.033000')).toBe(33000);
    expect(rateToPpm('3.000000')).toBe(3000000);
    expect(rateToPpm('0.5')).toBe(500000);
    expect(() => rateToPpm('0.1234567')).toThrow();
    expect(() => ppmToRate(0.5)).toThrow();
  });

  it('shows simulated time as hours', () => {
    expect(formatSimHour(0)).toBe('h0');
    expect(formatSimHour(61200)).toBe('h17');
  });
});
