import { Injectable, inject } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Observable, of, from, map, catchError, switchMap, concatMap, expand, reduce, throwError, EMPTY } from 'rxjs';
import { environment } from '../../environments/environment';
import { TaEngineService, OHLCV, TradeCall } from './ta-engine.service';
import { SmcEngineService } from './smc-engine.service';
import { VolumeProfileService } from './volume-profile.service';
import { MarketRegimeService } from './market-regime.service';
import { binancePair, currentNseSymbol } from '../shared/symbols';

export interface BacktestTrade {
  entryTime:    number;
  exitTime:     number;
  entryPrice:   number;
  exitPrice:    number;
  direction:    'LONG' | 'SHORT';
  signal:       string;
  confidence:   number;
  stopLoss:     number;
  target1:      number;
  target2:      number;
  target3:      number;
  result:       'HIT_T1' | 'HIT_T2' | 'HIT_T3' | 'HIT_SL' | 'EXPIRED';
  pnlPct:       number;       // % gain or loss
  pnlR:         number;       // gain/loss in R multiples
  holdBars:     number;       // how many candles held
  regime?:      string;
  smcBias?:     string;
  vpLocation?:  string;
}

export interface BacktestResult {
  symbol:           string;
  timeframe:        string;
  startDate:        string;
  endDate:          string;
  totalCandles:     number;
  coveragePct:      number | null;   // crypto only: candles received / candles the span should contain
  totalTrades:      number;
  winningTrades:    number;
  losingTrades:     number;
  winRate:          number;
  // P&L
  totalPnlPct:      number;
  totalPnlR:        number;
  avgWinPct:        number;
  avgLossPct:       number;
  avgWinR:          number;
  avgLossR:         number;
  // Risk metrics
  sharpeRatio:      number;
  sortinoRatio:     number;
  profitFactor:     number;
  maxDrawdownPct:   number;
  maxDrawdownR:     number;
  expectancy:       number;   // avg R per trade
  calmarRatio:      number;   // annualized return / max drawdown
  // Streaks
  // Buy-and-hold: the same coin bought at the first candle and sold at the last, same costs
  buyHoldPnlPct:         number;
  buyHoldMaxDrawdownPct: number;
  beatsBuyHold:          boolean;
  timeInMarketPct:       number;   // share of the candles a position was open
  maxWinStreak:     number;
  maxLossStreak:    number;
  avgHoldBars:      number;
  // Equity curve
  equityCurve:      { time: number; equity: number; drawdown: number }[];
  // Trades list
  trades:           BacktestTrade[];
  // Per-regime stats
  regimeStats:      { regime: string; trades: number; winRate: number; avgR: number }[];
  // Monthly stats
  monthlyStats:     { month: string; trades: number; winRate: number; pnlPct: number }[];
  summary:          string;
}

/** A signal the server's live engine would have acted on (POST /api/backtest/signals). */
export interface ServerSignal {
  time: number; signal: string; confidence: number;
  stopLoss: number; target1: number; target2: number; target3: number;
  scanConfidence?: number;   // the scanner window's confidence; live needs both to reach the threshold
}

/** One coin at one confidence level, on the tuning part and on the held-back part of its history. */
export interface SweepStats {
  trades: number; winRate: number; pnlPct: number; maxDrawdownPct: number;
  profitFactor: number; buyHoldPnlPct: number; from: string; to: string;
}
export interface SweepRow { symbol: string; confidence: number; tune: SweepStats; test: SweepStats; chosen: boolean; }
export interface SweepCoin {
  symbol: string;
  chosen: number;           // the confidence level that did best on the tuning part
  test: SweepStats;         // how that level then did on the held-back part
  reliable: boolean;        // made money there, beat holding there, with enough trades to mean something
  reason: string;
}
export interface SweepResult {
  timeframe: string; holdOutPct: number; rows: SweepRow[]; coins: SweepCoin[];
  commonLevel: number | null;  // the level chosen for every coin, when they agree
  verdict: string;
}

export interface BacktestConfig {
  symbol:         string;       // e.g. BTC, ETH, RELIANCE
  market:         'CRYPTO' | 'STOCK' | 'FOREX';
  timeframe:      string;       // 1h, 4h, 1d
  startYear:      number;       // e.g. 2020
  endYear:        number;       // e.g. 2024
  riskPerTrade:   number;       // % per trade (1.0 = 1%)
  minConfidence:  number;       // only take signals above this (e.g. 60)
  useSMC:         boolean;
  useVP:          boolean;
  useRegime:      boolean;
  regimeFilter:   string[];     // only trade these regimes, empty = all
}

/**
 * Estimates how a strategy would have performed on historical candles. Crypto signals come from
 * the server's live engine (HistoricalReplayService); stocks and forex, which are not traded live,
 * use this app's TypeScript engines. The simulation models fees and slippage, exits only at the
 * stop or T1 (all a live OCO can capture) and compounds equity by each trade's R-multiple.
 */
@Injectable({ providedIn: 'root' })
export class BacktestService {
  private http   = inject(HttpClient);
  private ta     = inject(TaEngineService);
  private smc    = inject(SmcEngineService);
  private vp     = inject(VolumeProfileService);
  private regime = inject(MarketRegimeService);

  // Matches PaperBrokerAdapter.java's own simulated-fill constants (SIMULATED_TAKER_FEE_RATE /
  // SIMULATED_SLIPPAGE_RATE) so a paper run and a backtest run of the same strategy at least
  // model execution costs consistently, even though their signal-generation engines differ.
  private static readonly FEE_RATE      = 0.001;   // 0.10% taker fee, per side (entry + exit)
  private static readonly SLIPPAGE_RATE = 0.0005;  // 0.05% adverse slippage, per side
  // Spot trading cannot borrow: like AutoTradeService.sizePosition, a position may use at most
  // the free balance less a 2% buffer, however tight the stop makes the risk-based size.
  private static readonly MAX_POSITION_FRACTION = 0.98;

