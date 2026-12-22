import { TradeCall } from '../services/ta-engine.service';

/** The parts of a call the plain-words reading uses. */
export type PlainCall = Pick<TradeCall, 'direction' | 'confidence' | 'entry' | 'stopLoss' | 'target1' | 'rsi' | 'macdBull'
  | 'ema50' | 'ema200' | 'adx' | 'volumeRatio'>;

const pct = (a: number, b: number) => Math.abs(a - b) / b * 100;
const ok = (v: unknown): v is number => typeof v === 'number' && isFinite(v) && v > 0;

/**
 * The call explained without jargon, from its own numbers: which way and how sure, the trend,
 * momentum, how busy trading is, and what the stop-loss and first target mean in money terms.
 */
export function plainReasons(c: PlainCall, money: (v: number) => string): string[] {
  const out: string[] = [];
  if (c.direction === 'LONG') out.push(`It leans to buying, with a confidence score of ${Math.round(c.confidence)}%.`);
  else if (c.direction === 'SHORT') out.push(`It leans to selling, with a confidence score of ${Math.round(c.confidence)}%.`);
  else out.push("The signals disagree, so there's no clear trade right now. Waiting is a fine choice.");

  const price = c.entry;
  if (ok(price) && ok(c.ema50) && ok(c.ema200)) {
    if (price > c.ema50 && c.ema50 > c.ema200) out.push('The price is above its longer averages: the bigger trend is up.');
    else if (price < c.ema50 && c.ema50 < c.ema200) out.push('The price is below its longer averages: the bigger trend is down.');
    else out.push('The price is between its longer averages: the bigger trend is mixed.');
  }

  if (ok(c.rsi)) {
    const r = Math.round(c.rsi);
    if (r < 30) out.push(`It has fallen hard lately (RSI ${r}). It may bounce, but falling prices can keep falling.`);
    else if (r < 45) out.push(`Buying interest is soft (RSI ${r}).`);
    else if (r <= 55) out.push(`Buyers and sellers are evenly matched (RSI ${r}).`);
    else if (r <= 70) out.push(`Buyers have the upper hand (RSI ${r}).`);
    else out.push(`It has risen fast (RSI ${r}). It may pause or dip before going higher.`);
  }

  if (typeof c.macdBull === 'boolean') {
    out.push(c.macdBull ? 'Recent momentum has turned up.' : 'Recent momentum is pointing down.');
  }

  if (ok(c.volumeRatio)) {
    if (c.volumeRatio >= 1.5) out.push(`Trading is busy, ${c.volumeRatio.toFixed(1)}× the usual, so the move has real backing.`);
    else if (c.volumeRatio < 0.7) out.push(`Trading is quiet, ${c.volumeRatio.toFixed(1)}× the usual, so moves are less reliable.`);
  }

  if (ok(c.adx)) {
    if (c.adx >= 25) out.push('The trend is strong, so it is more likely to carry on.');
    else if (c.adx < 20) out.push('There is no strong trend: prices may move sideways for a while.');
  }

  if (c.direction !== 'WAIT' && ok(price) && ok(c.stopLoss) && ok(c.target1)) {
    const risk = pct(c.stopLoss, price), reward = pct(c.target1, price);
    out.push(`If it goes the wrong way, sell at the stop-loss ${money(c.stopLoss)}: about ${risk.toFixed(1)}% from the entry. That keeps the loss small.`);
    const rr = risk > 0 ? reward / risk : 0;
    out.push(`Target 1 at ${money(c.target1)} is about ${reward.toFixed(1)}% away` + (rr > 0 ? `, ${rr.toFixed(1)}× what you risk.` : '.')
      + (rr > 0 && rr < 1.5 ? ' That is a thin reward for the risk.' : ''));
  }

  out.push('This is a second opinion from price patterns, not a promise. Risk only what you can afford to lose.');
  return out;
}
