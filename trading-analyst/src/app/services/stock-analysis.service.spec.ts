import { aggregate, toWeekly, toHourlyNse, Candle } from './stock-analysis.service';

const at = (iso: string, o: number, h: number, l: number, c: number, v = 1): Candle =>
  ({ time: Math.floor(new Date(iso + '+05:30').getTime() / 1000), open: o, high: h, low: l, close: c, volume: v });

describe('candle grouping', () => {
  it('merges a group into first open, highest high, lowest low, last close and total volume', () => {
    const out = aggregate([at('2026-12-14T09:15:00', 10, 12, 9, 11, 2), at('2026-12-14T09:30:00', 11, 15, 10, 14, 3)], () => 1);
    expect(out).toEqual([{ ...at('2026-12-14T09:15:00', 10, 15, 9, 14, 5) }]);
  });

  it('builds Monday-start weeks from daily candles', () => {
    const days = ['2026-12-11', '2026-12-14', '2026-12-15', '2026-12-18', '2026-12-21'] // Fri, Mon, Tue, Fri, Mon
      .map((d, i) => at(d + 'T09:15:00', 100 + i, 101 + i, 99 + i, 100.5 + i));
    const weeks = toWeekly(days);
    expect(weeks.length).toBe(3);
    expect(weeks[1].open).toBe(101);   // Monday the 14th opens the week
    expect(weeks[1].close).toBe(103.5); // Friday the 18th closes it
  });

  it('builds hourly candles aligned to the 9:15 open', () => {
    const m15 = ['09:15', '09:30', '09:45', '10:00', '10:15', '10:30'].map((t, i) => at('2026-12-14T' + t + ':00', i, i + 1, i, i + 0.5));
    const h1 = toHourlyNse(m15);
    expect(h1.length).toBe(2);
    expect(h1[0].open).toBe(0);
    expect(h1[0].close).toBe(3.5);
    expect(h1[1].open).toBe(4);
  });
});
