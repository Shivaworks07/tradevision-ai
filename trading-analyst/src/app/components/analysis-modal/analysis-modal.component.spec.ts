import { TestBed } from '@angular/core/testing';
import { SimpleChange } from '@angular/core';
import { of } from 'rxjs';
import { AnalysisModalComponent } from './analysis-modal.component';
import { TradeHistoryService } from '../../services/trade-history.service';
import { AuthService } from '../../services/auth.service';
import { CurrencyService } from '../../services/currency.service';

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
