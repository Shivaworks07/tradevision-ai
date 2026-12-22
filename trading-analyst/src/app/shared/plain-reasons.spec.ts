import { plainReasons, PlainCall } from './plain-reasons';

const money = (v: number) => '₹' + v;
const base: PlainCall = { direction: 'LONG', confidence: 72, entry: 100, stopLoss: 96, target1: 108, rsi: 60, macdBull: true,
  ema50: 95, ema200: 90, adx: 30, volumeRatio: 1.8 };

describe('plainReasons', () => {
  it('explains a buy call in plain words, with the money at risk and the reward', () => {
    const r = plainReasons(base, money);
    expect(r[0]).toBe('It leans to buying, with a confidence score of 72%.');
    expect(r).toContain('The price is above its longer averages: the bigger trend is up.');
    expect(r).toContain('Buyers have the upper hand (RSI 60).');
    expect(r).toContain('Recent momentum has turned up.');
    expect(r).toContain('Trading is busy, 1.8× the usual, so the move has real backing.');
    expect(r).toContain('The trend is strong, so it is more likely to carry on.');
    expect(r).toContain('If it goes the wrong way, sell at the stop-loss ₹96: about 4.0% from the entry. That keeps the loss small.');
    expect(r).toContain('Target 1 at ₹108 is about 8.0% away, 2.0× what you risk.');
    expect(r[r.length - 1]).toContain('not a promise');
    // No jargon left over.
    expect(r.join(' ')).not.toMatch(/EMA|MACD|Stoch|ATR/);
  });

  it('flags a thin reward, a falling trend and quiet trading', () => {
    const r = plainReasons({ ...base, direction: 'SHORT', entry: 100, stopLoss: 104, target1: 95, ema50: 105, ema200: 110,
      rsi: 25, macdBull: false, adx: 15, volumeRatio: 0.5 }, money);
    expect(r[0]).toContain('leans to selling');
    expect(r).toContain('The price is below its longer averages: the bigger trend is down.');
    expect(r.some(x => x.startsWith('It has fallen hard lately (RSI 25)'))).toBeTrue();
    expect(r).toContain('Trading is quiet, 0.5× the usual, so moves are less reliable.');
    expect(r).toContain('There is no strong trend: prices may move sideways for a while.');
    expect(r.find(x => x.startsWith('Target 1'))).toContain('thin reward');
  });

  it('gives no levels for a wait call, and skips numbers it does not have', () => {
    const r = plainReasons({ ...base, direction: 'WAIT', ema50: 0, ema200: 0, adx: NaN, volumeRatio: 1 }, money);
    expect(r[0]).toContain('no clear trade');
    expect(r.some(x => x.includes('stop-loss'))).toBeFalse();
    expect(r.some(x => x.includes('averages'))).toBeFalse();
    expect(r.some(x => x.includes('trend is strong') || x.includes('no strong trend'))).toBeFalse();
  });
});
