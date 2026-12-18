import { MarketRegimeService } from './market-regime.service';
import { OHLCV } from './ta-engine.service';

describe('MarketRegimeService', () => {
  const svc = new MarketRegimeService();
  const candles = (n: number): OHLCV[] =>
    Array.from({ length: n }, (_, i) => {
      const c = 100 + Math.sin(i / 5) * 3 + i * 0.1;
      return { time: i * 3600, open: c, high: c + 1, low: c - 1, close: c, volume: 1000 + i };
    });

  it('returns a neutral answer for short history instead of recursing forever', () => {
    for (const n of [0, 1, 49]) {
      const r = svc.detect(candles(n), 'NEWCOIN');
      expect(r.regime).toBe('RANGING');
      expect(r.confidence).toBe(0);
      expect(r.summary).toContain('NEWCOIN');
      expect(r.warnings.length).toBeGreaterThan(0);
      expect(r.strategy.type).toBeTruthy();
    }
  });

  it('classifies a full series', () => {
    const r = svc.detect(candles(300), 'BTCUSDT');
    expect(r.confidence).toBeGreaterThan(0);
    expect(r.label).toBeTruthy();
  });
});
