import { TestBed } from '@angular/core/testing';
import { TaEngineService, TradeCall } from './ta-engine.service';

/**
 * Covers TaEngineService's updateMLFromOutcome (the adaptive weight-learning loop). These
 * tests deliberately mirror MLWeightServiceTest.java's cases on the backend — same learning
 * rate, same win/loss asymmetry, same clamps, same warm-up threshold — so both sides are
 * independently verified against the same expected values.
 */
describe('TaEngineService - ML weight learning', () => {
  let service: TaEngineService;

  beforeEach(() => {
    localStorage.removeItem('tv_ml_memory');
    TestBed.configureTestingModule({});
    service = TestBed.inject(TaEngineService);
  });

  afterEach(() => {
    localStorage.removeItem('tv_ml_memory');
  });

  function call(overrides: Partial<TradeCall>): Partial<TradeCall> {
    return { direction: 'LONG', rsi: 50, macdBull: false, patterns: [], volumeRatio: 1, ...overrides };
  }

  it('getMLMemory: a symbol with no recorded outcomes yet returns null, not a fabricated default', () => {
    expect(service.getMLMemory('BTCUSDT', 'CRYPTO')).toBeNull();
  });

  it('runWithDefaultWeights: learned ML memory is invisible inside the callback (backtests must not use it) and restored afterwards, even if the callback throws', () => {
    for (let i = 0; i < 6; i++) service.updateMLFromOutcome('BTCUSDT', 'CRYPTO', 'HIT_T1', call({ direction: 'LONG', rsi: 20 }));
    expect(service.getMLMemory('BTCUSDT', 'CRYPTO')).not.toBeNull();

    const inside = service.runWithDefaultWeights(() => service.getMLMemory('BTCUSDT', 'CRYPTO'));
    expect(inside).toBeNull();
    expect(service.getMLMemory('BTCUSDT', 'CRYPTO')).not.toBeNull();

    expect(() => service.runWithDefaultWeights(() => { throw new Error('boom'); })).toThrowError('boom');
    expect(service.getMLMemory('BTCUSDT', 'CRYPTO')).not.toBeNull();
  });

  it('updateMLFromOutcome: below the 5-call warm-up threshold, totalCalls/wins/winRate update but no weight is adjusted', () => {
    for (let i = 0; i < 4; i++) {
      service.updateMLFromOutcome('BTCUSDT', 'CRYPTO', 'HIT_T1', call({ direction: 'LONG', rsi: 30, macdBull: true, patterns: ['Bullish Hammer'], volumeRatio: 2.0 }));
    }

    const mem = service.getMLMemory('BTCUSDT', 'CRYPTO')!;
    expect(mem.totalCalls).toBe(4);
    expect(mem.wins).toBe(4);
    expect(mem.winRate).toBe(100);
    expect(mem.weights.rsi).toBe(1.0);
    expect(mem.weights.macd).toBe(1.0);
    expect(mem.weights.patterns).toBe(1.0);
    expect(mem.weights.volume).toBe(1.0);
  });

  it('updateMLFromOutcome: RSI bullish signal + LONG + win -- rsi weight increases by exactly the learning rate (0.05) -- the same case MLWeightServiceTest.java verifies on the backend port', () => {
    for (let i = 0; i < 4; i++) {
      service.updateMLFromOutcome('BTCUSDT', 'CRYPTO', 'HIT_SL', call({ direction: 'SHORT', rsi: 50, macdBull: true }));
    }
    service.updateMLFromOutcome('BTCUSDT', 'CRYPTO', 'HIT_T1', call({ direction: 'LONG', rsi: 30, macdBull: false }));

    const mem = service.getMLMemory('BTCUSDT', 'CRYPTO')!;
    expect(mem.totalCalls).toBe(5);
    expect(mem.weights.rsi).toBeCloseTo(1.05, 5);
    expect(mem.weights.macd).toBe(1.0);
  });

  it('updateMLFromOutcome: RSI bullish signal + LONG + loss -- rsi weight decreases by half the learning rate (0.025)', () => {
    for (let i = 0; i < 4; i++) {
      service.updateMLFromOutcome('BTCUSDT', 'CRYPTO', 'HIT_T1', call({ direction: 'LONG', rsi: 50, macdBull: true }));
    }
    service.updateMLFromOutcome('BTCUSDT', 'CRYPTO', 'HIT_SL', call({ direction: 'LONG', rsi: 30, macdBull: true }));

    const mem = service.getMLMemory('BTCUSDT', 'CRYPTO')!;
    expect(mem.weights.rsi).toBeCloseTo(0.975, 5);
  });

  it('updateMLFromOutcome: a weight already at the maximum (2.0) does not exceed it on another win', () => {
    for (let i = 0; i < 4; i++) {
      service.updateMLFromOutcome('BTCUSDT', 'CRYPTO', 'HIT_SL', call({ direction: 'LONG', rsi: 50 }));
    }
    for (let i = 0; i < 25; i++) {
      service.updateMLFromOutcome('BTCUSDT', 'CRYPTO', 'HIT_T1', call({ direction: 'LONG', rsi: 30 }));
    }

    const mem = service.getMLMemory('BTCUSDT', 'CRYPTO')!;
    expect(mem.weights.rsi).toBe(2.0);
  });

  it('updateMLFromOutcome: a weight already at the minimum (0.3) does not go below it on another loss', () => {
    for (let i = 0; i < 4; i++) {
      service.updateMLFromOutcome('BTCUSDT', 'CRYPTO', 'HIT_T1', call({ direction: 'LONG', rsi: 50 }));
    }
    for (let i = 0; i < 60; i++) {
      service.updateMLFromOutcome('BTCUSDT', 'CRYPTO', 'HIT_SL', call({ direction: 'LONG', rsi: 30 }));
    }

    const mem = service.getMLMemory('BTCUSDT', 'CRYPTO')!;
    expect(mem.weights.rsi).toBe(0.3);
  });

  it('updateMLFromOutcome: preserves the real pattern-matching quirk -- a "Bearish Engulfing" pattern still counts as bullish by substring match, since hasBullPat only checks whether the pattern name CONTAINS a bullish substring, not the pattern\'s actual direction', () => {
    for (let i = 0; i < 4; i++) {
      service.updateMLFromOutcome('BTCUSDT', 'CRYPTO', 'HIT_SL', call({ direction: 'LONG', rsi: 50 }));
    }
    service.updateMLFromOutcome('BTCUSDT', 'CRYPTO', 'HIT_T1', call({ direction: 'LONG', rsi: 50, patterns: ['Bearish Engulfing'] }));

    const mem = service.getMLMemory('BTCUSDT', 'CRYPTO')!;
    expect(mem.weights.patterns).toBeCloseTo(1.05, 5);
  });

  it('updateMLFromOutcome: different symbols are tracked completely independently', () => {
    for (let i = 0; i < 5; i++) {
      service.updateMLFromOutcome('BTCUSDT', 'CRYPTO', 'HIT_T1', call({ direction: 'LONG', rsi: 30 }));
    }

    expect(service.getMLMemory('ETHUSDT', 'CRYPTO')).toBeNull();
  });

  it('updateMLFromOutcome: a result that is neither a HIT_T win nor HIT_SL (e.g. EXPIRED) increments neither wins nor losses', () => {
    service.updateMLFromOutcome('BTCUSDT', 'CRYPTO', 'EXPIRED', call({}));

    const mem = service.getMLMemory('BTCUSDT', 'CRYPTO')!;
    expect(mem.totalCalls).toBe(1);
    expect(mem.wins).toBe(0);
    expect(mem.losses).toBe(0);
  });
});

