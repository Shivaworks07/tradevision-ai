import { TestBed } from '@angular/core/testing';
import { of, throwError } from 'rxjs';
import { FeaturedTradesService } from './featured-trades.service';
import { LiveDataService } from './live-data.service';
import { TaEngineService } from './ta-engine.service';
import { FeaturedTradesComponent } from '../components/featured-trades/featured-trades.component';

describe('FeaturedTradesService', () => {
  let klines: jasmine.Spy;
  let analyze: jasmine.Spy;
  let svc: FeaturedTradesService;

  beforeEach(() => {
    klines = jasmine.createSpy('getCryptoKlinesOnce');
    analyze = jasmine.createSpy('analyze');
    TestBed.configureTestingModule({
      providers: [
        { provide: LiveDataService, useValue: { getCryptoKlinesOnce: klines, getIndianKlinesOnce: klines } },
        { provide: TaEngineService, useValue: { analyze } },
      ],
    });
    svc = TestBed.inject(FeaturedTradesService);
  });

  const candle = { time: 1, open: 1, high: 2, low: 0.5, close: 1.5, volume: 10 };

  it('marks a card failed when the request errors or returns no prices', () => {
    klines.and.returnValue(throwError(() => new Error('blocked')));
    const [e] = svc.getFeaturedCrypto(1);
    svc.loadCryptoSignal(e, '15m');
    expect(e.failed).toBeTrue();

    klines.and.returnValue(of([]));
    const [t] = svc.getFeaturedCrypto(1);
    svc.loadCryptoSignal(t, '15m');
    expect(t.loading).toBeFalse();
    expect(t.failed).toBeTrue();
  });

  it('marks a card failed when the analysis throws, instead of leaving it loading', () => {
    klines.and.returnValue(of([candle]));
    analyze.and.throwError('too little data');
    const [t] = svc.getFeaturedStocks(1);
    svc.loadStockSignal(t, '15m');
    expect(t.loading).toBeFalse();
    expect(t.failed).toBeTrue();
  });

  it('fills the card when prices load', () => {
    klines.and.returnValue(of([candle]));
    analyze.and.returnValue({ direction: 'LONG' } as any);
    const [t] = svc.getFeaturedCrypto(1);
    svc.loadCryptoSignal(t, '15m');
    expect(t.failed).toBeFalse();
    expect(t.price).toBe(1.5);
    expect(t.call?.direction).toBe('LONG');
  });

  it('the section reports all-failed only once every card has finished without data', () => {
    const cmp = TestBed.runInInjectionContext(() => new FeaturedTradesComponent());
    cmp.trades = svc.getFeaturedCrypto(3);
    expect(cmp.allFailed).toBeFalse();               // still loading
    cmp.trades.forEach(t => { t.loading = false; t.failed = true; });
    expect(cmp.allFailed).toBeTrue();
    cmp.trades[0].failed = false;
    expect(cmp.allFailed).toBeFalse();
  });
});
