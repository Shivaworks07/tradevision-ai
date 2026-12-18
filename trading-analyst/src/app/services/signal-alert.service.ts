import { Injectable, inject, signal } from '@angular/core';
import { Observable, Subscription, forkJoin, interval, of } from 'rxjs';
import { tap } from 'rxjs/operators';
import { AuthService } from './auth.service';
import { LiveDataService } from './live-data.service';
import { TaEngineService } from './ta-engine.service';
import { StockAnalysisService } from './stock-analysis.service';
import { MarketHoursService } from './market-hours.service';
import { NotificationService } from './notification.service';
import { binancePair } from '../shared/symbols';

/** A chart the user was looking at, to be watched after they leave it. */
export interface FollowedChart {
  symbol:   string;
  binance:  string;
  interval: string;
}

/** What the watcher covers, for the bell panel. */
export interface AlertWatchStatus {
  coins:     number;
  stocks:    number;
  /** When the last check ran (ms), or null before the first one. */
  lastCheck: number | null;
  nseOpen:   boolean;
}

interface Seen { signal: string; at: number; }

const STATE_KEY = 'tv_alert_state';
/** A remembered signal older than this is a fresh start, not a change to alert on. */
const STATE_MAX_AGE_MS = 12 * 60 * 60 * 1000;
const CHECK_EVERY_MS   = 120_000;
/** Weekly candles barely move within a day, so they are fetched once an hour. */
const WEEKLY_TTL_MS    = 60 * 60 * 1000;

/**
 * Watches for signal changes while a TradeVision tab is open, on any screen, also when the
 * tab is in the background or the browser is minimized: every crypto pair and NSE stock on
 * the watchlist, the last chart viewed on the crypto page, and the last stock analysed.
 *
 * The first look at a chart only records its signal; a later change raises the alert. What
 * was seen is kept in localStorage, so a reload does not lose it. Stocks are checked only
 * while NSE is open, since their daily candle does not move otherwise.
 */
@Injectable({ providedIn: 'root' })
export class SignalAlertService {
  private auth          = inject(AuthService);
  private liveData      = inject(LiveDataService);
  private ta            = inject(TaEngineService);
  private stockAnalysis = inject(StockAnalysisService);
  private hours         = inject(MarketHoursService);
  private notif         = inject(NotificationService);

  readonly status = signal<AlertWatchStatus>({ coins: 0, stocks: 0, lastCheck: null, nseOpen: false });

  private timer?: Subscription;
  private followed?: FollowedChart;
  private followedStock?: string;
  private lastSignal = new Map<string, Seen>();
  private weeklyCache = new Map<string, { at: number; candles: any[] }>();
  private cryptoPageOpen: () => boolean = () => false;

  /** Starts checking every two minutes. The crypto page raises its own alerts while it is open. */
  start(cryptoPageOpen: () => boolean) {
    this.stop();
    this.cryptoPageOpen = cryptoPageOpen;
    this.loadState();
    this.check();
    this.timer = interval(CHECK_EVERY_MS).subscribe(() => this.check());
  }

  stop() {
    this.timer?.unsubscribe();
    this.timer = undefined;
    this.lastSignal.clear();
    this.weeklyCache.clear();
  }

  follow(chart: FollowedChart) {
    this.followed = chart;
  }

  /** The last stock analysed on the stocks page is watched too, like the last crypto chart. */
  followStock(symbol: string) {
    this.followedStock = nseBase(symbol);
  }

  check() {
    const user = this.auth.currentUser();
    if (!user) return;

    const charts = new Map<string, FollowedChart>();
    for (const symbol of Array.from(user.favoriteCryptos || [])) {
      const binance = binancePair(symbol);
      charts.set(`${binance}:1h`, { symbol, binance, interval: '1h' });
    }
    const f = this.followed;
    if (f && !this.cryptoPageOpen() && !charts.has(`${f.binance}:${f.interval}`)) {
      charts.set(`${f.binance}:${f.interval}`, f);
    }

    const stocks = new Set(Array.from(user.favoriteStocks || []).map(nseBase).filter(Boolean));
    if (this.followedStock) stocks.add(this.followedStock);

    const nseOpen = this.hours.nse().open;
    this.status.set({ coins: charts.size, stocks: stocks.size, lastCheck: Date.now(), nseOpen });

    charts.forEach((chart, key) => this.checkChart(key, chart));
    if (nseOpen) stocks.forEach(sym => this.checkStock(sym));
  }

  private checkChart(key: string, chart: FollowedChart) {
    this.liveData.getCryptoKlinesOnce(chart.binance, chart.interval, 150).subscribe(candles => {
      if (!candles.length) return;
      const call = this.ta.analyze(candles, chart.symbol, chart.interval, 'CRYPTO');
      this.record(key, chart.symbol, call, candles[candles.length - 1].close, 'CRYPTO');
    });
  }

  /** The same daily + weekly swing analysis the stocks page runs. */
  private checkStock(sym: string) {
    forkJoin({ daily: this.liveData.getIndianKlines(sym + '.NS'), weekly: this.weekly(sym) })
      .subscribe(({ daily, weekly }) => {
        if (daily.length < 20) return;
        const call = this.stockAnalysis.analyze(sym, daily, weekly.length >= 20 ? weekly : undefined, '1D');
        this.record(`NSE:${sym}:1D`, sym, call, daily[daily.length - 1].close, 'STOCK');
      });
  }

  private weekly(sym: string): Observable<any[]> {
    const hit = this.weeklyCache.get(sym);
    if (hit && Date.now() - hit.at < WEEKLY_TTL_MS) return of(hit.candles);
    return this.liveData.getIndianKlinesOnce(sym + '.NS', '1y', '1wk').pipe(
      tap(candles => { if (candles.length) this.weeklyCache.set(sym, { at: Date.now(), candles }); }));
  }

  private record(key: string, symbol: string,
                 call: { signal: string; direction: string; confidence: number },
                 price: number, market: 'CRYPTO' | 'STOCK') {
    const previous = this.lastSignal.get(key);
    this.lastSignal.set(key, { signal: call.signal, at: Date.now() });
    this.saveState();
    if (previous && previous.signal !== call.signal && call.direction !== 'WAIT') {
      this.notif.notifySignalChange(symbol, previous.signal, call.signal, call.confidence, price, market);
    }
  }

  // ── Remembered signals, per user ─────────────────────────
  private stateKey(): string | null {
    const id = this.auth.currentUser()?.id;
    return id ? `${STATE_KEY}:${id}` : null;
  }

  private loadState() {
    this.lastSignal.clear();
    const key = this.stateKey();
    if (!key) return;
    try {
      const saved = JSON.parse(localStorage.getItem(key) || '{}') as Record<string, Seen>;
      const cutoff = Date.now() - STATE_MAX_AGE_MS;
      for (const [k, v] of Object.entries(saved)) {
        if (v && typeof v.signal === 'string' && typeof v.at === 'number' && v.at >= cutoff) {
          this.lastSignal.set(k, v);
        }
      }
    } catch { /* unreadable state: start fresh */ }
  }

  private saveState() {
    const key = this.stateKey();
    if (!key) return;
    try { localStorage.setItem(key, JSON.stringify(Object.fromEntries(this.lastSignal))); } catch {}
  }
}

/** "RELIANCE.NS" and "reliance" both become "RELIANCE". */
function nseBase(symbol: string): string {
  return (symbol || '').trim().toUpperCase().replace(/\.NS$/, '');
}