  private static readonly LOOKBACK      = 1000;
  private static readonly WARMUP        = 50;
  // Kept a day or two inside Yahoo's limits (60 days up to 30m, 730 days for 1h).
  private static readonly YAHOO_DAYS_KEPT: Record<string, number> = { '15m': 59, '30m': 59, '1h': 728, '4h': 728 };
  // Calendar days fetched before the start year, enough for WARMUP candles.
  private static readonly YAHOO_WARMUP_DAYS: Record<string, number> = { '15m': 7, '30m': 12, '1h': 20, '4h': 60, '1d': 120 };

  // Must match HistoricalReplayService.SCAN_WINDOW: the candles the server needs per decision.
  private static readonly SERVER_WINDOW = 299;
  private static readonly SERVER_CHUNK  = 2000; // new candles per request (server cap is 2500)
  private static readonly INTERVAL_MS: Record<string, number> =
    { '15m': 900_000, '30m': 1_800_000, '1h': 3_600_000, '4h': 14_400_000, '1d': 86_400_000 };

  // Progress callback
  progress = 0;
  progressMessage = '';

  run(config: BacktestConfig): Observable<BacktestResult> {
    this.progress = 0;
    this.progressMessage = `Fetching historical data for ${config.symbol}...`;
    return this.fetchAllCandles(config).pipe(
      switchMap(candles => {
        if (candles.length < 100) throw new Error('Not enough historical data — check symbol name');
        this.progressMessage = `Analyzing ${candles.length} candles...`;
        if (config.market === 'CRYPTO') return this.runServerStrategy(candles, config);
        // Run in async chunks to keep browser responsive
        return this.runStockStrategy(candles, config);
      })
    );
  }

  /** Earlier candles only warm up the indicators; trades are taken from the chosen start year on. */
  private runStockStrategy(candles: OHLCV[], config: BacktestConfig): Observable<BacktestResult> {
    const rangeStart = Date.UTC(+config.startYear, 0, 1) / 1000;
    const inRange = candles.findIndex(c => c.time >= rangeStart);
    // At least WARMUP candles come before the first signal, even when the download could not reach back that far.
    const first = Math.max(inRange, BacktestService.WARMUP);
    if (inRange < 0 || first >= candles.length - 1) {
      return throwError(() => new Error('Not enough history in the chosen years for this symbol and timeframe.'));
    }
    return this.runStrategyAsync(candles, config, first).pipe(map(result => {
      // Say so when the run starts well after the year asked for (short Yahoo history, or a later listing).
      if (candles[first].time - rangeStart <= 20 * 86400) return result;
      const from = new Date(candles[first].time * 1000).toLocaleDateString('en-IN');
      return { ...result, summary: `Data for this run only allows testing from ${from}, not from January ${config.startYear}. ${result.summary}` };
    }));
  }

  private runServerStrategy(candles: OHLCV[], config: BacktestConfig): Observable<BacktestResult> {
    if (candles.length <= BacktestService.SERVER_WINDOW) {
      return throwError(() => new Error('Not enough history for this symbol and timeframe.'));
    }
    return this.serverSignals(candles, config.minConfidence, (n, total) => {
      this.progress = Math.round(n / total * 90);
      this.progressMessage = `Running the live engine (${n + 1} of ${total})...`;
    }).pipe(map(signals => this.simulateServerSignals(candles, signals, config)));
  }

  /** Every signal the live engine gives on these candles at this threshold, asked for in pieces. */
  private serverSignals(candles: OHLCV[], minConfidence: number, onPiece: (n: number, total: number) => void): Observable<ServerSignal[]> {
    const warmup = BacktestService.SERVER_WINDOW - 1;
    const starts: number[] = [];
    for (let s = 0; s + warmup < candles.length; s += BacktestService.SERVER_CHUNK) starts.push(s);
    return from(starts).pipe(
      concatMap((s, n) => {
        onPiece(n, starts.length);
        return this.http.post<{ data: ServerSignal[] }>(`${environment.apiUrl}/backtest/signals`, {
          candles: candles.slice(s, s + warmup + BacktestService.SERVER_CHUNK),
          minConfidence,
        }).pipe(catchError(() => throwError(() => new Error('The server could not run the backtest. Sign in and try again.'))));
      }),
      reduce((all, res) => all.concat(res.data), [] as ServerSignal[])
    );
  }

  // ── Settings comparison ────────────────────────────────────

  /** Held-back results need this many trades before they say anything. */
  static readonly MIN_TEST_TRADES = 20;