/**
 * A WAIT call is not a trade, but its levels are stored and some screens show them. They must
 * be buy-shaped (stop below entry, targets above) like a BUY, never sell-shaped.
 */
describe('TaEngineService - level shape', () => {
  let service: TaEngineService;

  beforeEach(() => {
    localStorage.removeItem('tv_ml_memory');
    TestBed.configureTestingModule({});
    service = TestBed.inject(TaEngineService);
  });

  function series(fn: (i: number) => number, n = 260) {
    return Array.from({ length: n }, (_, i) => {
      const close = fn(i), open = fn(Math.max(0, i - 1));
      return { time: 1_700_000_000 + i * 3600, open, high: Math.max(open, close) * 1.004, low: Math.min(open, close) * 0.996, close, volume: 1000 + (i % 7) * 50 };
    });
  }

  it('gives sell-side levels only to SELL calls, and buy-side levels to BUY and WAIT calls', () => {
    const shapes = [
      series(i => 100 + i * 0.4),                                   // steady rise
      series(i => 200 - i * 0.4),                                   // steady fall
      series(i => 100 + Math.sin(i / 6) * 2),                       // choppy range
      series(i => 100 + Math.sin(i / 9) * 3 + Math.cos(i / 4)),     // noisy range
      series(i => 100 + (i % 20 < 10 ? i % 10 : 10 - (i % 10)) * 0.3), // zig-zag
    ];
    const directions = new Set<string>();
    for (const candles of shapes) {
      const c = service.analyze(candles as any, 'TEST', '1h', 'CRYPTO');
      directions.add(c.direction);
      if (c.direction === 'SHORT') {
        expect(c.stopLoss).toBeGreaterThan(c.entry);
        expect(c.target1).toBeLessThan(c.entry);
      } else {
        expect(c.stopLoss).toBeLessThan(c.entry);
        expect(c.target1).toBeGreaterThan(c.entry);
        expect(c.target3).toBeGreaterThan(c.target2);
      }
    }
    // The cases above must actually include a WAIT, or this test proves nothing about it.
    expect(directions.has('WAIT')).toBeTrue();
  });
});
