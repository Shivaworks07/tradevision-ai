import { istParts } from './market-hours.service';
import { slotVolumeRatio } from './market-context.service';

export interface RangeCandle { time: number; open: number; high: number; low: number; close: number; volume: number; }

/** NSE opens at 9:15 IST; the opening range is its first 15 minutes, to 9:30. */
export const ORB_START_MIN = 9 * 60 + 15;
export const ORB_END_MIN   = 9 * 60 + 30;
const SESSION_END_MIN      = 15 * 60 + 30;
const CANDLE_SEC           = 5 * 60;
/** The first target, in multiples of the risk: the same 1.5R the bot sells at. */
const TARGET_R = 1.5;

export type OrbStatus = 'HOLDING' | 'BACK_IN_RANGE' | 'TARGET_HIT' | 'STOPPED';

export interface OpeningRangeBreakout {
  rangeHigh: number;
  rangeLow: number;
  side: 'UP' | 'DOWN';
  /** Start of the 5-minute candle that closed outside the range, in seconds. */
  breakoutTime: number;
  entry: number;
  /** The other side of the range. */
  stop: number;
  target1: number;
  riskPct: number;
  /** The breakout candle's volume against the day's average candle before it. */
  volumeRatio: number;
  /** The breakout candle's volume against the same 5 minutes on earlier days; null without two of them. */
  slotVolumeRatio: number | null;
  /** Where the trade stands at the last candle. A candle that touches both counts as the stop. */
  status: OrbStatus;
  lastPrice: number;
}

/**
 * Finds today's opening-range breakout in one stock's 5-minute candles: the first candle after
 * 9:30 IST that has closed above the high (UP) or below the low (DOWN) of the 9:15 to 9:30 candles.
 * Null when the range isn't complete yet, the day's candles are missing, or nothing broke out.
 */
export function findOpeningRangeBreakout(candles: RangeCandle[], now: Date = new Date()): OpeningRangeBreakout | null {
  const today = istParts(now).dateKey;
  const day = (candles || [])
    .filter(c => c && c.close > 0 && c.high > 0 && c.low > 0)
    .map(c => ({ c, t: istParts(new Date(c.time * 1000)) }))
    .filter(x => x.t.dateKey === today && x.t.minutes >= ORB_START_MIN && x.t.minutes < SESSION_END_MIN)
    .sort((a, b) => a.c.time - b.c.time);

  const range = day.filter(x => x.t.minutes < ORB_END_MIN).map(x => x.c);
  // Two of the three candles at least, and the 9:15 one: without it the range isn't the opening one.
  if (range.length < 2 || istParts(new Date(range[0].time * 1000)).minutes !== ORB_START_MIN) return null;
  const after = day.filter(x => x.t.minutes >= ORB_END_MIN).map(x => x.c);
  if (!after.length) return null;

  const rangeHigh = Math.max(...range.map(c => c.high));
  const rangeLow  = Math.min(...range.map(c => c.low));
  // The newest candle may still be forming: its close isn't a close yet.
  const nowSec = now.getTime() / 1000;
  const i = after.findIndex(c => c.time + CANDLE_SEC <= nowSec && (c.close > rangeHigh || c.close < rangeLow));
  if (i < 0) return null;

  const b = after[i];
  const side: 'UP' | 'DOWN' = b.close > rangeHigh ? 'UP' : 'DOWN';
  const entry = b.close;
  const stop = side === 'UP' ? rangeLow : rangeHigh;
  const risk = Math.abs(entry - stop);
  const target1 = side === 'UP' ? entry + TARGET_R * risk : entry - TARGET_R * risk;

  const before = [...range, ...after.slice(0, i)];
  const avgVol = before.reduce((s, c) => s + (c.volume || 0), 0) / before.length;
  const volumeRatio = avgVol > 0 ? Math.round((b.volume / avgVol) * 10) / 10 : 0;

  let status: OrbStatus | null = null;
  for (const c of after.slice(i + 1)) {
    if (side === 'UP' ? c.low <= stop : c.high >= stop) { status = 'STOPPED'; break; }
    if (side === 'UP' ? c.high >= target1 : c.low <= target1) { status = 'TARGET_HIT'; break; }
  }
  const lastPrice = after[after.length - 1].close;
  if (!status) {
    const outside = side === 'UP' ? lastPrice > rangeHigh : lastPrice < rangeLow;
    status = outside ? 'HOLDING' : 'BACK_IN_RANGE';
  }

  return {
    rangeHigh, rangeLow, side, breakoutTime: b.time, entry, stop, target1,
    riskPct: Math.round((risk / entry) * 10000) / 100, volumeRatio,
    slotVolumeRatio: slotVolumeRatio(candles, b), status, lastPrice,
  };
}

/** Whether a breakout can be looked for: past 9:35 IST, once the first candle after the range has closed. */
export function openingRangeComplete(now: Date = new Date()): boolean {
  const m = istParts(now).minutes;
  return m >= ORB_END_MIN + 5 && m < SESSION_END_MIN;
}
