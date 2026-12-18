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
