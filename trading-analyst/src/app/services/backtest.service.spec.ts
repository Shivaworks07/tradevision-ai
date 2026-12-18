import { TestBed } from '@angular/core/testing';
import { provideHttpClient, withXhr } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { BacktestService, BacktestConfig } from './backtest.service';
import { OHLCV, TradeCall } from './ta-engine.service';

/**
 * Covers BacktestService's execution-modeling behavior, exercised directly against
 * simulateTrade/runStrategyAsync (both private, reached via `as any`): SL-first on an
 * ambiguous bar, T1-only exit (never T2/T3), fee/slippage modeling on both legs, and the
 * fixed-fractional equity-curve math, plus how server-engine signals are turned into trades.
 */
describe('BacktestService', () => {
  let service: BacktestService;

  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(withXhr()), provideHttpClientTesting()] });
    service = TestBed.inject(BacktestService);
  });

  function candle(time: number, open: number, high: number, low: number, close: number): OHLCV {
    return { time, open, high, low, close, volume: 1000 };
  }

  function baseConfig(overrides: Partial<BacktestConfig> = {}): BacktestConfig {
    return {
      symbol: 'BTC', market: 'CRYPTO', timeframe: '1h', startYear: 2024, endYear: 2024,
      riskPerTrade: 1, minConfidence: 0, useSMC: false, useVP: false, useRegime: false,
      regimeFilter: [], ...overrides
    };
  }

  function baseCall(overrides: Partial<TradeCall> = {}): TradeCall {
    return {
      direction: 'LONG', signal: 'BUY', confidence: 75,
      entry: 100, stopLoss: 95, target1: 110, target2: 120, target3: 130,
      atr: 1, atrPct: 1, rsi: 50, rsiZone: '', macdLine: 0, macdSignal: 0, macdHist: 0, macdBull: true,
      ema9: 100, ema20: 100, ema50: 100, ema200: 100, trendEMA: '', bbUpper: 0, bbMid: 0, bbLower: 0, bbSignal: '',
      vwap: 0, vwapSignal: '', stochK: 0, stochD: 0, stochZone: '', adx: 0, adxTrend: '', williamsR: 0, williamsZone: '',
      obv: 0, obvSignal: '', volumeSignal: '', volumeRatio: 1, patterns: [], supports: [], resistances: [],
      rrRatio: '2', riskPct: 1, timeframe: '1h', risk: 'LOW', summary: '', lastUpdated: '',
      bullReasons: ['a', 'b'], bearReasons: [],
      ...overrides
    } as TradeCall;
  }

  describe('simulateTrade (private, reached via `as any` -- see this file\'s own header comment)', () => {
    it('SL-first: a candle that touches BOTH the stop and T1 (and even T2/T3) is scored HIT_SL, never a target', () => {
      const call = baseCall({ direction: 'LONG', entry: 100, stopLoss: 95, target1: 105, target2: 110, target3: 115 });
      const candles: OHLCV[] = [
        candle(0, 100, 101, 99, 100), // entry candle
        // Next candle's range touches SL (95) AND every target up to T3 (115) -- an honest
        // backtest cannot know which was hit first intrabar, so this must be scored HIT_SL.
        candle(1, 100, 116, 94, 100),
      ];
      const trade = (service as any).simulateTrade(candles, 0, call, baseConfig());
      expect(trade.result).toBe('HIT_SL');
    });

    it('T1-only exit: a later candle reaching T2/T3 (with no SL touch anywhere) is still scored HIT_T1, never HIT_T2/HIT_T3', () => {
      const call = baseCall({ direction: 'LONG', entry: 100, stopLoss: 95, target1: 105, target2: 110, target3: 115 });
      const candles: OHLCV[] = [
        candle(0, 100, 101, 99, 100),
        candle(1, 100, 106, 99, 105),  // touches T1 only
        candle(2, 105, 116, 104, 115), // would have touched T2/T3 too, but the trade already exited at T1
      ];
      const trade = (service as any).simulateTrade(candles, 0, call, baseConfig());
      expect(trade.result).toBe('HIT_T1');
      expect(trade.holdBars).toBe(1); // exited on the T1 candle, never reached candle 2
    });

    it('fees and slippage: a HIT_T1 LONG trade nets LESS than the raw (entry, T1) price move once slippage + round-trip fees are applied', () => {
      const call = baseCall({ direction: 'LONG', entry: 100, stopLoss: 95, target1: 105, target2: 110, target3: 115 });
      const candles: OHLCV[] = [
        candle(0, 100, 101, 99, 100),
        candle(1, 100, 106, 99, 105),
      ];
      const trade = (service as any).simulateTrade(candles, 0, call, baseConfig());
      const rawPnlPct = (105 - 100) / 100 * 100; // 5% if there were zero costs
      expect(trade.pnlPct).toBeLessThan(rawPnlPct);
      // Entry/exit prices recorded on the trade itself must reflect the slippage-adjusted fills,
      // not the raw signal/target levels.
      expect(trade.entryPrice).toBeGreaterThan(100); // LONG entry slips worse (higher)
      expect(trade.exitPrice).toBeLessThan(105);      // LONG exit slips worse (lower)
    });

    it('a SHORT trade applies slippage in the opposite (mirrored) direction from a LONG trade', () => {
      const call = baseCall({ direction: 'SHORT', entry: 100, stopLoss: 105, target1: 95, target2: 90, target3: 85 });
      const candles: OHLCV[] = [
        candle(0, 100, 101, 99, 100),
        candle(1, 100, 101, 94, 95),
      ];
      const trade = (service as any).simulateTrade(candles, 0, call, baseConfig());
      expect(trade.result).toBe('HIT_T1');
      expect(trade.entryPrice).toBeLessThan(100); // SHORT entry slips worse (lower)
      expect(trade.exitPrice).toBeGreaterThan(95); // SHORT exit (buy-to-cover) slips worse (higher)
    });
  });

  describe('position sizing (applyTrade)', () => {
    it('risks riskPerTrade% at the stop: a 1.5R win at 2% risk adds 3% (wide stop, no cap)', () => {
      // Stop 10% away: 2% risk needs a position of 20% of equity, well within the balance.
      const trade = { entryPrice: 100, stopLoss: 90, pnlPct: 15, pnlR: 1.5 } as any;
      expect(BacktestService.applyTrade(100, trade, baseConfig({ riskPerTrade: 2 }))).toBeCloseTo(103, 6);
    });

    it('caps the position at the balance, as live spot trading does, when the stop is tight', () => {
      // Stop 0.5% away: 2% risk would need 400% of equity. Live caps it at 98%, so a +2% move
      // earns about 1.96%, not the 8% an uncapped 4R would claim.
      const trade = { entryPrice: 100, stopLoss: 99.5, pnlPct: 2, pnlR: 4 } as any;
      expect(BacktestService.applyTrade(100, trade, baseConfig({ riskPerTrade: 2 }))).toBeCloseTo(101.96, 6);
    });

    it('a loss on a capped position is the price move on that capped size', () => {
      const trade = { entryPrice: 100, stopLoss: 99.5, pnlPct: -0.8, pnlR: -1.6 } as any;
      expect(BacktestService.applyTrade(100, trade, baseConfig({ riskPerTrade: 2 }))).toBeCloseTo(100 - 0.784, 6);
    });
  });

  describe('buy-and-hold comparison', () => {
    it('buys at the first open and sells at the last close, paying the same fees and slippage', () => {
      const candles = [candle(0, 100, 101, 99, 100), candle(1, 100, 130, 100, 120), candle(2, 120, 121, 90, 110)];
      const hold = BacktestService.buyAndHold(candles);
      const entry = 100 * 1.0005, exit = 110 * 0.9995;
      expect(hold.pnlPct).toBeCloseTo(+((exit - entry) / entry * 100 - 0.2).toFixed(2), 6);
      // Worst fall on closes: from 120 down to 110.
      expect(hold.maxDrawdownPct).toBeCloseTo(8.33, 2);
    });

    it('every result reports it, and says plainly when holding would have done better', () => {
      const flat = (i: number) => candle(i, 100, 101, 99, 100);
      const candles = Array.from({ length: 302 }, (_, i) => flat(i));
      candles[301] = candle(301, 100, 151, 99, 150); // the coin rises 50% at the end
      const signal = { time: 298, signal: 'BUY', confidence: 70, stopLoss: 95, target1: 101.5, target2: 120, target3: 130 };
      const result = (service as any).simulateServerSignals(candles, [signal], baseConfig());
      expect(result.buyHoldPnlPct).toBeGreaterThan(40);
      expect(result.beatsBuyHold).toBeFalse();
      expect(result.summary).toContain('Buying and holding over the same period');
      expect(result.summary).toContain('holding would have been the better choice');
      expect(result.timeInMarketPct).toBeGreaterThan(0);
    });

    it('credits the strategy when it beat holding', () => {
      expect(BacktestService.versusHold(12, 5, { pnlPct: 4, maxDrawdownPct: 20 })).toContain('The strategy did better.');
      expect(BacktestService.versusHold(2, 5, { pnlPct: 4, maxDrawdownPct: 20 })).toContain('Holding would have made more, though');
      expect(BacktestService.versusHold(2, 15, { pnlPct: 4, maxDrawdownPct: 20 })).toContain('holding would have been the better choice');
    });
  });

  describe('result disclaimer', () => {
    it('emptyResult (via a run producing zero trades) always carries the engine-parity disclaimer in its summary', () => {
      expect((service as any).emptyResult(baseConfig({ market: 'STOCK' }), []).summary)
        .toContain('different signal engine than live trading');
      expect((service as any).emptyResult(baseConfig(), []).summary).toContain('live server engine');
    });
  });

  describe('server-engine signals (crypto)', () => {
    // 298 warm-up candles, then: signal candle, fill candle, 60 quiet candles, target candle.
    const flat = (i: number) => candle(i, 100, 101, 99, 100);
    const series = () => {
      const all = Array.from({ length: 298 + 63 }, (_, i) => flat(i));
      all[299] = candle(299, 102, 103, 101, 102); // the fill candle opens above the signal close
      all[360] = candle(360, 100, 111, 99, 110);
      return all;
    };
    const signal = { time: 298, signal: 'BUY', confidence: 70, stopLoss: 95, target1: 110, target2: 120, target3: 130 };

    it('fills at the next open and holds past 50 candles until the target, as live does', () => {
      const result = (service as any).simulateServerSignals(series(), [signal], baseConfig());
      expect(result.totalTrades).toBe(1);
      expect(result.trades[0].entryPrice).toBeCloseTo(102 * 1.0005, 6);
      expect(result.trades[0].result).toBe('HIT_T1');
      expect(result.trades[0].holdBars).toBe(62);
      expect(result.totalCandles).toBe(63); // warm-up candles are not part of the tested range
    });

    it('takes no trade when the price already left the stop-to-target range at the fill', () => {
      const candles = series();
      candles[299] = candle(299, 111, 112, 110, 111);
      expect((service as any).simulateServerSignals(candles, [signal], baseConfig()).totalTrades).toBe(0);
    });

    it('asks the server for signals, not the browser engine', () => {
      const http = TestBed.inject(HttpTestingController);
      let trades = -1;
      (service as any).runServerStrategy(series(), baseConfig({ minConfidence: 65 }))
        .subscribe((r: any) => trades = r.totalTrades);
      const req = http.expectOne(r => r.url.endsWith('/backtest/signals'));
      expect(req.request.body.minConfidence).toBe(65);
      expect(req.request.body.candles.length).toBe(361);
      req.flush({ data: [signal] });
      expect(trades).toBe(1);
    });
  });

  describe('settings comparison (sweep)', () => {
    const flat = (i: number) => candle(i, 100, 101, 99, 100);
    // 298 warm-up candles + 1000: tuning is the first 700 tradable candles, held back the last 300.
    const series = () => {
      const all = Array.from({ length: 1298 }, (_, i) => flat(i));
      all[501] = candle(501, 100, 111, 99, 110);   // the tuning-period signal at 499 reaches its target
      all[1101] = candle(1101, 100, 111, 99, 110); // the held-back signal at 1099 reaches its target
      return all;
    };
    const sig = (time: number, confidence: number, scanConfidence: number) =>
      ({ time, signal: 'BUY', confidence, scanConfidence, stopLoss: 95, target1: 110, target2: 120, target3: 130 });

    it('judges each level on the held-back part separately, and needs both windows to reach the level', () => {
      const rows = service.sweepCoin('BTC', series(), [sig(499, 70, 70), sig(1099, 60, 80)], [55, 65], baseConfig(), 30);
      expect(rows.map(r => [r.confidence, r.tune.trades, r.test.trades])).toEqual([[55, 1, 1], [65, 1, 0]]);
      expect(rows[0].test.pnlPct).toBeGreaterThan(0);
      expect(rows[0].test.from).toBeTruthy();
    });

    it('a trade still open when tuning ends is closed there, never using held-back candles', () => {
      const candles = Array.from({ length: 1298 }, (_, i) => flat(i));
      candles[1100] = candle(1100, 100, 111, 99, 110); // would only hit the target in the held-back part
      const [row] = service.sweepCoin('BTC', candles, [sig(990, 70, 70)], [55], baseConfig(), 30);
      expect(row.tune.trades).toBe(1);
      expect(row.tune.pnlPct).toBeLessThan(0); // closed flat at the end of tuning, minus costs
      expect(row.test.trades).toBe(0);
    });

    const stats = (pnlPct: number, trades: number, buyHoldPnlPct = 0) =>
      ({ trades, winRate: 50, pnlPct, maxDrawdownPct: 5, profitFactor: 1.2, buyHoldPnlPct, from: '', to: '' });

    it('picks the level on tuning results only, ignoring levels with too few trades, and calls it reliable only when it holds up', () => {
      const result = BacktestService.summarizeSweep([
        { symbol: 'BTC', confidence: 60, tune: stats(30, 40), test: stats(8, 25, 3), chosen: false },
        { symbol: 'BTC', confidence: 70, tune: stats(90, 4), test: stats(50, 2, 3), chosen: false },   // too few tuning trades
        { symbol: 'BTC', confidence: 75, tune: stats(10, 20), test: stats(40, 30, 3), chosen: false },  // great held back, but not chosen
      ], '4h', 30);
      expect(result.coins[0].chosen).toBe(60);
      expect(result.coins[0].reliable).toBeTrue();
      expect(result.rows.filter(r => r.chosen).map(r => r.confidence)).toEqual([60]);
      expect(result.verdict).toContain('held up');
    });

    it('says so plainly when nothing holds up, or when results are mixed', () => {
      const none = BacktestService.summarizeSweep([
        { symbol: 'BTC', confidence: 60, tune: stats(30, 40), test: stats(-4, 25, 3), chosen: false },
        { symbol: 'ETH', confidence: 60, tune: stats(20, 40), test: stats(2, 25, 9), chosen: false },
      ], '4h', 30);
      expect(none.coins.map(c => c.reliable)).toEqual([false, false]);
      expect(none.coins[1].reason).toContain('less than holding');
      expect(none.verdict).toContain('No setting held up');

      const mixed = BacktestService.summarizeSweep([
        { symbol: 'BTC', confidence: 60, tune: stats(30, 40), test: stats(10, 25, 3), chosen: false },
        { symbol: 'ETH', confidence: 70, tune: stats(20, 40), test: stats(-1, 25, 9), chosen: false },
      ], '4h', 30);
      expect(mixed.commonLevel).toBeNull();
      expect(mixed.verdict).toContain('1 of 2 coins');

      const fewTrades = BacktestService.summarizeSweep([
        { symbol: 'SOL', confidence: 60, tune: stats(30, 40), test: stats(10, 5, 3), chosen: false },
      ], '4h', 30);
      expect(fewTrades.coins[0].reliable).toBeFalse();
      expect(fewTrades.coins[0].reason).toContain('too few to judge');
    });

    it('asks the server once per coin, at the lowest level', () => {
      const http = TestBed.inject(HttpTestingController);
      let result: any;
      service.sweep(['BTC'], [70, 60], baseConfig({ timeframe: '1d', startYear: 2024, endYear: 2024 })).subscribe(r => result = r);
      const day = 86_400_000;
      const from = Date.UTC(2024, 0, 1) - 298 * day;
      // One page of 1000 daily candles already reaches past the end of 2024, so no second page is asked for.
      http.expectOne(r => r.url.includes('/api/v3/klines'))
        .flush(Array.from({ length: 1000 }, (_, i) => [from + i * day, '100', '101', '99', '100', '1']));
      const signals = http.expectOne(r => r.url.endsWith('/backtest/signals'));
      expect(signals.request.body.minConfidence).toBe(60);
      signals.flush({ data: [] });
      expect(result.rows.map((r: any) => r.confidence)).toEqual([60, 70]);
      http.verify();
    });
  });

  describe('history download', () => {
    const klines = (from: number, n: number) => Array.from({ length: n }, (_, i) =>
      [from + i * 3600000, '1', '1', '1', '1', '1']);

    it('pages through the whole range instead of stopping after five requests', () => {
      const http = TestBed.inject(HttpTestingController);
      let candles: OHLCV[] = [];
      (service as any).fetchCryptoHistory('BTC', '1h', 2022, 2023).subscribe((c: OHLCV[]) => candles = c);
      let from = Date.UTC(2022, 0, 1);
      for (let page = 0; page < 18; page++) {
        const n = page < 17 ? 1000 : 520; // 17,520 hourly candles in two years
        http.expectOne(r => r.url.includes(`startTime=`)).flush(klines(from, n));
        from += n * 3600000;
      }
      http.verify();
      expect(candles.length).toBe(17520);
    });

    it('fails the run when a page fails, rather than backtesting a shortened history', () => {
      const http = TestBed.inject(HttpTestingController);
      let error = '';
      (service as any).fetchCryptoHistory('BTC', '1h', 2022, 2023).subscribe({ error: (e: Error) => error = e.message });
      http.expectOne(() => true).flush(klines(Date.UTC(2022, 0, 1), 1000));
      http.expectOne(() => true).flush('boom', { status: 500, statusText: 'Server Error' });
      expect(error).toContain('Could not download all candles');
    });
  });

  it('records a server-signal entry on the candle it filled on, not the signal candle', () => {
    const flat = (i: number) => candle(i, 100, 101, 99, 100);
    const candles = Array.from({ length: 302 }, (_, i) => flat(i));
    const signal = { time: 298, signal: 'BUY', confidence: 70, stopLoss: 95, target1: 110, target2: 120, target3: 130 };
    const result = (service as any).simulateServerSignals(candles, [signal], baseConfig());
    expect(result.trades[0].entryTime).toBe(299);
  });

  describe('stock history', () => {
    const stock = (o: Partial<BacktestConfig> = {}) => baseConfig({ symbol: 'RELIANCE', market: 'STOCK', timeframe: '1d', ...o });
    const at = (iso: string) => Date.parse(iso) / 1000;

    it('asks Yahoo for the chosen years, with earlier candles for warm-up', () => {
      const http = TestBed.inject(HttpTestingController);
      (service as any).fetchStockHistory('RELIANCE', '1d', '2022', '2023').subscribe();
      const url = new URL(http.expectOne(() => true).request.url, 'http://x');
      expect(+url.searchParams.get('period1')!).toBe(at('2022-01-01T00:00:00Z') - 120 * 86400);
      expect(+url.searchParams.get('period2')!).toBe(at('2024-01-01T00:00:00Z') - 1);
    });

    it('refuses years Yahoo no longer has intraday candles for', () => {
      let error = '';
      (service as any).fetchStockHistory('RELIANCE', '15m', 2022, 2022).subscribe({ error: (e: Error) => error = e.message });
      expect(error).toContain('about the last 59 days');
      TestBed.inject(HttpTestingController).verify();
    });

    it('builds 4h candles from the 1h ones, two per NSE day', () => {
      const hours = ['09:15', '10:15', '11:15', '12:15', '13:15', '14:15', '15:15'];
      const hourly = ['2024-03-04', '2024-03-05'].flatMap(d => hours.map((h, i) =>
        candle(at(`${d}T${h}:00+05:30`), 100 + i, 110 + i, 90 - i, 101 + i)));
      const bars = (service as any).toFourHour(hourly);
      expect(bars.length).toBe(4);
      expect(bars[0]).toEqual({ time: at('2024-03-04T09:15:00+05:30'), open: 100, high: 113, low: 87, close: 104, volume: 4000 });
      expect(bars[1].time).toBe(at('2024-03-04T13:15:00+05:30'));
      expect(bars[1].volume).toBe(3000);
    });

    it('looks for signals from the start year up to the second-last candle', done => {
      const newYear = at('2024-01-01T00:00:00Z');
      const candles = Array.from({ length: 80 }, (_, i) => candle(newYear + (i - 60) * 86400, 100, 101, 99, 100));
      const seen: number[] = [];
      spyOn(service as any, 'generateSignal').and.callFake(((c: OHLCV[]) => { seen.push(c[c.length - 1].time); return null; }) as any);

      (service as any).runStockStrategy(candles, stock()).subscribe((r: any) => {
        expect(seen[0]).toBe(newYear);
        expect(seen[seen.length - 1]).toBe(candles[78].time);
        expect(r.totalCandles).toBe(20);
        done();
      });
    });
  });
});
