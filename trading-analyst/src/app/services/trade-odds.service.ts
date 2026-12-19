import { Injectable } from '@angular/core';

/** One candle, as the screens hold them. */
export interface OddsCandle { open: number; high: number; low: number; close: number; }

export interface TradeOdds {
  /** Replays run. */
  replays: number;
  /** Candles each replay or past trade is given to reach the target or the stop. */
  horizonBars: number;
  /** Share of replays that reached the target before the stop, 0-100. */
  targetFirstPct: number;
  /** Share of replays that reached the stop before the target, 0-100. */
  stopFirstPct: number;
  /** Share of replays that reached neither within the horizon, 0-100. */
  neitherPct: number;
  /** Past candles the replays draw from. */
  poolSize: number;
  /** The same stop and target distances, tried from every past candle with a full horizon after it. */
  history: { trades: number; wins: number; losses: number; winRatePct: number | null };
  verdict: 'FAVOURABLE' | 'MIXED' | 'UNFAVOURABLE';
}

/** Below this many candles the odds would say more about luck than about the coin or stock. */
export const MIN_ODDS_CANDLES = 40;
export const ODDS_REPLAYS = 10_000;
const SEED = 19;

/** How many candles a call is given, from the hold period each timeframe's call names. */
export function horizonBarsFor(timeframe: string): number {
  switch ((timeframe || '').toLowerCase()) {
    case '1m': return 30;   // 5-30 minutes
    case '5m': return 24;   // 30-120 minutes
    case '15m': return 16;  // 1-4 hours
    case '1h': return 24;   // 4-24 hours
    case '4h': return 18;   // 1-3 days
    case '1d': return 10;   // 3-10 days
    case '1w': case '1wk': return 4;
    default: return 20;
  }
}

/** Small seeded generator (mulberry32), so the same call always shows the same odds. */
function seeded(seed: number): () => number {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6D2B79F5) >>> 0;
    let t = a;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

/**
 * Odds that a call reaches its target before its stop, worked out from the symbol's own candles.
 *
 * Replays: each one walks forward from the entry for the horizon, one candle at a time, every
 * candle a random past candle's move (open, high, low and close as ratios of the candle before's
 * close). History: the same stop and target distances, tried as if entered at the close of every
 * past candle. In both, a candle that touches the stop and the target counts as the stop, since
 * candles don't say which came first.
 *
 * Shown with the call only; it doesn't change what the bot does.
 */
@Injectable({ providedIn: 'root' })
export class TradeOddsService {

  compute(candles: OddsCandle[], direction: 'LONG' | 'SHORT' | 'WAIT', entry: number, stop: number,
          target: number, timeframe: string, replays = ODDS_REPLAYS): TradeOdds | null {
    if (direction === 'WAIT' || !(entry > 0) || !(stop > 0) || !(target > 0)) return null;
    const long = direction === 'LONG';
    if (long ? !(stop < entry && target > entry) : !(stop > entry && target < entry)) return null;

    const bars = (candles || []).filter(c => c && c.open > 0 && c.high > 0 && c.low > 0 && c.close > 0
      && c.high >= c.low);
    if (bars.length < MIN_ODDS_CANDLES) return null;

    // Each past candle's move, relative to the close before it.
    const n = bars.length - 1;
    const o = new Float64Array(n), h = new Float64Array(n), l = new Float64Array(n), c = new Float64Array(n);
    for (let i = 1; i < bars.length; i++) {
      const pc = bars[i - 1].close;
      o[i - 1] = bars[i].open / pc; h[i - 1] = bars[i].high / pc;
      l[i - 1] = bars[i].low / pc;  c[i - 1] = bars[i].close / pc;
    }
    const horizon = horizonBarsFor(timeframe);
    const stopFrac = stop / entry, targetFrac = target / entry;

    const rnd = seeded(SEED);
    let wins = 0, losses = 0;
    for (let r = 0; r < replays; r++) {
      let p = 1;  // price as a multiple of the entry
      for (let k = 0; k < horizon; k++) {
        const j = Math.floor(rnd() * n);
        const hi = p * h[j], lo = p * l[j];
        if (long ? lo <= stopFrac : hi >= stopFrac) { losses++; break; }
        if (long ? hi >= targetFrac : lo <= targetFrac) { wins++; break; }
        p *= c[j];
      }
    }

    // The same distances from every past close that has a full horizon after it.
    let hw = 0, hl = 0, trades = 0;
    for (let i = 0; i + horizon < bars.length; i++) {
      const e = bars[i].close, s = e * stopFrac, t = e * targetFrac;
      trades++;
      for (let k = i + 1; k <= i + horizon; k++) {
        const b = bars[k];
        if (long ? b.low <= s : b.high >= s) { hl++; break; }
        if (long ? b.high >= t : b.low <= t) { hw++; break; }
      }
    }

    const pct = (x: number) => Math.round((x / replays) * 1000) / 10;
    const targetFirstPct = pct(wins), stopFirstPct = pct(losses);
    const neitherPct = Math.round((100 - targetFirstPct - stopFirstPct) * 10) / 10;
    // Break-even share of wins for this reward to risk, against the trades that finished.
    const rr = Math.abs(target - entry) / Math.abs(entry - stop);
    const decided = wins + losses;
    const winShare = decided ? wins / decided : 0;
    const breakEven = 1 / (1 + rr);
    const verdict = decided === 0 ? 'MIXED'
      : winShare >= breakEven + 0.05 ? 'FAVOURABLE'
      : winShare <= breakEven - 0.05 ? 'UNFAVOURABLE' : 'MIXED';

    return {
      replays, horizonBars: horizon, targetFirstPct, stopFirstPct, neitherPct, poolSize: n,
      history: { trades, wins: hw, losses: hl, winRatePct: hw + hl ? Math.round((hw / (hw + hl)) * 100) : null },
      verdict,
    };
  }

  /** The screens keep candles as objects, saved calls as [time, open, high, low, close, volume]. */
  static fromRows(rows: number[][] | undefined): OddsCandle[] {
    return (rows || []).map(r => ({ open: r[1], high: r[2], low: r[3], close: r[4] }));
  }
}
