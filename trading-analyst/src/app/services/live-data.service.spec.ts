import { TestBed } from '@angular/core/testing';
import { provideHttpClient, withXhr } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { LiveDataService, dayChange } from './live-data.service';

/**
 * When Binance limits our server, /binance-spot answers 503 with a readable reason. The crypto
 * chart shows that reason, so the service must keep it -- and drop it once candles load again.
 */
describe('LiveDataService crypto candles', () => {
  let service: LiveDataService;
  let http: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(withXhr()), provideHttpClientTesting()] });
    service = TestBed.inject(LiveDataService);
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => http.verify());

  it('keeps the server reason from a 503 and returns no candles', () => {
    let out: any[] | undefined;
    service.getCryptoKlinesOnce('BTCUSDT', '1h', 10).subscribe(c => out = c);
    http.expectOne(r => r.url.includes('/api/v3/klines'))
      .flush({ error: 'Binance is limiting this server. Try again in 5 minute(s).' }, { status: 503, statusText: 'Service Unavailable' });
    expect(out).toEqual([]);
    expect(service.binanceLimitedMessage).toBe('Binance is limiting this server. Try again in 5 minute(s).');
  });

  it('keeps no reason for other failures', () => {
    service.getCryptoKlinesOnce('NOPEUSDT', '1h', 10).subscribe();
    http.expectOne(r => r.url.includes('/api/v3/klines')).flush({ code: -1121 }, { status: 400, statusText: 'Bad Request' });
    expect(service.binanceLimitedMessage).toBeNull();
  });

  it('clears the reason once candles load', () => {
    service.binanceLimitedMessage = 'old reason';
    let out: any[] | undefined;
    service.getCryptoKlinesOnce('BTCUSDT', '1h', 10).subscribe(c => out = c);
    http.expectOne(r => r.url.includes('/api/v3/klines')).flush([[1700000000000, '1', '2', '0.5', '1.5', '10']]);
    expect(out?.length).toBe(1);
    expect(out?.[0].close).toBe(1.5);
    expect(service.binanceLimitedMessage).toBeNull();
  });
});

describe('LiveDataService stock prices', () => {
  let service: LiveDataService;
  let http: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(withXhr()), provideHttpClientTesting()] });
    service = TestBed.inject(LiveDataService);
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => http.verify());

  // NIFTY 50 on 22 Dec 2026: NSE published 25,465.20, down 97.35 from 25,562.55.
  it("uses the feed's own day change, not the close before the requested range", () => {
    const meta = { regularMarketPrice: 25465.2, chartPreviousClose: 25728.6, regularMarketChangePercent: -0.381, fulldayChange: -97.352 };
    expect(dayChange(meta)).toBe(-97.352);
    expect(dayChange({ ...meta, fulldayChange: undefined })).toBeCloseTo(-97.4, 0);
    expect(dayChange({ regularMarketPrice: 105, chartPreviousClose: 100 })).toBe(5);
    expect(dayChange({ regularMarketPrice: 105 })).toBe(0);
  });

  it('shows the real day change on a stock quote', () => {
    let q: any;
    service.fetchStockQuote({ sym: 'SBIN.NS', name: 'SBI', sector: '' }).subscribe(r => q = r);
    http.expectOne(r => r.url.includes('/chart/SBIN.NS'))
      .flush({ chart: { result: [{ meta: { regularMarketPrice: 1086.2, chartPreviousClose: 1074, fulldayChange: 3.2 } }] } });
    expect(q.change).toBe(3.2);
    expect(q.changePct).toBe(0.3);
  });
});
