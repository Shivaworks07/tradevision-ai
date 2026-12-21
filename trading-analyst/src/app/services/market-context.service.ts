import { Injectable, inject } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Observable, catchError, map, of, shareReplay } from 'rxjs';
import { environment } from '../../environments/environment';
import { istParts } from './market-hours.service';

/** An index's or BTC's daily trend, as the server reads it (at most every 30 minutes). */
export interface MarketTrend {
  name: string;
  close: number;
  ema20: number;
  ema50: number;
  /** Change over about a month (21 daily candles) and three months (63), as fractions. */
  change1m: number;
  change3m: number;
  asOf: number;
}

/** A scheduled announcement that tends to move prices: a rate decision or an inflation report. */
export interface MarketEvent { date: string; market: 'STOCK' | 'CRYPTO'; name: string; }

export interface MarketContext { nifty: MarketTrend | null; btc: MarketTrend | null; events: MarketEvent[]; }

/** A candle with the time (seconds) and volume the volume and turnover checks need. */
export interface ContextCandle { time?: number; open: number; high: number; low: number; close: number; volume?: number; }

export interface MarketCheckLine { level: 'ok' | 'warn' | 'info'; text: string; }

/** The same turnover floor as the stock bot's liquidity filter: ₹10 crore a day. */
export const MIN_TURNOVER_INR = 10_00_00_000;
const MONTH_BARS = 21;
const QUARTER_BARS = 63;
const CACHE_MS = 10 * 60_000;

const TF_SEC: Record<string, number> = { '1m': 60, '5m': 300, '15m': 900, '30m': 1800, '1h': 3600 };

@Injectable({ providedIn: 'root' })
export class MarketContextService {
  private http = inject(HttpClient);
  private cached: { at: number; obs: Observable<MarketContext | null> } | null = null;

  /** The market context, shared by every screen for ten minutes; null when it can't be read. */
  context(): Observable<MarketContext | null> {
    if (!this.cached || Date.now() - this.cached.at > CACHE_MS) {
      const obs = this.http.get<{ data: MarketContext }>(`${environment.apiUrl}/market/context`).pipe(
        map(r => r?.data ?? null),
        catchError(() => { this.cached = null; return of(null); }),
        shareReplay(1),
      );
      this.cached = { at: Date.now(), obs };
    }
    return this.cached.obs;
  }
}

const pct = (f: number) => `${f >= 0 ? '+' : ''}${(f * 100).toFixed(1)}%`;
const num = (v: number) => Math.round(v).toLocaleString('en-US');

/** Change over the last {@code bars} candles, as a fraction; null without enough of them. */
export function changeOver(candles: ContextCandle[], bars: number): number | null {
  if (!candles || candles.length <= bars) return null;
  const last = candles[candles.length - 1].close, then = candles[candles.length - 1 - bars].close;
  return then > 0 ? last / then - 1 : null;
}

/** The average daily turnover (close × volume) of the last 20 daily candles; null without volumes. */
export function averageTurnover(daily: ContextCandle[]): number | null {
  const last = (daily || []).slice(-20).filter(c => (c.volume ?? 0) > 0);
  if (last.length < 10) return null;
  return last.reduce((s, c) => s + c.close * (c.volume ?? 0), 0) / last.length;
}

/**
 * The volume of one candle against the average volume at the same time of day on earlier days
 * (up to ten of them), so a breakout at 9:35 isn't judged against the quiet afternoon. Null with
 * fewer than two earlier days to compare with.
 */
export function slotVolumeRatio(candles: ContextCandle[], target: ContextCandle): number | null {
  if (target?.time == null || !(target.volume! > 0)) return null;
  const slot = ((target.time % 86_400) + 86_400) % 86_400;
  const earlier = (candles || [])
    .filter(c => c.time != null && c.time < target.time! && ((c.time % 86_400) + 86_400) % 86_400 === slot && (c.volume ?? 0) > 0)
    .slice(-10);
  if (earlier.length < 2) return null;
  const avg = earlier.reduce((s, c) => s + (c.volume ?? 0), 0) / earlier.length;
  return avg > 0 ? Math.round((target.volume! / avg) * 10) / 10 : null;
}

/** The newest candle that has finished, for an intraday timeframe; the forming one has no full volume. */
function lastClosed(candles: ContextCandle[], tfSec: number, nowSec: number): ContextCandle | null {
  for (let i = candles.length - 1; i >= 0 && i >= candles.length - 3; i--) {
    const c = candles[i];
    if (c.time != null && c.time + tfSec <= nowSec) return c;
  }
  return null;
}

/**
 * The market around a call, as short lines for the Analyze pop-up: the index or BTC trend, the
 * stock's strength against NIFTY, its daily turnover, today's scheduled events and, on intraday
 * charts, the volume against the usual for that time of day. These are the same checks the bots'
 * filters use; the lines only inform, and say which way they point for this call.
 */
