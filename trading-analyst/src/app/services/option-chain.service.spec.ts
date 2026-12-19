import { TestBed } from '@angular/core/testing';
import { provideHttpClient, withXhr } from '@angular/common/http';
import { HttpTestingController, TestRequest, provideHttpClientTesting } from '@angular/common/http/testing';
import { OptionChainService, OptionChainData } from './option-chain.service';

/**
 * NSE often answers a cloud server with nothing usable (its old option-chain endpoints now
 * redirect). The placeholder that comes back then must be marked unavailable, so the screen
 * never shows its "PCR 1 · NEUTRAL" as if NSE had said so.
 */
describe('OptionChainService', () => {
  let service: OptionChainService;
  let http: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(withXhr()), provideHttpClientTesting()] });
    service = TestBed.inject(OptionChainService);
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => http.verify());

  function fetch(respond: (req: TestRequest) => void): OptionChainData {
    let result: OptionChainData | undefined;
    service.getOptionChain('NIFTY').subscribe(d => result = d);
    respond(http.expectOne(r => r.url.startsWith('/nse-api/')));
    if (!result) throw new Error('no result');
    return result;
  }

  it('marks the result unavailable when NSE answers with a redirect', () => {
    const d = fetch(req => req.flush('', { status: 301, statusText: 'Moved Permanently' }));
    expect(d.available).toBeFalse();
  });

  it('marks the result unavailable when NSE sends no records', () => {
    const d = fetch(req => req.flush({}));
    expect(d.available).toBeFalse();
  });

  it('marks real option data available', () => {
    const records = {
      underlyingValue: 24000,
      expiryDates: ['24-Dec-2026'],
      data: [
        { strikePrice: 23900, expiryDate: '24-Dec-2026', CE: { openInterest: 100, changeinOpenInterest: 5, totalTradedVolume: 10, impliedVolatility: 12, lastPrice: 150 },
          PE: { openInterest: 300, changeinOpenInterest: -5, totalTradedVolume: 10, impliedVolatility: 13, lastPrice: 40 } },
        { strikePrice: 24000, expiryDate: '24-Dec-2026', CE: { openInterest: 200, changeinOpenInterest: 5, totalTradedVolume: 10, impliedVolatility: 12, lastPrice: 90 },
          PE: { openInterest: 200, changeinOpenInterest: 5, totalTradedVolume: 10, impliedVolatility: 13, lastPrice: 80 } },
      ],
    };
    const d = fetch(req => req.flush({ records }));
    expect(d.available).toBeTrue();
    expect(d.spotPrice).toBe(24000);
  });
});
