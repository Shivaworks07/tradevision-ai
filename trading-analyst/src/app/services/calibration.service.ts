import { Injectable, inject } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Observable, catchError, map, of, shareReplay } from 'rxjs';
import { environment } from '../../environments/environment';

/** Totals for a set of past calls replayed on the server. R is the result in multiples of the risk, after costs. */
export interface CalibrationStats {
  trades: number;
  target1First: number;
  stopFirst: number;
  target1Pct: number | null;
  avgRAllAtTarget: number;
  avgRHalfAndTrail: number;
}

/** Calls of one kind: market, timeframe, direction and confidence group, with the recent year apart. */
export interface CalibrationGroup {
  market: 'STOCK' | 'CRYPTO';
  timeframe: string;
  direction: 'LONG' | 'SHORT';
  bucket: string;
  recentFrom: number;
  all: CalibrationStats;
  older: CalibrationStats;
  recent: CalibrationStats;
  /** The last 90 days of the data; missing in results saved before it was added. */
  lately?: CalibrationStats | null;
}

export interface ExitComparison { market: string; timeframe: string; older: CalibrationStats; recent: CalibrationStats; verdict: string; }

export interface Calibration {
  status: 'RUNNING' | 'DONE' | 'FAILED';
  startedAt?: string;
  finishedAt?: string;
  message?: string;
  groups: CalibrationGroup[];
  exits: ExitComparison[];
  notes: string[];
}

export interface CalibrationView { running: boolean; result: Calibration | null; }

/** Fewer past calls than this say more about luck than about the engine. */
export const MIN_MEASURED = 30;
const CACHE_MS = 30 * 60_000;

export function confidenceBucket(confidence: number): string {
  if (confidence >= 80) return '80+';
  if (confidence >= 70) return '70-80';
  if (confidence >= 60) return '60-70';
  return '<60';
}

/** The measured group a call belongs to, when its market and timeframe were measured. */
export function groupFor(c: Calibration | null, market: string, timeframe: string, direction: string, confidence: number): CalibrationGroup | null {
  if (!c?.groups?.length) return null;
  const tf = (timeframe || '').toLowerCase();
  const bucket = confidenceBucket(confidence);
  return c.groups.find(g => g.market === market && g.timeframe === tf && g.direction === direction && g.bucket === bucket) ?? null;
}

/** "Calls like this reached Target 1 first in 48% of 1,240 past cases", or null with too few of them. */
export function measuredText(g: CalibrationGroup): string | null {
  if (g.all.trades < MIN_MEASURED || g.all.target1Pct == null) return null;
  const n = (v: number) => v.toLocaleString('en-US');
  const conf = g.bucket === '<60' ? 'under 60%' : g.bucket === '80+' ? '80% or more' : g.bucket.replace('-', '–') + '%';
  let s = `${g.direction === 'LONG' ? 'Buy' : 'Sell'} calls on this timeframe with ${conf} confidence reached Target 1 before the stop `
    + `in ${g.all.target1Pct}% of ${n(g.all.trades)} past cases`;
  if (g.recent.trades >= MIN_MEASURED && g.recent.target1Pct != null) s += ` (the last year: ${g.recent.target1Pct}% of ${n(g.recent.trades)})`;
  return s + '.';
}

/**
 * The measured record of a call for showing beside its confidence: a few words, a sentence, and
 * whether such calls lost money on average after costs (null when that isn't known).
 */
export function testedRate(g: CalibrationGroup | null): { short: string; text: string; lost: boolean | null } {
  if (!g || g.all.trades < MIN_MEASURED || g.all.target1Pct == null) {
    return { short: 'not tested', text: 'Not tested on past prices for this kind of call, so its real win rate is unknown.', lost: null };
  }
  const pct = Math.round(g.all.target1Pct), lost = g.all.avgRAllAtTarget < 0;
  return {
    short: `${pct}% won in tests`,
    text: `In tests, ${pct}% of ${g.all.trades.toLocaleString('en-US')} past ${g.market === 'STOCK' ? 'NSE stock' : 'crypto'} calls like this reached Target 1 before the stop. `
      + `On average they ${lost ? 'lost' : 'made'} money after costs.`,
    lost,
  };
}

/** Losing lately: 30 calls or more in the last 90 days, losing on average after costs (as the bots judge it). */
export function losingLately(g: CalibrationGroup | null): boolean {
  return !!g?.lately && g.lately.trades >= MIN_MEASURED && g.lately.avgRAllAtTarget < 0;
}

/** "Calls like this lost -0.21R a trade over 64 calls in the last 90 days." */
export function latelyText(g: CalibrationGroup): string | null {
  const l = g.lately;
  if (!l || l.trades < MIN_MEASURED) return null;
  return `Over the last 90 days calls like this ${l.avgRAllAtTarget < 0 ? 'lost' : 'made'} ${rText(l.avgRAllAtTarget)} a trade over ${l.trades.toLocaleString('en-US')} calls.`;
}

/** "+0.12R" */
export function rText(r: number): string { return `${r >= 0 ? '+' : ''}${r.toFixed(2)}R`; }

@Injectable({ providedIn: 'root' })
export class CalibrationService {
  private http = inject(HttpClient);
  private cached: { at: number; obs: Observable<CalibrationView | null> } | null = null;

  /** The latest measured record, shared for half an hour; null when it can't be read. */
  view(fresh = false): Observable<CalibrationView | null> {
    if (fresh || !this.cached || Date.now() - this.cached.at > CACHE_MS) {
      const obs = this.http.get<{ data: CalibrationView }>(`${environment.apiUrl}/calibration`).pipe(
        map(r => r?.data ?? null),
        catchError(() => { this.cached = null; return of(null); }),
        shareReplay(1),
      );
      this.cached = { at: Date.now(), obs };
    }
    return this.cached.obs;
  }

  /** Admins only: measures again in the background. */
  run(): Observable<{ message: string }> {
    this.cached = null;
    return this.http.post<{ message: string }>(`${environment.apiUrl}/admin/calibration/run`, {});
  }
}