  /**
   * Runs several coins at several confidence levels in one go, honestly: each coin's history is
   * split in time, the best level is chosen on the earlier part only (tuning), and is then judged
   * on the later part it never saw (held back). A level that only looks good on the data it was
   * chosen on is the usual way backtests fool people.
   */
  sweep(symbols: string[], levels: number[], base: BacktestConfig, holdOutPct = 30): Observable<SweepResult> {
    const sorted = [...new Set(levels)].sort((a, b) => a - b);
    if (!symbols.length || !sorted.length) return throwError(() => new Error('Choose at least one coin and one confidence level.'));
    const rows: SweepRow[] = [];
    return from(symbols).pipe(
      concatMap((symbol, i) => {
        this.progressMessage = `${symbol}: downloading history (${i + 1} of ${symbols.length})...`;
        return this.fetchCryptoHistory(symbol, base.timeframe, base.startYear, base.endYear).pipe(
          switchMap(candles => {
            if (candles.length < BacktestService.SERVER_WINDOW + 200) {
              return throwError(() => new Error(`Not enough ${symbol} history for this timeframe and years.`));
            }
            return this.serverSignals(candles, sorted[0], (n, total) => {
              this.progress = Math.round((i + n / total) / symbols.length * 95);
              this.progressMessage = `${symbol}: running the live engine (${n + 1} of ${total})...`;
            }).pipe(map(signals => rows.push(...this.sweepCoin(symbol, candles, signals, sorted, base, holdOutPct))));
          })
        );
      }),
      reduce(() => null, null),
      map(() => {
        this.progress = 100;
        this.progressMessage = 'Comparison complete';
        return BacktestService.summarizeSweep(rows, base.timeframe, holdOutPct);
      })
    );
  }

  /** Package-visible for tests: one coin's rows, from candles and its signals at the lowest level. */
  sweepCoin(symbol: string, candles: OHLCV[], signals: ServerSignal[], levels: number[], base: BacktestConfig, holdOutPct: number): SweepRow[] {
    const warmup = BacktestService.SERVER_WINDOW - 1;
    const split = warmup + Math.floor((candles.length - warmup) * (1 - holdOutPct / 100));
    const tuneCandles = candles.slice(0, split);
    const testCandles = candles.slice(split - warmup); // the held-back part, with the warm-up the engine needs before it
    const span = (c: OHLCV[]) => ({ from: BacktestService.day(c[warmup]), to: BacktestService.day(c[c.length - 1]) });
    const tuneSpan = span(tuneCandles), testSpan = span(testCandles);
    const stats = (r: BacktestResult, when: { from: string; to: string }): SweepStats => ({
      trades: r.totalTrades, winRate: r.winRate, pnlPct: r.totalPnlPct, maxDrawdownPct: r.maxDrawdownPct,
      profitFactor: r.profitFactor, buyHoldPnlPct: r.buyHoldPnlPct, ...when,
    });
    return levels.map(level => {
      const kept = signals.filter(s => s.confidence >= level && (s.scanConfidence ?? s.confidence) >= level);
      const config = { ...base, symbol, minConfidence: level };
      return {
        symbol, confidence: level, chosen: false,
        tune: stats(this.simulateServerSignals(tuneCandles, kept, config), tuneSpan),
        test: stats(this.simulateServerSignals(testCandles, kept, config), testSpan),
      };
    });
  }

  static summarizeSweep(rows: SweepRow[], timeframe: string, holdOutPct: number): SweepResult {
    const coins: SweepCoin[] = [];
    for (const symbol of [...new Set(rows.map(r => r.symbol))]) {
      const mine = rows.filter(r => r.symbol === symbol);
      // Chosen on the tuning part only. Levels with almost no trades are not worth choosing.
      const candidates = mine.filter(r => r.tune.trades >= 10);
      const best = (candidates.length ? candidates : mine).reduce((a, b) => b.tune.pnlPct > a.tune.pnlPct ? b : a);
      best.chosen = true;
      const t = best.test;
      const reason = t.trades < BacktestService.MIN_TEST_TRADES
        ? `only ${t.trades} trades in the held-back part, too few to judge`
        : t.pnlPct <= 0 ? `lost ${Math.abs(t.pnlPct).toFixed(1)}% on the held-back part`
        : t.pnlPct <= t.buyHoldPnlPct ? `made ${t.pnlPct.toFixed(1)}% on the held-back part, less than holding (${t.buyHoldPnlPct.toFixed(1)}%)`
        : `made ${t.pnlPct.toFixed(1)}% on the held-back part, more than holding (${t.buyHoldPnlPct.toFixed(1)}%)`;
      coins.push({ symbol, chosen: best.confidence, test: t, reason,
        reliable: t.trades >= BacktestService.MIN_TEST_TRADES && t.pnlPct > 0 && t.pnlPct > t.buyHoldPnlPct });
    }
    const levelsChosen = [...new Set(coins.map(c => c.chosen))];
    const commonLevel = coins.length > 1 && levelsChosen.length === 1 ? levelsChosen[0] : null;
    const good = coins.filter(c => c.reliable).length;
    const verdict = good === 0
      ? `No setting held up: on the ${holdOutPct}% of history held back from tuning, none of the chosen levels both made money and beat holding. Do not trade these settings live.`
      : good === coins.length && (coins.length === 1 || commonLevel !== null)
        ? `Confidence ${coins[0].chosen} held up on the held-back data for ${coins.length === 1 ? coins[0].symbol : 'every coin'}. Encouraging, not proof: confirm it in paper trading before risking money.`
        : `Mixed: the chosen setting held up for ${good} of ${coins.length} coins${commonLevel === null && coins.length > 1 ? ', and the best level differs from coin to coin' : ''}. That pattern usually means luck rather than an edge; paper trade before trusting it.`;
    return { timeframe, holdOutPct, rows, coins, commonLevel, verdict };
  }

  private static day(c?: OHLCV): string {
    return c ? new Date(c.time * 1000).toLocaleDateString('en-IN', { day: '2-digit', month: 'short', year: 'numeric' }) : '';
  }

