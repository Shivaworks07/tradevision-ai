import { Injectable, inject, signal } from '@angular/core';
import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import { firstValueFrom } from 'rxjs';
import { environment } from '../../environments/environment';
import { LiveDataService } from './live-data.service';
import { TradeCall } from './ta-engine.service';
import { StockAnalysisService, Candle, toWeekly, toHourlyNse } from './stock-analysis.service';
import { istParts } from './market-hours.service';
import { findOpeningRangeBreakout, OpeningRangeBreakout } from './opening-range';

/** ORB: today's opening-range breakouts, from 5-minute candles. */
export type ScanMode = 'SWING' | 'INTRADAY' | 'ORB';

export interface ScanHit {
  symbol: string;
  name: string;
  sector: string;
  price: number;
  /** Time of the last candle used, in seconds. */
  asOf: number;
  call: TradeCall;
  /** ORB scans only: today's breakout. */
  orb?: OpeningRangeBreakout;
}

interface SavedScan { mode: ScanMode; finishedAt: number; total: number; failed: number; hits: ScanHit[]; }

const STORE_KEY = 'tv_scan_v1';
/** Two stocks in flight and a short gap between starts keeps a full scan near 120 requests a
 *  minute, well inside the server's 300 a minute per user, alongside the page's own polling. */
const CONCURRENCY = 2;
const START_GAP_MS = 450;
const RETRY_WAIT_MS = 20_000;

/**
 * Runs the stock call over the whole stock list, one market-data request per stock: swing scans
 * read a year of daily candles (weekly candles are built from them); intraday scans read a month
 * of 15-minute candles (hourly candles are built from them); opening-range scans read 5 days of
 * 5-minute candles and keep the stocks that broke out of today's 9:15 to 9:30 range. Every call
 * that is not NEUTRAL is kept, so changing the filters never needs a new scan, and the last scan
 * survives a reload.
 */
@Injectable({ providedIn: 'root' })
export class StockScannerService {
  private http = inject(HttpClient);
  private live = inject(LiveDataService);
  private analysis = inject(StockAnalysisService);

  readonly running    = signal(false);
  readonly mode       = signal<ScanMode>('SWING');
  readonly done       = signal(0);
  readonly total      = signal(0);
  readonly failed     = signal(0);
  readonly hits       = signal<ScanHit[]>([]);
  readonly finishedAt = signal<number | null>(null);
  readonly note       = signal('');

  private stopRequested = false;
  /** The clock opening-range scans read; tests set it. */
  now = () => new Date();

  constructor() { this.restore(); }

  get universe() { return this.live.ALL_NSE_STOCKS; }

  stop() { this.stopRequested = true; }

  async start(mode: ScanMode): Promise<void> {
    if (this.running()) return;
    const list = this.universe;
    this.stopRequested = false;
    this.running.set(true);
    this.mode.set(mode);
    this.done.set(0);
    this.failed.set(0);
    this.total.set(list.length);
    this.hits.set([]);
    this.finishedAt.set(null);
    this.note.set('');

    let next = 0;
    const worker = async () => {
      while (!this.stopRequested && next < list.length) {
        const s = list[next++];
        try {
          const hit = await this.scanOne(s, mode);
          if (hit && (mode === 'ORB' ? !!hit.orb : hit.call.signal !== 'NEUTRAL')) {
            this.hits.update(h => [...h, hit].sort(mode === 'ORB'
              ? (a, b) => b.orb!.volumeRatio - a.orb!.volumeRatio
              : (a, b) => b.call.confidence - a.call.confidence));
          }
          if (!hit) this.failed.update(n => n + 1);
        } catch {
          this.failed.update(n => n + 1);
        }
        this.done.update(n => n + 1);
        await sleep(START_GAP_MS);
      }
    };
    await Promise.all(Array.from({ length: CONCURRENCY }, (_, i) => sleep(i * START_GAP_MS / 2).then(worker)));

    if (this.stopRequested) this.note.set(`Stopped after ${this.done()} of ${this.total()} stocks.`);
    this.finishedAt.set(Date.now());
    this.running.set(false);
    this.save();
  }