export function marketCheck(
  ctx: MarketContext | null, market: string, symbol: string, direction: 'LONG' | 'SHORT' | 'WAIT',
  timeframe: string, candles: ContextCandle[] | null, now: Date = new Date(),
): MarketCheckLine[] {
  const lines: MarketCheckLine[] = [];
  const buy = direction === 'LONG';
  const tf = (timeframe || '').toLowerCase();
  const daily = tf === '1d';
  const bars = candles || [];
  const stock = market === 'STOCK';
  // An index (^NSEI, ^BSESN) is the market itself: no strength against NIFTY, and its volume
  // is not a share count, so the turnover and volume checks don't apply.
  const index = stock && symbol.startsWith('^');

  if (stock && ctx?.nifty) {
    const n = ctx.nifty, below = n.close < n.ema50;
    const where = `NIFTY is ${below ? 'below' : 'above'} its 50-day average (${num(n.close)} against ${num(n.ema50)})`;
    lines.push(below
      ? { level: buy ? 'warn' : 'ok', text: `${where}: ${buy ? 'this buy goes against the market.' : 'the market agrees with this sell.'}` }
      : { level: buy ? 'ok' : 'warn', text: `${where}: ${buy ? 'the market agrees with this buy.' : 'this sell goes against the market.'}` });
  }
  if (!stock && ctx?.btc && symbol.toUpperCase().replace('/', '') !== 'BTCUSDT') {
    const b = ctx.btc, below = b.close < b.ema50;
    const where = `BTC is ${below ? 'below' : 'above'} its 50-day average ($${num(b.close)} against $${num(b.ema50)})`;
    lines.push(below
      ? { level: buy ? 'warn' : 'ok', text: `${where}: most coins fall with it, so this buy goes against the market.` }
      : { level: buy ? 'ok' : 'info', text: `${where}: most coins follow it.` });
  }

  if (stock && !index && daily && ctx?.nifty) {
    const s3 = changeOver(bars, QUARTER_BARS), s1 = changeOver(bars, MONTH_BARS);
    if (s3 != null) {
      const rs = s3 - ctx.nifty.change3m;
      const tail = s1 != null ? ` (1 month: ${pct(s1)} against ${pct(ctx.nifty.change1m)})` : '';
      lines.push({
        level: rs > 0 ? (buy ? 'ok' : 'warn') : (buy ? 'warn' : 'ok'),
        text: `Over 3 months ${symbol} is ${pct(s3)} against NIFTY's ${pct(ctx.nifty.change3m)}: ${rs > 0 ? 'stronger' : 'weaker'} than the market${tail}.`,
      });
    }
  }
  if (stock && !index && daily) {
    const t = averageTurnover(bars);
    if (t != null) {
      const crore = t / 1_00_00_000;
      lines.push(t < MIN_TURNOVER_INR
        ? { level: 'warn', text: `Trades about ₹${crore.toFixed(1)} crore a day: thin, so the price can jump past the stop. The bot's liquidity filter needs ₹10 crore.` }
        : { level: 'ok', text: `Trades about ₹${num(crore)} crore a day: easy to buy and sell.` });
    }
  }

  const tfSec = TF_SEC[tf];
  if (tfSec && bars.length && !index) {
    const c = lastClosed(bars, tfSec, now.getTime() / 1000);
    const r = c ? slotVolumeRatio(bars, c) : null;
    if (r != null) {
      lines.push(r >= 1.2
        ? { level: 'ok', text: `The last candle's volume is ${r}× the usual for this time of day: the move has buyers and sellers behind it.` }
        : r < 0.8
          ? { level: 'warn', text: `The last candle's volume is ${r}× the usual for this time of day: light, and moves on light volume often fade.` }
          : { level: 'info', text: `The last candle's volume is ${r}× the usual for this time of day.` });
    }
  }

  // Stock events are Indian dates (RBI at 10:00 IST); crypto ones are US dates, inside the UTC day.
  const today = stock ? istParts(now).dateKey : now.toISOString().slice(0, 10);
  const mine = (ctx?.events || []).filter(e => e.market === market && e.date >= today);
  const todays = mine.find(e => e.date === today);
  if (todays) {
    lines.push({ level: 'warn', text: `${todays.name} today: prices can jump either way around it. The bot's event-day pause stops new buys.` });
  } else if (mine.length) {
    const next = mine[0];
    const days = Math.round((Date.parse(next.date) - Date.parse(today)) / 86_400_000);
    if (days <= 3) lines.push({ level: 'info', text: `${next.name} ${days === 1 ? 'tomorrow' : `in ${days} days`} (${next.date}).` });
  }
  return lines;
}