  private simulateServerSignals(candles: OHLCV[], signals: ServerSignal[], config: BacktestConfig): BacktestResult {
    const byTime = new Map(signals.map(s => [s.time, s]));
    const trades: BacktestTrade[] = [];
    const equityCurve: { time:number; equity:number; drawdown:number }[] = [];
    let equity = 100, peak = 100;
    const first = BacktestService.SERVER_WINDOW - 1;

    for (let i = first; i < candles.length - 1; i++) {
      const s = byTime.get(candles[i].time);
      if (!s) continue;
      // The signal is known only at the close, so the market order fills at the next open.
      const entry = candles[i + 1].open;
      if (entry <= s.stopLoss || entry >= s.target1) continue;
      const call = { ...s, direction: 'LONG', entry } as unknown as TradeCall;
      // Live positions have no time limit by default: held until the stop, T1 or the end of data.
      const trade = this.simulateTrade(candles, i, call, config, candles.length);
      if (!trade) continue;
      trade.entryTime = candles[i + 1].time; // filled on the candle after the signal

      trades.push(trade);
      equity = BacktestService.applyTrade(equity, trade, config);
      peak = Math.max(peak, equity);
      equityCurve.push({ time: trade.entryTime, equity: +equity.toFixed(3), drawdown: +(((peak - equity) / peak) * 100).toFixed(2) });
      i += Math.max(0, trade.holdBars - 1); // one position at a time
    }
    return this.calcMetrics(trades, equityCurve, candles.slice(first), config);
  }

  private runStrategyAsync(candles: OHLCV[], config: BacktestConfig, first = BacktestService.WARMUP): Observable<BacktestResult> {
    return new Observable<BacktestResult>(observer => {
      const trades: BacktestTrade[] = [];
      let equity      = 100;
      const equityCurve: { time:number; equity:number; drawdown:number }[] = [];
      let peakEquity  = 100;
      let i = first;
      const total = candles.length - 1; // the last candle can only close a trade, not open one

      const processChunk = () => {
        const chunkSize = 50; // process 50 candles per frame
        const end = Math.min(i + chunkSize, total);

        for (; i < end; i++) {
          this.progress = Math.round((i / total) * 80);

          // A fixed window keeps each step the same cost; over the full history a long run would hang.
          const historicCandles = candles.slice(Math.max(0, i + 1 - BacktestService.LOOKBACK), i + 1);
          const call = this.generateSignal(historicCandles, config);

          if (!call || call.direction === 'WAIT') continue;
          if (call.confidence < config.minConfidence) continue;
          // Live crypto trading is long-only spot.
          if (config.market === 'CRYPTO' && call.direction === 'SHORT') continue;
          if (config.regimeFilter.length > 0 && call.regime) {
            if (!config.regimeFilter.includes(call.regime)) continue;
          }

          const trade = this.simulateTrade(candles, i, call, config);
          if (!trade) continue;

          trades.push(trade);
          equity = BacktestService.applyTrade(equity, trade, config);
          peakEquity = Math.max(peakEquity, equity);
          const drawdown = ((peakEquity - equity) / peakEquity) * 100;
          equityCurve.push({ time: trade.entryTime, equity: +equity.toFixed(3), drawdown: +drawdown.toFixed(2) });
          // One position at a time: the next signal is evaluated no earlier than the exit candle.
          i += Math.max(0, trade.holdBars - 1);
        }

        this.progressMessage = `Analyzed ${Math.round(i/total*100)}% of candles... (${trades.length} signals found)`;

        if (i < total) {
          // Schedule next chunk — yields to browser between chunks
          setTimeout(processChunk, 0);
        } else {
          // Done — calculate metrics
          this.progress = 90;
          this.progressMessage = 'Calculating performance metrics...';
          setTimeout(() => {
            try {
              const result = this.calcMetrics(trades, equityCurve, candles.slice(first), config);
              observer.next(result);
              observer.complete();
            } catch(e: any) {
              observer.error(e);
            }
          }, 50);
        }
      };

      setTimeout(processChunk, 10);
    });
  }

  /**
   * Sizes a position as live trading does: risk riskPerTrade% of equity at the stop, so a trade
   * changes equity by riskPerTrade% times its R-multiple, unless that position would cost more
   * than the account holds. Then it is capped, and the trade moves equity by its own price move
   * on the capped size (a tight stop no longer earns or loses more than the money available).
   */
  static applyTrade(equity: number, trade: BacktestTrade, config: BacktestConfig): number {
    const stopPct = Math.abs(trade.entryPrice - trade.stopLoss) / trade.entryPrice;
    const fraction = stopPct > 0
      ? Math.min((config.riskPerTrade / 100) / stopPct, BacktestService.MAX_POSITION_FRACTION)
      : 0;
    return equity * (1 + fraction * trade.pnlPct / 100);
  }

  /** Buying at the first candle's open and selling at the last close, paying the same fees and slippage. */
  static buyAndHold(candles: OHLCV[]): { pnlPct: number; maxDrawdownPct: number } {
    if (candles.length < 2) return { pnlPct: 0, maxDrawdownPct: 0 };
    const entry = candles[0].open * (1 + BacktestService.SLIPPAGE_RATE);
    const exit = candles[candles.length - 1].close * (1 - BacktestService.SLIPPAGE_RATE);
    const pnlPct = (exit - entry) / entry * 100 - BacktestService.FEE_RATE * 100 * 2;
    // On closes, like the strategy's own drawdown, which is measured as trades close.
    let peak = entry, maxDd = 0;
    for (const c of candles) {
      peak = Math.max(peak, c.close);
      maxDd = Math.max(maxDd, (peak - c.close) / peak * 100);
    }
    return { pnlPct: +pnlPct.toFixed(2), maxDrawdownPct: +maxDd.toFixed(2) };
  }