  /** Analyses one stock; null when it has too little data for a call. */
  private async scanOne(s: { sym: string; name: string; sector: string }, mode: ScanMode): Promise<ScanHit | null> {
    const [range, interval] = mode === 'SWING' ? ['1y', '1d'] : mode === 'INTRADAY' ? ['1mo', '15m'] : ['5d', '5m'];
    const candles = await this.fetch(s.sym, range, interval);
    if (!candles.length) return null;
    const symbol = s.sym.replace('.NS', '');
    let call: TradeCall;
    let orb: OpeningRangeBreakout | undefined;
    if (mode === 'ORB') {
      // The breakout comes from today's candles; the call shown with it, from the 5 days of them.
      orb = findOpeningRangeBreakout(candles, this.now()) ?? undefined;
      if (candles.length < 20) return null;
      const h1 = toHourlyNse(candles);
      call = this.analysis.analyze(symbol, candles, h1.length >= 20 ? h1 : undefined, '5m');
    } else if (mode === 'SWING') {
      // The card's swing call reads 3 months of daily candles and a year of weekly ones.
      const from = candles[candles.length - 1].time - 92 * 86_400;
      const daily = candles.filter(c => c.time >= from);
      if (daily.length < 20) return null;
      const weekly = toWeekly(candles);
      call = this.analysis.analyze(symbol, daily, weekly.length >= 20 ? weekly : undefined, '1D');
    } else {
      // The card's intraday call reads 5 days of 15-minute candles and a month of hourly ones.
      const days = [...new Set(candles.map(c => istParts(new Date(c.time * 1000)).dateKey))];
      const firstDay = days[Math.max(0, days.length - 5)];
      const m15 = candles.filter(c => istParts(new Date(c.time * 1000)).dateKey >= firstDay);
      if (m15.length < 20) return null;
      const h1 = toHourlyNse(candles);
      call = this.analysis.analyze(symbol, m15, h1.length >= 20 ? h1 : undefined, '15m');
    }
    const last = candles[candles.length - 1];
    return { symbol, name: s.name, sector: s.sector, price: last.close, asOf: last.time, call, ...(orb ? { orb } : {}) };
  }

  /** One chart request; waits and retries when the server says too many requests. */
  private async fetch(sym: string, range: string, interval: string): Promise<Candle[]> {
    const url = `${environment.yahooUrl}/v8/finance/chart/${sym}?range=${range}&interval=${interval}&events=div&lang=en-US`;
    for (let attempt = 0; attempt < 3; attempt++) {
      try {
        const data: any = await firstValueFrom(this.http.get(url));
        const r = data?.chart?.result?.[0];
        if (!r) return [];
        const q = r.indicators?.quote?.[0] || {};
        return (r.timestamp || []).map((t: number, i: number) => ({
          time: t, open: q.open?.[i] || 0, high: q.high?.[i] || 0,
          low: q.low?.[i] || 0, close: q.close?.[i] || 0, volume: q.volume?.[i] || 0,
        })).filter((c: Candle) => c.close > 0);
      } catch (e) {
        if (e instanceof HttpErrorResponse && e.status === 429 && !this.stopRequested) {
          this.note.set('Pausing briefly: the market-data limit was reached.');
          await sleep(RETRY_WAIT_MS);
          this.note.set('');
          continue;
        }
        return [];
      }
    }
    return [];
  }

  private save() {
    const saved: SavedScan = { mode: this.mode(), finishedAt: this.finishedAt() ?? Date.now(), total: this.total(), failed: this.failed(), hits: this.hits() };
    try { localStorage.setItem(STORE_KEY, JSON.stringify(saved)); } catch { /* storage full or blocked: keep it in memory only */ }
  }

  private restore() {
    try {
      const raw = localStorage.getItem(STORE_KEY);
      if (!raw) return;
      const s = JSON.parse(raw) as SavedScan;
      if (!Array.isArray(s.hits)) return;
      this.mode.set(s.mode);
      this.finishedAt.set(s.finishedAt);
      this.total.set(s.total);
      this.done.set(s.total);
      this.failed.set(s.failed);
      this.hits.set(s.hits);
    } catch { /* ignore a damaged saved scan */ }
  }
}

const sleep = (ms: number) => new Promise(r => setTimeout(r, ms));
