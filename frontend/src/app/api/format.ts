/*
 * Display-only formatting. No arithmetic on money or rates: minor units and rate strings are turned into text
 * by moving the decimal point inside the digit string.
 */

/** Digits after the decimal point for an ISO-4217 code (USD 2, JPY 0, KWD 3), from the platform's data. */
export function minorDigits(currency: string): number {
  try {
    return (
      new Intl.NumberFormat('en', { style: 'currency', currency }).resolvedOptions()
        .maximumFractionDigits ?? 2
    );
  } catch {
    return 2;
  }
}

function group(digits: string): string {
  return digits.replace(/\B(?=(\d{3})+(?!\d))/g, ',');
}

/**
 * 12345678, "USD" -> "123,456.78 USD". Only safe integers are exact after JSON.parse; anything else renders as
 * "not exact" (never a guessed figure, never a throw that would break the whole page).
 */
export function formatMinor(minor: number | null | undefined, currency: string | null | undefined): string {
  if (minor === null || minor === undefined || !currency) {
    return '—';
  }
  if (!Number.isSafeInteger(minor)) {
    return 'not exact';
  }
  const negative = minor < 0;
  const digits = String(negative ? -minor : minor);
  const scale = minorDigits(currency);
  const padded = digits.padStart(scale + 1, '0');
  const whole = padded.slice(0, padded.length - scale);
  const frac = scale > 0 ? '.' + padded.slice(padded.length - scale) : '';
  return `${negative ? '-' : ''}${group(whole)}${frac} ${currency}`;
}

/** "0.033000" -> "3.30%": the decimal point moves two places right; 2 places shown, truncated. */
export function formatPercent(rate: string | null | undefined): string {
  if (rate === null || rate === undefined || rate === '') {
    return '—';
  }
  const m = /^(-?)(\d+)(?:\.(\d*))?$/.exec(rate);
  if (!m) {
    return rate;
  }
  const [, sign, intPart, fracPart = ''] = m;
  const frac = fracPart.padEnd(4, '0');
  const whole = (intPart + frac.slice(0, 2)).replace(/^0+(?=\d)/, '');
  return `${sign}${whole}.${frac.slice(2, 4)}%`;
}

/** "1.234567" -> "1.23" for ratios shown as plain numbers (LCR). Truncates, never rounds through a float. */
export function formatRatio(rate: string | null | undefined, places = 2): string {
  if (rate === null || rate === undefined || rate === '') {
    return '—';
  }
  const m = /^(-?\d+)(?:\.(\d*))?$/.exec(rate);
  if (!m) {
    return rate;
  }
  const frac = (m[2] ?? '').padEnd(places, '0').slice(0, places);
  return places > 0 ? `${m[1]}.${frac}` : m[1];
}

/** Integer millionths -> API rate string: 33000 -> "0.033000", 1500000 -> "1.500000". */
export function ppmToRate(ppm: number): string {
  if (!Number.isSafeInteger(ppm) || ppm < 0) {
    throw new Error(`ppm must be a non-negative integer: ${ppm}`);
  }
  const padded = String(ppm).padStart(7, '0');
  return `${padded.slice(0, padded.length - 6)}.${padded.slice(padded.length - 6)}`;
}

/** API rate string -> integer millionths: "0.033000" -> 33000. Rejects more than 6 decimals. */
export function rateToPpm(rate: string): number {
  const m = /^(\d+)(?:\.(\d{0,6}))?$/.exec(rate);
  if (!m) {
    throw new Error(`not a 6-decimal rate: ${rate}`);
  }
  return Number(m[1] + (m[2] ?? '').padEnd(6, '0'));
}

/** Seconds of simulated time -> "h17". */
export function formatSimHour(simSeconds: number): string {
  return `h${Math.floor(simSeconds / 3600)}`;
}