  private fetchAllCandles(config: BacktestConfig): Observable<OHLCV[]> {
    if (config.market === 'CRYPTO') {
      return this.fetchCryptoHistory(config.symbol, config.timeframe, config.startYear, config.endYear);
    } else if (config.market === 'STOCK') {
      return this.fetchStockHistory(config.symbol, config.timeframe, config.startYear, config.endYear);
    }
    return of([]);
  }

  // Binance returns at most 1000 candles per request, so page through the whole range. Any
  // failed page fails the run: a silently shortened history gives a misleading result.
  private fetchCryptoHistory(symbol: string, tf: string, startYear: number, endYear: number): Observable<OHLCV[]> {
    const binanceSymbol = binancePair(symbol);
    // Extra earlier candles so the first day of the chosen range already has a full window.
    const startTs = Date.UTC(+startYear, 0, 1)
      - (BacktestService.SERVER_WINDOW - 1) * (BacktestService.INTERVAL_MS[tf] ?? 0);
    const endTs   = Math.min(Date.UTC(+endYear + 1, 0, 1) - 1, Date.now());

    const page = (from: number) => this.http.get<any[]>(
      `/binance-spot/api/v3/klines?symbol=${binanceSymbol}&interval=${tf}&startTime=${from}&endTime=${endTs}&limit=1000`
    ).pipe(
      catchError(() => throwError(() => new Error(
        `Could not download all candles (failed at ${new Date(from).toISOString().slice(0, 10)}). Try again.`))),
      map(raw => {
        if (raw.length) {
          this.progressMessage = `Downloading ${symbol}: ${new Date(raw[raw.length - 1][0]).toISOString().slice(0, 10)}...`;
        }
        return raw;
      })
    );

    return page(startTs).pipe(
      expand(raw => raw.length === 1000 && raw[999][0] < endTs ? page(raw[999][0] + 1) : EMPTY),
      reduce((all, raw) => all.concat(raw.map(k => ({
        time:   Math.floor(k[0] / 1000),
        open:   parseFloat(k[1]),
        high:   parseFloat(k[2]),
        low:    parseFloat(k[3]),
        close:  parseFloat(k[4]),
        volume: parseFloat(k[5]),
      }))), [] as OHLCV[])
    );
  }

  private fetchStockHistory(symbol: string, tf: string, startYear: number, endYear: number): Observable<OHLCV[]> {
    const day = 86400;
    const now = Math.floor(Date.now() / 1000);
    const start = Date.UTC(+startYear, 0, 1) / 1000;
    const end = Math.min(Date.UTC(+endYear + 1, 0, 1) / 1000 - 1, now);
    if (end <= start) return throwError(() => new Error('The end year must not be before the start year.'));

    // Yahoo keeps only recent intraday candles and rejects requests reaching further back.
    const kept = BacktestService.YAHOO_DAYS_KEPT[tf];
    const earliest = kept ? now - kept * day : 0;
    if (end <= earliest) {
      return throwError(() => new Error(
        `Yahoo only keeps about the last ${kept} days of ${tf} candles. Choose a later year or the 1d timeframe.`));
    }
    const from = Math.max(start - BacktestService.YAHOO_WARMUP_DAYS[tf] * day, earliest);
    const interval = tf === '4h' ? '1h' : tf; // Yahoo has no 4h; it is built from 1h below

    return this.http.get<any>(
      `/yf-api/v8/finance/chart/${currentNseSymbol(symbol)}.NS?period1=${Math.floor(from)}&period2=${end}&interval=${interval}&events=div&lang=en-US`
    ).pipe(
      catchError(() => throwError(() => new Error('Could not download the stock history. Check the symbol and try again.'))),
      map(data => {
        if (!data?.chart?.result?.[0]) return [];
        const r = data.chart.result[0];
        const ts = r.timestamp || [];
        const q  = r.indicators?.quote?.[0] || {};
        const candles: OHLCV[] = ts.map((t: number, i: number) => ({
          time: t, open: q.open?.[i]||0, high: q.high?.[i]||0,
          low: q.low?.[i]||0, close: q.close?.[i]||0, volume: q.volume?.[i]||0,
        })).filter((c: OHLCV) => c.close > 0);
        return tf === '4h' ? this.toFourHour(candles) : candles;
      })
    );
  }

  /** NSE trades 9:15 to 15:30, so a day has two 4h candles: from 9:15 and from 13:15. */
  private toFourHour(hourly: OHLCV[]): OHLCV[] {
    const out: OHLCV[] = [];
    let lastKey = '';
    for (const c of hourly) {
      const ist = c.time + 19800;
      const key = `${Math.floor(ist / 86400)}:${Math.floor((ist % 86400 - 33300) / 14400)}`;
      const bar = out[out.length - 1];
      if (key !== lastKey) {
        out.push({ ...c });
        lastKey = key;
      } else {
        bar.high = Math.max(bar.high, c.high);
        bar.low = Math.min(bar.low, c.low);
        bar.close = c.close;
        bar.volume += c.volume;
      }
    }
    return out;
  }

  // ── Core strategy runner ──────────────────────────────────


