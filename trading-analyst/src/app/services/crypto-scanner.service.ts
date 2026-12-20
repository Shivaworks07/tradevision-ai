import { Injectable, inject, signal } from '@angular/core';
import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import { firstValueFrom } from 'rxjs';
import { environment } from '../../environments/environment';
import { LiveDataService } from './live-data.service';
import { TradeCall, OHLCV } from './ta-engine.service';
import { CryptoAnalysisService } from './crypto-analysis.service';
import { binancePair } from '../shared/symbols';

export type CryptoScanMode = 'SWING' | 'INTRADAY';

/** Chart timeframe each scan reads; the call also reads the two next higher timeframes. */
export const CRYPTO_SCAN_TF: Record<CryptoScanMode, string> = { SWING: '4h', INTRADAY: '15m' };

export interface CryptoCoin {
  /** Base asset, e.g. 'BTC' or 'S'. */
  symbol: string;
  /** Binance pair, e.g. 'BTCUSDT'. */
  pair: string;
  name: string;
  /** 24-hour traded value in USDT. */
  volume24h: number;
}

export interface CryptoScanHit {
  symbol: string;
  pair: string;
  name: string;
  price: number;
  volume24h: number;
  /** Open time of the last candle used, in seconds. */
  asOf: number;
  tf: string;
  call: TradeCall;
}

interface SavedScan { mode: CryptoScanMode; finishedAt: number; total: number; failed: number; hits: CryptoScanHit[]; }

const STORE_KEY = 'tv_crypto_scan_v1';
/** How many of the most traded USDT pairs to scan. */
export const MAX_COINS = 250;
/** Pairs trading less than this in 24 h are left out: their candles are too thin for a call. */
export const MIN_VOLUME_USDT = 1_000_000;
/** Same candle counts as the terminal, so a result matches the chart's call. */
const BASE_LIMIT = 500, HTF1_LIMIT = 150, HTF2_LIMIT = 100;
/** Four coins in flight: about 700 Binance requests in under a minute, a quarter of its per-IP weight limit. */
const CONCURRENCY = 4;
const START_GAP_MS = 120;
const UNIVERSE_TTL_MS = 60 * 60_000;

/** Stablecoins, fiat, gold and wrapped or staked copies: nothing to trade in their USDT pair. */
const EXCLUDED = new Set([
  'USDC', 'FDUSD', 'TUSD', 'USDP', 'DAI', 'BUSD', 'USDE', 'USD1', 'XUSD', 'BFUSD', 'RLUSD', 'PYUSD', 'USDS', 'EURI', 'AEUR',
  'EUR', 'GBP', 'TRY', 'BRL', 'ARS', 'JPY', 'MXN', 'PLN', 'RON', 'UAH', 'ZAR', 'COP', 'IDRT', 'BIDR',
  'PAXG', 'XAUT', 'WBTC', 'WBETH', 'BETH', 'BNSOL', 'STETH', 'WSTETH',
]);

/** Keeps the most traded, tradable USDT pairs, most traded first. */
export function pickUniverse(tickers: any[], names: Record<string, string>, max = MAX_COINS): CryptoCoin[] {
  return (tickers || [])
    .filter(t => typeof t?.symbol === 'string' && t.symbol.endsWith('USDT'))
    .map(t => ({ base: t.symbol.slice(0, -4), pair: t.symbol as string, vol: +t.quoteVolume || 0, price: +t.lastPrice || 0, count: +t.count || 0 }))
    .filter(t => t.base && !EXCLUDED.has(t.base) && !/(UP|DOWN|BULL|BEAR)$/.test(t.base) && t.price > 0 && t.count > 0 && t.vol >= MIN_VOLUME_USDT)
    .sort((a, b) => b.vol - a.vol)
    .slice(0, max)
    .map(t => ({ symbol: t.base, pair: t.pair, name: names[t.base] || t.base, volume24h: t.vol }));
}

/**
 * Runs the crypto call over the most traded Binance USDT pairs (top 250 by 24-hour value).
 * Every call that is not NEUTRAL is kept, so changing the filters never needs a new scan, and the
 * last scan survives a reload. Calls are built without the futures order-flow step, which the
 * terminal adds for a few large coins when it is available.
 */
@Injectable({ providedIn: 'root' })
export class CryptoScannerService {
  private http = inject(HttpClient);
  private live = inject(LiveDataService);
  private analysis = inject(CryptoAnalysisService);

  readonly running    = signal(false);
  readonly mode       = signal<CryptoScanMode>('SWING');
  readonly done       = signal(0);
  readonly total      = signal(0);
  readonly failed     = signal(0);
  readonly hits       = signal<CryptoScanHit[]>([]);
  readonly finishedAt = signal<number | null>(null);
  readonly note       = signal('');
  /** Coins in the last loaded universe (0 until one is loaded). */
  readonly universeSize = signal(0);

