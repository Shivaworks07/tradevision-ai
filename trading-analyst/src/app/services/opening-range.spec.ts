import { findOpeningRangeBreakout, openingRangeComplete, RangeCandle } from './opening-range';

/** Seconds at the given IST time today (2026-12-21, a Monday). */
const ist = (h: number, m: number) => Date.UTC(2026, 11, 21, h, m) / 1000 - 330 * 60;
const bar = (h: number, m: number, o: number, hi: number, lo: number, c: number, v = 1000): RangeCandle =>
  ({ time: ist(h, m), open: o, high: hi, low: lo, close: c, volume: v });
/** The 9:15, 9:20 and 9:25 candles: a range of 99 to 101. */
const range = [bar(9, 15, 100, 101, 99.5, 100.5), bar(9, 20, 100.5, 100.8, 99, 99.6), bar(9, 25, 99.6, 100.4, 99.4, 100)];
const at = (h: number, m: number) => new Date(ist(h, m) * 1000);

describe('findOpeningRangeBreakout', () => {
  it('finds the first candle after 9:30 to close above the range, with levels from the range', () => {
    const o = findOpeningRangeBreakout([
      ...range,
      bar(9, 30, 100, 100.9, 99.8, 100.7),          // inside
      bar(9, 35, 100.7, 101.6, 100.6, 101.5, 3000), // closes above 101
      bar(9, 40, 101.5, 102, 101.2, 101.8),
    ], at(9, 50))!;
    expect(o.side).toBe('UP');
    expect(o.rangeHigh).toBe(101);
    expect(o.rangeLow).toBe(99);
    expect(o.breakoutTime).toBe(ist(9, 35));
    expect(o.entry).toBe(101.5);
    expect(o.stop).toBe(99);
    expect(o.target1).toBeCloseTo(105.25, 5);
    expect(o.volumeRatio).toBe(3);
    expect(o.status).toBe('HOLDING');
  });

  it('compares the breakout volume with the same 5 minutes on earlier days', () => {
    const day = 86_400;
    const earlier = [1, 2, 3].map(d => ({ ...bar(9, 35, 100, 100, 100, 100, 1500), time: ist(9, 35) - d * day }));
    const o = findOpeningRangeBreakout([
      ...earlier, ...range, bar(9, 30, 100, 100.9, 99.8, 100.7), bar(9, 35, 100.7, 101.6, 100.6, 101.5, 3000),
    ], at(9, 45))!;
    expect(o.slotVolumeRatio).toBe(2);
    expect(findOpeningRangeBreakout([...range, bar(9, 30, 100, 101.6, 99.8, 101.5)], at(9, 40))!.slotVolumeRatio).toBeNull();
  });

  it('finds a breakout below the range', () => {
    const o = findOpeningRangeBreakout([...range, bar(9, 30, 99.5, 99.6, 98.5, 98.7)], at(9, 40))!;
    expect(o.side).toBe('DOWN');
    expect(o.stop).toBe(101);
    expect(o.target1).toBeLessThan(o.entry);
  });

  it('ignores a wick through the range: it has to close outside', () => {
    expect(findOpeningRangeBreakout([...range, bar(9, 30, 100, 102, 98, 100.2)], at(9, 40))).toBeNull();
  });

  it("doesn't count the candle that is still forming", () => {
    expect(findOpeningRangeBreakout([...range, bar(9, 30, 100, 101.6, 100, 101.5)], at(9, 33))).toBeNull();
  });

  it('says when a breakout fell back, was stopped or reached Target 1', () => {
    const up = bar(9, 30, 100, 101.6, 100, 101.5);
    expect(findOpeningRangeBreakout([...range, up, bar(9, 35, 101.5, 101.5, 100.1, 100.3)], at(10, 0))!.status).toBe('BACK_IN_RANGE');
    expect(findOpeningRangeBreakout([...range, up, bar(9, 35, 101.5, 101.5, 98.8, 99.2)], at(10, 0))!.status).toBe('STOPPED');
    expect(findOpeningRangeBreakout([...range, up, bar(9, 35, 101.5, 106, 101.4, 105.8)], at(10, 0))!.status).toBe('TARGET_HIT');
  });

  it("needs today's 9:15 candle and another session candle, and none from other days", () => {
    expect(findOpeningRangeBreakout([range[1], range[2], bar(9, 30, 100, 101.6, 100, 101.5)], at(10, 0))).toBeNull();
    const yesterday = [...range, bar(9, 30, 100, 101.6, 100, 101.5)].map(c => ({ ...c, time: c.time - 86_400 }));
    expect(findOpeningRangeBreakout(yesterday, at(10, 0))).toBeNull();
  });

  it('can be scanned from 9:35 until the close', () => {
    expect(openingRangeComplete(at(9, 34))).toBeFalse();
    expect(openingRangeComplete(at(9, 35))).toBeTrue();
    expect(openingRangeComplete(at(15, 31))).toBeFalse();
  });
});
