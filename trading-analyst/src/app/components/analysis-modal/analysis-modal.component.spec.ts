import { TestBed } from '@angular/core/testing';
import { SimpleChange } from '@angular/core';
import { of } from 'rxjs';
import { AnalysisModalComponent } from './analysis-modal.component';
import { TradeHistoryService } from '../../services/trade-history.service';
import { AuthService } from '../../services/auth.service';
import { CurrencyService } from '../../services/currency.service';
import { Router } from '@angular/router';
import { MarketContextService } from '../../services/market-context.service';
import { CalibrationService } from '../../services/calibration.service';

describe('AnalysisModalComponent saving', () => {
  let cmp: AnalysisModalComponent;
  let saves: string[];
  const call = (direction: string, entry = 100, timeframe = '1h') => ({ direction, entry, timeframe } as any);

  beforeEach(() => {
    saves = [];
    TestBed.configureTestingModule({
      providers: [
        { provide: TradeHistoryService, useValue: { saveCall: (_r: any, sym: string) => { saves.push(sym); return of({ success: true }); } } },
        { provide: AuthService, useValue: { isLoggedIn: true } },
        { provide: CurrencyService, useValue: {} },
      ],
    });
    cmp = TestBed.runInInjectionContext(() => new AnalysisModalComponent());
    cmp.market = 'CRYPTO'; cmp.symbol = 'BTC/USDT'; cmp.result = call('LONG');
  });

  function change(inputs: Partial<AnalysisModalComponent>, visibleFrom?: boolean) {
    Object.assign(cmp, inputs);
    const ch: any = {};
    if (visibleFrom !== undefined) ch.visible = new SimpleChange(visibleFrom, cmp.visible, false);
    cmp.ngOnChanges(ch);
  }

  it('lets another coin be saved after one was saved (it used to stay "Saved")', () => {
    cmp.saveCall();
    expect(cmp.saved).toBeTrue();
    change({ symbol: 'ETH/USDT', result: call('SHORT', 3000) });
    expect(cmp.saved).toBeFalse();
    cmp.saveCall();
    expect(saves).toEqual(['BTC/USDT', 'ETH/USDT']);
  });

  it('keeps the same call saved while a price poll moves its entry', () => {
    cmp.saveCall();
    change({ result: call('LONG', 101) });
    expect(cmp.saved).toBeTrue();
  });

  it('can be saved again after closing and reopening', () => {
    cmp.visible = true; cmp.saveCall();
    change({ visible: false }, true);
    change({ visible: true }, false);
    expect(cmp.saved).toBeFalse();
  });

  it('does not save a WAIT call: there is no trade to track', () => {
    cmp.result = call('WAIT');
    cmp.saveCall();
    expect(saves).toEqual([]);
    expect(cmp.saved).toBeFalse();
  });
});

describe('AnalysisModalComponent odds', () => {
  let cmp: AnalysisModalComponent;
  const rising = Array.from({ length: 80 }, (_, i) => {
    const o = 100 * 1.01 ** i, c = o * 1.01;
    return { open: o, close: c, high: c * 1.001, low: o * 0.999 };
  });
  const call = (direction: string, extra: any = {}) =>
    ({ direction, entry: 100, stopLoss: 97, target1: 103, timeframe: '1h', ...extra } as any);

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        { provide: TradeHistoryService, useValue: {} },
        { provide: AuthService, useValue: { isLoggedIn: true } },
        { provide: CurrencyService, useValue: {} },
      ],
    });
    cmp = TestBed.runInInjectionContext(() => new AnalysisModalComponent());
  });

  it('works out the odds for a BUY call once the analysis is open', () => {
    Object.assign(cmp, { result: call('LONG'), candles: rising, visible: true });
    cmp.ngOnChanges({});
    expect(cmp.odds).not.toBeNull();
    expect(cmp.odds!.targetFirstPct).toBe(100);
  });

  it('shows no odds for a WAIT call, or while closed', () => {
    Object.assign(cmp, { result: call('WAIT'), candles: rising, visible: true });
    cmp.ngOnChanges({});
    expect(cmp.odds).toBeNull();
    Object.assign(cmp, { result: call('LONG'), visible: false });
    cmp.ngOnChanges({});
    expect(cmp.odds).toBeNull();
  });

  it("falls back to the call's own last candles when the screen passes none", () => {
    const rows = rising.slice(-50).map((c, i) => [i, c.open, c.high, c.low, c.close, 0]);
    Object.assign(cmp, { result: call('LONG', { rawCandles: rows }), candles: null, visible: true });
    cmp.ngOnChanges({});
    expect(cmp.odds?.poolSize).toBe(49);
  });
});

describe('AnalysisModalComponent alert and plain words', () => {
  let cmp: AnalysisModalComponent;
  let navs: any[];
  beforeEach(() => {
    navs = [];
    TestBed.configureTestingModule({
      providers: [
        { provide: TradeHistoryService, useValue: {} },
        { provide: AuthService, useValue: { isLoggedIn: true } },
        { provide: CurrencyService, useValue: {} },
        { provide: Router, useValue: { navigate: (...a: any[]) => { navs.push(a); return Promise.resolve(true); } } },
        { provide: MarketContextService, useValue: { context: () => of(null) } },
        { provide: CalibrationService, useValue: { view: () => of(null) } },
      ],
    });
    cmp = TestBed.runInInjectionContext(() => new AnalysisModalComponent());
  });

  it('opens Alerts with the coin and its price filled in, and closes itself', () => {
    let closed = false;
    cmp.close.subscribe(() => closed = true);
    cmp.market = 'CRYPTO'; cmp.symbol = 'BTC/USDT'; cmp.name = 'Bitcoin'; cmp.currentPrice = 95123.456;
    cmp.result = { direction: 'LONG', entry: 95000 } as any;
    cmp.setAlert();
    expect(closed).toBeTrue();
    expect(navs[0][0]).toEqual(['/app/alerts']);
    expect(navs[0][1].queryParams).toEqual({ market: 'CRYPTO', symbol: 'BTC', name: 'Bitcoin', price: 95123.456 });
  });

  it('offers alerts only for stocks and coins', () => {
    cmp.market = 'STOCK'; expect(cmp.canAlert).toBeTrue();
    cmp.market = 'FOREX'; expect(cmp.canAlert).toBeFalse();
  });

  it('explains the call in plain words when it opens', () => {
    cmp.priceFormatter = v => '₹' + v;
    cmp.result = { direction: 'LONG', confidence: 70, entry: 100, stopLoss: 95, target1: 110, rsi: 50, macdBull: true,
      ema50: 0, ema200: 0, adx: 0, volumeRatio: 0, timeframe: '1h' } as any;
    cmp.visible = true;
    cmp.ngOnChanges({ visible: new SimpleChange(false, true, false) } as any);
    expect(cmp.plain[0]).toContain('leans to buying');
    expect(cmp.plain.some(l => l.includes('stop-loss ₹95'))).toBeTrue();
  });
});
