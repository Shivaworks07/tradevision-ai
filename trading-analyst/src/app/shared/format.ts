/** A full rupee price with Indian digit grouping, e.g. ₹1,26,240.50; '—' when there is no number. */
export function formatInr(v: number): string {
  if (v == null || !isFinite(v)) return '—';
  return '₹' + v.toLocaleString('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
}

/** Milliseconds for a server timestamp. The server sends a zone (…Z); a time without one is UTC. */
export function serverTime(iso: string | null | undefined): number {
  if (!iso) return 0;
  const t = Date.parse(/(Z|[+-]\d\d:\d\d)$/.test(iso) ? iso : iso + 'Z');
  return Number.isFinite(t) ? t : 0;
}

/** A price with no currency sign and enough decimals to tell levels apart, e.g. 64,210.50 or 0.0791. */
export function priceText(v: number): string {
  const a = Math.abs(v);
  const digits = a >= 100 || a === 0 ? 2 : Math.min(10, Math.max(2, 3 - Math.floor(Math.log10(a))));
  return v.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: digits });
}