  private generateSignal(candles: OHLCV[], config: BacktestConfig): TradeCall | null {
    if (candles.length < 50) return null;
    try {
      let smcData: any = undefined;
      let vpData:  any = undefined;
      let regimeData: any = undefined;

      if (config.useSMC) {
        const smcResult = this.smc.analyze(candles, config.symbol);
        smcData = { bias: smcResult.bias, biasStrength: smcResult.biasStrength,
          entrySetup: smcResult.entrySetup, structureBreaks: smcResult.structureBreaks, orderBlocks: smcResult.orderBlocks };
      }
      if (config.useVP) {
        const vpResult = this.vp.analyze(candles);
        vpData = { priceLocation: vpResult.priceLocation, poc: vpResult.poc, vah: vpResult.vah, val: vpResult.val, bias: vpResult.bias, nearestHVN: vpResult.nearestHVN };
      }
      if (config.useRegime) {
        const reg = this.regime.detect(candles, config.symbol);
        regimeData = { regime: reg.regime, label: reg.label, emoji: reg.emoji, color: reg.color, confidence: reg.confidence, riskMultiplier: reg.strategy.riskMultiplier, slMultiplier: reg.strategy.slMultiplier, weightAdjustments: reg.weightAdjustments, strategy: reg.strategy, warnings: reg.warnings };
      }

      // Default weights only: the browser's learned ML memory would leak future outcomes into past bars
      // and make results differ per browser (see TaEngineService.runWithDefaultWeights).
      const result = this.ta.runWithDefaultWeights(() =>
        this.ta.analyzeWithMTF(candles, config.symbol, config.timeframe, undefined, undefined, config.market, smcData, undefined, vpData, regimeData));
      
      // Quality filter: require at least 2 bull/bear reasons for a valid signal
      if (result.direction !== 'WAIT') {
        const reasons = result.direction === 'LONG' ? result.bullReasons : result.bearReasons;
        if (!reasons || reasons.length < 2) return null;
      }
      
      return result;
    } catch { return null; }
  }

  private simulateTrade(candles: OHLCV[], entryIdx: number, call: TradeCall, config: BacktestConfig,
                        maxHold = 50 /* candles */): BacktestTrade | null {
    const entryCandle = candles[entryIdx];
    const rawEntry = call.entry;
    const sl       = call.stopLoss;
    const t1       = call.target1;
    const t2       = call.target2;
    const t3       = call.target3;
    const isLong   = call.direction === 'LONG';

    // Entry pays slippage in the same direction a real market order would: a LONG entry
    // fills slightly worse (higher), a SHORT entry fills slightly lower — matching
    // PaperBrokerAdapter's own SIMULATED_SLIPPAGE_RATE direction convention.
    const entry = isLong
      ? rawEntry * (1 + BacktestService.SLIPPAGE_RATE)
      : rawEntry * (1 - BacktestService.SLIPPAGE_RATE);

    let result: BacktestTrade['result'] = 'EXPIRED';
    let rawExitPrice = candles[Math.min(entryIdx + maxHold - 1, candles.length-1)].close; // exit at close if expired
    let exitTime   = entryCandle.time;
    let holdBars   = 0;

    for (let j = entryIdx + 1; j < Math.min(entryIdx + maxHold, candles.length); j++) {
      const c = candles[j];
      holdBars = j - entryIdx;
      exitTime = c.time; // so an expired trade records the candle it closed on

      // Matches what a single live OCO order can actually achieve: if a candle touches both
      // the stop and T1 (the only target a live OCO can capture), the stop is credited — never
      // a target, regardless of which level the candle's high/low also reached. T1 is the only
      // reachable profit exit; T2/T3 are not treated as reachable results here since the live
      // OCO this backtest approximates never re-arms past T1.
      if (isLong) {
        const hitSL = c.low <= sl;
        const hitT1 = c.high >= t1;
        if (hitSL) { result = 'HIT_SL'; rawExitPrice = sl; exitTime = c.time; break; }
        if (hitT1) { result = 'HIT_T1'; rawExitPrice = t1; exitTime = c.time; break; }
      } else {
        const hitSL = c.high >= sl;
        const hitT1 = c.low <= t1;
        if (hitSL) { result = 'HIT_SL'; rawExitPrice = sl; exitTime = c.time; break; }
        if (hitT1) { result = 'HIT_T1'; rawExitPrice = t1; exitTime = c.time; break; }
      }
    }

    // Exit pays slippage with the same direction convention as entry: a LONG exit (a sell)
    // fills slightly worse (lower); a SHORT exit (a buy-to-cover) fills slightly higher. An
    // EXPIRED exit (closed at the maxHold candle's close) still pays this cost, since it is
    // still a real market order in live trading.
    const exitPrice = isLong
      ? rawExitPrice * (1 - BacktestService.SLIPPAGE_RATE)
      : rawExitPrice * (1 + BacktestService.SLIPPAGE_RATE);

    const grossPnlPct = isLong
      ? (exitPrice - entry) / entry * 100
      : (entry - exitPrice) / entry * 100;
    // Taker fee charged on both legs (entry + exit), in percentage-of-notional terms --
    // matching PaperBrokerAdapter's own per-side FEE_RATE.
    const feePct = BacktestService.FEE_RATE * 100 * 2;
    const pnlPct = grossPnlPct - feePct;

    const slDist = Math.abs(entry - sl);
    const grossPnlR = slDist > 0 ? (isLong ? exitPrice - entry : entry - exitPrice) / slDist : 0;
    const pnlR = slDist > 0 ? grossPnlR - (feePct / 100) * (entry / slDist) : 0;

    return {
      entryTime: entryCandle.time, exitTime,
      entryPrice: entry, exitPrice,
      direction: call.direction as 'LONG'|'SHORT',
      signal: call.signal, confidence: call.confidence,
      stopLoss: sl, target1: t1, target2: t2, target3: t3,
      result, pnlPct: +pnlPct.toFixed(3), pnlR: +pnlR.toFixed(3),
      holdBars,
      regime: call.regime,
      smcBias: call.smcBias,
      vpLocation: call.vpLocation
    };
  }

