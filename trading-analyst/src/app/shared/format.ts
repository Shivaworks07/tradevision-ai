/** A full rupee price with Indian digit grouping, e.g. ₹1,26,240.50; '—' when there is no number. */
export function formatInr(v: number): string {
  if (v == null || !isFinite(v)) return '—';
  return '₹' + v.toLocaleString('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
}
