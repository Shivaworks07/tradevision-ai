import { TradeOddsService, OddsCandle, horizonBarsFor, MIN_ODDS_CANDLES } from './trade-odds.service';

/** Candles that each move the close by `step` (a ratio), with the high and low `wick` around it. */
function trend(count: number, step: number, wick = 0.002): OddsCandle[] {
  const out: OddsCandle[] = [];
  let p = 100;
  for (let i = 0; i < count; i++) {
    const open = p, close = p * step;
    out.push({ open, close, high: Math.max(open, close) * (1 + wick), low: Math.min(open, close) * (1 - wick) });
    p = close;
  }
  return out;
}

/** Up and down candles in turn, so prices go nowhere. */
function choppy(count: number, swing = 0.01): OddsCandle[] {
  const out: OddsCandle[] = [];
  let p = 100;
  for (let i = 0; i < count; i++) {
    const close = i % 2 ? p * (1 - swing) : p * (1 + swing);
    out.push({ open: p, close, high: Math.max(p, close) * 1.001, low: Math.min(p, close) * 0.999 });
    p = close;
  }
  return out;
}

describe('TradeOddsService', () => {
  const svc = new TradeOddsService();

  it('gives no odds for a WAIT call, levels on the wrong side, or too few candles', () => {
    const c = trend(100, 1.01);
    expect(svc.compute(c, 'WAIT', 100, 98, 103, '1h')).toBeNull();
    expect(svc.compute(c, 'LONG', 100, 101, 103, '1h')).toBeNull();
    expect(svc.compute(c, 'SHORT', 100, 98, 97, '1h')).toBeNull();
    expect(svc.compute(trend(MIN_ODDS_CANDLES - 1, 1.01), 'LONG', 100, 98, 103, '1h')).toBeNull();
  });

  it('says the target comes first when every past candle rose', () => {
    const o = svc.compute(trend(100, 1.01), 'LONG', 100, 97, 103, '1h', 2000)!;
    expect(o.targetFirstPct).toBe(100);
    expect(o.stopFirstPct).toBe(0);
    expect(o.history.winRatePct).toBe(100);
    expect(o.verdict).toBe('FAVOURABLE');
  });

  it('says the stop comes first when every past candle fell', () => {
    const o = svc.compute(trend(100, 0.99), 'LONG', 100, 97, 103, '1h', 2000)!;
    expect(o.stopFirstPct).toBe(100);
    expect(o.history.wins).toBe(0);
    expect(o.verdict).toBe('UNFAVOURABLE');
  });

  it('mirrors the levels for a SHORT call', () => {
    const o = svc.compute(trend(100, 0.99), 'SHORT', 100, 103, 97, '1h', 2000)!;
    expect(o.targetFirstPct).toBe(100);
  });

  it('counts a candle that touches the stop and the target as the stop', () => {
    // Each candle swings 5% both ways, past both a 2% stop and a 2% target.
    const wide = Array.from({ length: 60 }, () => ({ open: 100, close: 100, high: 105, low: 95 }));
    const o = svc.compute(wide, 'LONG', 100, 98, 102, '1h', 1000)!;
    expect(o.stopFirstPct).toBe(100);
    expect(o.history.losses).toBe(o.history.trades);
  });

  it('shows the same odds every time for the same call', () => {
    const c = choppy(120);
    const a = svc.compute(c, 'LONG', 100, 98, 103, '15m')!;
    const b = svc.compute(c, 'LONG', 100, 98, 103, '15m')!;
    expect(a).toEqual(b);
    expect(a.replays).toBe(10_000);
    expect(a.targetFirstPct + a.stopFirstPct + a.neitherPct).toBeCloseTo(100, 5);
    expect(a.horizonBars).toBe(16);
  });

  it('gives each timeframe a horizon that matches its hold period', () => {
    expect(horizonBarsFor('15m')).toBe(16);
    expect(horizonBarsFor('1D')).toBe(10);
    expect(horizonBarsFor('4h')).toBe(18);
    expect(horizonBarsFor('odd')).toBe(20);
  });

  it('reads saved candle rows', () => {
    expect(TradeOddsService.fromRows([[1, 10, 12, 9, 11, 100]])).toEqual([{ open: 10, high: 12, low: 9, close: 11 }]);
    expect(TradeOddsService.fromRows(undefined)).toEqual([]);
  });
});