  private calcMetrics(trades: BacktestTrade[], equityCurve: { time:number; equity:number; drawdown:number }[], candles: OHLCV[], config: BacktestConfig): BacktestResult {
    if (!trades.length) return this.emptyResult(config, candles);

    const wins   = trades.filter(t => t.pnlR > 0);
    const losses = trades.filter(t => t.pnlR <= 0);
    const winRate = trades.length > 0 ? (wins.length / trades.length) * 100 : 0;

    const winPnls  = wins.map(t => t.pnlPct);
    const lossPnls = losses.map(t => t.pnlPct);
    const winRs    = wins.map(t => t.pnlR);
    const lossRs   = losses.map(t => t.pnlR);

    const avgWinPct  = winPnls.length ? winPnls.reduce((a,b)=>a+b,0)/winPnls.length : 0;
    const avgLossPct = lossPnls.length ? lossPnls.reduce((a,b)=>a+b,0)/lossPnls.length : 0;
    const avgWinR    = winRs.length ? winRs.reduce((a,b)=>a+b,0)/winRs.length : 0;
    const avgLossR   = lossRs.length ? Math.abs(lossRs.reduce((a,b)=>a+b,0)/lossRs.length) : 1;

    const totalGross  = winPnls.reduce((a,b)=>a+b,0);
    const totalGrossL = Math.abs(lossPnls.reduce((a,b)=>a+b,0));
    const profitFactor = totalGrossL > 0 ? totalGross / totalGrossL : totalGross > 0 ? 99 : 0;
    const expectancy   = (winRate/100 * avgWinR) - ((1-winRate/100) * avgLossR);
    const totalPnlPct  = equityCurve.length ? equityCurve[equityCurve.length-1].equity - 100 : 0;
    const totalPnlR    = trades.reduce((a,b)=>a+b.pnlR,0);
    const maxDrawdownPct = equityCurve.length ? Math.max(...equityCurve.map(e=>e.drawdown)) : 0;
    const maxDrawdownR   = Math.abs(Math.min(...trades.map(t=>t.pnlR)));
    const avgHoldBars    = trades.reduce((a,b)=>a+b.holdBars,0)/trades.length;

    // Sharpe & Sortino (approximate using trade R values)
    const rValues = trades.map(t => t.pnlR);
    const meanR   = rValues.reduce((a,b)=>a+b,0)/rValues.length;
    const stdR    = Math.sqrt(rValues.reduce((a,b)=>a+Math.pow(b-meanR,2),0)/rValues.length);
    const downR   = rValues.filter(r=>r<0);
    const downStd = downR.length ? Math.sqrt(downR.reduce((a,b)=>a+b*b,0)/downR.length) : 0.001;
    // These are per-trade ratios, so annualise by how many trades a year actually has.
    const years = Math.max((candles[candles.length - 1].time - candles[0].time) / (365 * 86400), 1 / 365);
    const annualise = Math.sqrt(trades.length / years);
    const sharpeRatio  = stdR > 0 ? meanR / stdR * annualise : 0;
    const sortinoRatio = downStd > 0 ? meanR / downStd * annualise : meanR * 10;
    const annualReturnPct = (Math.pow(Math.max(0, 1 + totalPnlPct / 100), 1 / Math.max(years, 1)) - 1) * 100;
    const calmarRatio  = maxDrawdownPct > 0 ? annualReturnPct / maxDrawdownPct : 0;

    // Win/loss streaks
    let maxWin=0, maxLoss=0, curWin=0, curLoss=0;
    trades.forEach(t => {
      if (t.pnlR > 0) { curWin++; curLoss=0; maxWin=Math.max(maxWin,curWin); }
      else             { curLoss++; curWin=0; maxLoss=Math.max(maxLoss,curLoss); }
    });

    // Per-regime stats
    const regimeMap = new Map<string, {trades:number;wins:number;totalR:number}>();
    trades.forEach(t => {
      const r = t.regime || 'UNKNOWN';
      const s = regimeMap.get(r) || {trades:0,wins:0,totalR:0};
      s.trades++; if(t.pnlR>0)s.wins++; s.totalR+=t.pnlR; regimeMap.set(r,s);
    });
    const regimeStats = Array.from(regimeMap.entries()).map(([regime,s]) => ({
      regime, trades:s.trades, winRate:+(s.wins/s.trades*100).toFixed(1), avgR:+(s.totalR/s.trades).toFixed(2)
    })).sort((a,b)=>b.avgR-a.avgR);

    // Monthly stats
    const monthMap = new Map<string,{trades:number;wins:number;pnl:number}>();
    trades.forEach(t => {
      const d = new Date(t.entryTime*1000);
      const key = `${d.getFullYear()}-${String(d.getMonth()+1).padStart(2,'0')}`;
      const s = monthMap.get(key)||{trades:0,wins:0,pnl:0};
      s.trades++; if(t.pnlR>0)s.wins++; s.pnl+=t.pnlPct; monthMap.set(key,s);
    });
    const monthlyStats = Array.from(monthMap.entries())
      .sort(([a],[b])=>a.localeCompare(b))
      .map(([month,s])=>({ month, trades:s.trades, winRate:+(s.wins/s.trades*100).toFixed(1), pnlPct:+s.pnl.toFixed(2) }));

    const hold = BacktestService.buyAndHold(candles);
    const timeInMarketPct = candles.length ? Math.min(100, trades.reduce((a, t) => a + t.holdBars, 0) / candles.length * 100) : 0;

    const startDate = candles.length ? new Date(candles[0].time*1000).toLocaleDateString('en-IN') : '';
    const endDate   = candles.length ? new Date(candles[candles.length-1].time*1000).toLocaleDateString('en-IN') : '';

    this.progress = 100;
    this.progressMessage = 'Backtest complete!';

    return {
      symbol: config.symbol, timeframe: config.timeframe,
      startDate, endDate, totalCandles: candles.length, coveragePct: config.market === 'CRYPTO' ? this.coveragePct(candles, config.timeframe) : null, totalTrades: trades.length,
      winningTrades: wins.length, losingTrades: losses.length,
      winRate: +winRate.toFixed(1),
      totalPnlPct: +totalPnlPct.toFixed(2), totalPnlR: +totalPnlR.toFixed(2),
      avgWinPct: +avgWinPct.toFixed(2), avgLossPct: +avgLossPct.toFixed(2),
      avgWinR: +avgWinR.toFixed(2), avgLossR: +avgLossR.toFixed(2),
      sharpeRatio: +sharpeRatio.toFixed(2), sortinoRatio: +sortinoRatio.toFixed(2),
      profitFactor: +profitFactor.toFixed(2), maxDrawdownPct: +maxDrawdownPct.toFixed(2),
      maxDrawdownR: +maxDrawdownR.toFixed(2), expectancy: +expectancy.toFixed(3),
      calmarRatio: +calmarRatio.toFixed(2),
      buyHoldPnlPct: hold.pnlPct, buyHoldMaxDrawdownPct: hold.maxDrawdownPct,
      beatsBuyHold: totalPnlPct > hold.pnlPct, timeInMarketPct: +timeInMarketPct.toFixed(1),
      maxWinStreak: maxWin, maxLossStreak: maxLoss, avgHoldBars: +avgHoldBars.toFixed(1),
      equityCurve, trades, regimeStats, monthlyStats,
      summary: this.buildSummary(config.symbol, config.timeframe, trades.length, winRate, totalPnlPct, profitFactor, maxDrawdownPct, sharpeRatio, config.market)
        + ' ' + BacktestService.versusHold(totalPnlPct, maxDrawdownPct, hold)
    };
  }

