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

  const INFO = '/nse-api/api/option-chain-contract-info?symbol=NIFTY';

  /** Answers the expiry-date call, then (if the service asks) the option-chain-v3 call. */
  function fetch(v3: (req: TestRequest) => void, expiry = '', dates = ['22-Dec-2026', '29-Dec-2026']): OptionChainData {
    let result: OptionChainData | undefined;
    service.getOptionChain('NIFTY', expiry).subscribe(d => result = d);
    http.expectOne(INFO).flush({ expiryDates: dates });
    if (!result) v3(http.expectOne(r => r.url.startsWith('/nse-api/api/option-chain-v3?')));
    if (!result) throw new Error('no result');
    return result;
  }

  // The layout nseindia.in's option-chain-v3 returns (Dec 2026): each row names its expiry
  // "expiryDates" and keeps strikePrice inside CE / PE.
  const v3Records = {
    underlyingValue: 24000,
    expiryDates: ['22-Dec-2026', '29-Dec-2026'],
    data: [
      { expiryDates: '22-Dec-2026', CE: { strikePrice: 23900, openInterest: 100, changeinOpenInterest: 5, totalTradedVolume: 10, impliedVolatility: 12, lastPrice: 150 },
        PE: { strikePrice: 23900, openInterest: 300, changeinOpenInterest: -5, totalTradedVolume: 10, impliedVolatility: 13, lastPrice: 40 } },
      { expiryDates: '22-Dec-2026', CE: { strikePrice: 24000, openInterest: 200, changeinOpenInterest: 5, totalTradedVolume: 10, impliedVolatility: 12, lastPrice: 90 },
        PE: { strikePrice: 24000, openInterest: 200, changeinOpenInterest: 5, totalTradedVolume: 10, impliedVolatility: 13, lastPrice: 80 } },
    ],
  };

  it('asks option-chain-v3 for the nearest expiry of an index', () => {
    let url = '';
    fetch(req => { url = req.request.url; req.flush({ records: v3Records }); });
    expect(url).toBe('/nse-api/api/option-chain-v3?type=Indices&symbol=NIFTY&expiry=22-Dec-2026');
  });

  it('asks for the chosen expiry when it is one NSE lists', () => {
    let url = '';
    fetch(req => { url = req.request.url; req.flush({ records: v3Records }); }, '29-Dec-2026');
    expect(url).toContain('&expiry=29-Dec-2026');
  });

  it('asks for a stock as Equity', () => {
    service.getOptionChain('RELIANCE').subscribe();
    http.expectOne('/nse-api/api/option-chain-contract-info?symbol=RELIANCE').flush({ expiryDates: ['29-Dec-2026'] });
    http.expectOne('/nse-api/api/option-chain-v3?type=Equity&symbol=RELIANCE&expiry=29-Dec-2026').flush({});
  });

  it('marks the result unavailable when NSE answers with a redirect', () => {
    let result: OptionChainData | undefined;
    service.getOptionChain('NIFTY').subscribe(d => result = d);
    http.expectOne(INFO).flush('', { status: 301, statusText: 'Moved Permanently' });
    expect(result!.available).toBeFalse();
  });

  it('marks the result unavailable when NSE lists no expiry', () => {
    const d = fetch(() => fail('no v3 call expected'), '', []);
    expect(d.available).toBeFalse();
  });

  it('marks the result unavailable when NSE sends no records', () => {
    const d = fetch(req => req.flush({}));
    expect(d.available).toBeFalse();
  });

  it('reads the v3 layout: strikes from CE/PE, the expiry list from contract-info', () => {
    const d = fetch(req => req.flush({ records: v3Records }));
    expect(d.available).toBeTrue();
    expect(d.spotPrice).toBe(24000);
    expect(d.strikes.map(s => s.strikePrice)).toEqual([23900, 24000]);
    expect(d.expiryDates).toEqual(['22-Dec-2026', '29-Dec-2026']);
    expect(d.selectedExpiry).toBe('22-Dec-2026');
    expect(d.totalPEOI).toBe(500);
  });

  it('still reads the old layout (row-level strikePrice and expiryDate)', () => {
    const old = { underlyingValue: 24000, expiryDates: ['22-Dec-2026'], data: [
      { strikePrice: 24000, expiryDate: '22-Dec-2026', CE: { openInterest: 1 }, PE: { openInterest: 2 } },
      { strikePrice: 24100, expiryDate: '29-Dec-2026', CE: { openInterest: 9 }, PE: { openInterest: 9 } },
    ] };
    const d = fetch(req => req.flush({ records: old }));
    expect(d.strikes.map(s => s.strikePrice)).toEqual([24000]);
  });
});