  private universe: CryptoCoin[] = [];
  private universeAt = 0;
  private stopRequested = false;

  constructor() { this.restore(); }

  stop() { this.stopRequested = true; }

  /** The most traded USDT pairs right now; falls back to the app's own coin list if Binance is unreachable. */
  async loadUniverse(): Promise<CryptoCoin[]> {
    if (this.universe.length && Date.now() - this.universeAt < UNIVERSE_TTL_MS) return this.universe;
    const names: Record<string, string> = {};
    for (const c of this.live.ALL_CRYPTO) names[c.symbol] = c.name;
    let list: CryptoCoin[] = [];
    try {
      const tickers = await firstValueFrom(this.http.get<any[]>(`${environment.binanceUrl}/api/v3/ticker/24hr`));
      list = pickUniverse(tickers, names);
    } catch { /* use the fallback below */ }
    if (!list.length) {
      list = this.live.ALL_CRYPTO.map(c => ({ symbol: c.symbol, pair: binancePair(c.symbol), name: c.name, volume24h: 0 }));
      this.note.set(`Couldn't get Binance's coin list, so only the app's ${list.length} main coins are scanned.`);
    } else {
      this.universeAt = Date.now();
    }
    this.universe = list;
    this.universeSize.set(list.length);
    return list;
  }

  async start(mode: CryptoScanMode): Promise<void> {
    if (this.running()) return;
    this.stopRequested = false;
    this.running.set(true);
    this.mode.set(mode);
    this.done.set(0);
    this.failed.set(0);
    this.hits.set([]);
    this.finishedAt.set(null);
    this.note.set('Getting the most traded coins…');
    this.total.set(0);

    const list = await this.loadUniverse();
    if (this.note() === 'Getting the most traded coins…') this.note.set('');
    this.total.set(list.length);

    let next = 0;
    const worker = async () => {
      while (!this.stopRequested && next < list.length) {
        const coin = list[next++];
        try {
          const hit = await this.scanOne(coin, mode);
          if (hit && hit.call.signal !== 'NEUTRAL') {
            this.hits.update(h => [...h, hit].sort((a, b) => b.call.confidence - a.call.confidence));
          }
          if (!hit) this.failed.update(n => n + 1);
        } catch {
          this.failed.update(n => n + 1);
        }
        this.done.update(n => n + 1);
        await sleep(START_GAP_MS);
      }
    };
    await Promise.all(Array.from({ length: CONCURRENCY }, (_, i) => sleep(i * START_GAP_MS).then(worker)));

    if (this.stopRequested && this.done() < this.total()) this.note.set(`Stopped after ${this.done()} of ${this.total()} coins.`);
    this.finishedAt.set(Date.now());
    this.running.set(false);
    this.save();
  }

  /** Analyses one coin; null when it has too little history for a call. */
  private async scanOne(coin: CryptoCoin, mode: CryptoScanMode): Promise<CryptoScanHit | null> {
    const tf = CRYPTO_SCAN_TF[mode];
    const [tf1, tf2] = this.analysis.higherTfs(tf);
    const [base, htf1, htf2] = await Promise.all([
      this.klines(coin.pair, tf, BASE_LIMIT), this.klines(coin.pair, tf1, HTF1_LIMIT), this.klines(coin.pair, tf2, HTF2_LIMIT),
    ]);
    if (base.length < 50) return null;
    const { call } = this.analysis.analyze(coin.symbol, base, tf, htf1, htf2);
    const last = base[base.length - 1];
    return { symbol: coin.symbol, pair: coin.pair, name: coin.name, price: last.close, volume24h: coin.volume24h, asOf: last.time, tf, call };
  }

  /** One klines request; on Binance's rate limit, waits as told and retries. */
  private async klines(pair: string, tf: string, limit: number): Promise<OHLCV[]> {
    const url = `${environment.binanceUrl}/api/v3/klines?symbol=${pair}&interval=${tf}&limit=${limit}`;
    for (let attempt = 0; attempt < 3; attempt++) {
      try {
        const raw = await firstValueFrom(this.http.get<any[]>(url));
        return (raw || []).map(k => ({
          time: Math.floor(k[0] / 1000), open: +k[1], high: +k[2], low: +k[3], close: +k[4], volume: +k[5],
        })).filter(c => c.close > 0);
      } catch (e) {
        if (e instanceof HttpErrorResponse && (e.status === 429 || e.status === 418) && !this.stopRequested) {
          if (e.status === 418) {
            // Binance bans an IP that keeps going after a 429; stop rather than extend the ban.
            this.stopRequested = true;
            this.note.set('Binance asked the app to slow down, so the scan stopped. Try again in a few minutes.');
            return [];
          }
          const wait = Math.min(60, Math.max(5, +(e.headers?.get('Retry-After') ?? 0) || 20));
          this.note.set(`Pausing ${wait} s: Binance's request limit was reached.`);
          await sleep(wait * 1000);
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