  private coveragePct(candles: OHLCV[], tf: string): number {
    const sec: Record<string, number> = { '15m': 900, '30m': 1800, '1h': 3600, '4h': 14400, '1d': 86400 };
    if (!sec[tf] || candles.length < 2) return 100;
    const expected = (candles[candles.length - 1].time - candles[0].time) / sec[tf] + 1;
    return +Math.min(100, candles.length / expected * 100).toFixed(1);
  }

  private buildSummary(sym: string, tf: string, n: number, wr: number, pnl: number, pf: number, dd: number, sharpe: number, market: string): string {
    return `${sym} ${tf} backtest: ${n} trades, ${wr.toFixed(0)}% win rate, ${pnl >= 0 ? '+' : ''}${pnl.toFixed(1)}% P&L, ${pf.toFixed(2)} profit factor, ${dd.toFixed(1)}% max drawdown, Sharpe ${sharpe.toFixed(2)}. `
      + BacktestService.disclaimer(market);
  }

  /** Plain-language comparison with simply holding the coin over the same candles. */
  static versusHold(pnlPct: number, maxDdPct: number, hold: { pnlPct: number; maxDrawdownPct: number }): string {
    const sign = (v: number) => `${v >= 0 ? '+' : ''}${v.toFixed(1)}%`;
    const base = `Buying and holding over the same period: ${sign(hold.pnlPct)}, with a ${hold.maxDrawdownPct.toFixed(1)}% worst fall.`;
    if (pnlPct > hold.pnlPct) return `${base} The strategy did better.`;
    // Smaller falls only count as a trade-off when they are clearly smaller: under half, and by 5 points or more.
    return maxDdPct < hold.maxDrawdownPct / 2 && hold.maxDrawdownPct - maxDdPct >= 5
      ? `${base} Holding would have made more, though the strategy's worst fall was much smaller.`
      : `${base} The strategy did worse; holding would have been the better choice.`;
  }

  private static disclaimer(market: string): string {
    return (market === 'CRYPTO'
      ? 'Note: signals come from the live server engine, but live risk limits, spread checks and learned weights '
        + 'are not replayed, so this is not a guarantee of live results'
      : 'Note: this market is not traded live and runs a different signal engine than live trading')
      + ' -- treat it as directional guidance, not a basis alone for authorizing LIVE trading.';
  }

  private emptyResult(config: BacktestConfig, candles: OHLCV[]): BacktestResult {
    const hold = BacktestService.buyAndHold(candles);
    return {
      symbol: config.symbol, timeframe: config.timeframe,
      startDate: '', endDate: '', totalCandles: candles.length, coveragePct: config.market === 'CRYPTO' ? this.coveragePct(candles, config.timeframe) : null, totalTrades: 0,
      winningTrades:0, losingTrades:0, winRate:0, totalPnlPct:0, totalPnlR:0,
      avgWinPct:0, avgLossPct:0, avgWinR:0, avgLossR:0,
      sharpeRatio:0, sortinoRatio:0, profitFactor:0, maxDrawdownPct:0, maxDrawdownR:0,
      expectancy:0, calmarRatio:0,
      buyHoldPnlPct: hold.pnlPct, buyHoldMaxDrawdownPct: hold.maxDrawdownPct, beatsBuyHold: hold.pnlPct < 0, timeInMarketPct: 0,
      maxWinStreak:0, maxLossStreak:0, avgHoldBars:0,
      equityCurve:[], trades:[], regimeStats:[], monthlyStats:[],
      summary: 'No trades generated — try lowering minimum confidence or adjusting config. ' + BacktestService.disclaimer(config.market)
    };
  }
}
