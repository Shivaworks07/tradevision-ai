import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import {
  MarketContextService, MarketContext, ContextCandle, marketCheck, slotVolumeRatio, averageTurnover, changeOver,
} from './market-context.service';
import { environment } from '../../environments/environment';

const trend = (close: number, ema50: number, change3m = 0, change1m = 0) =>
  ({ name: 'X', close, ema20: close, ema50, change1m, change3m, asOf: 0 });
const ctx = (over: Partial<MarketContext> = {}): MarketContext =>
  ({ nifty: trend(24_000, 25_000, 0.02, 0.01), btc: trend(90_000, 95_000), events: [], ...over });
/** Daily candles rising 1 a day from 100, each trading 10 lakh shares. */
const daily = (n: number, volume = 1_000_000): ContextCandle[] =>
  Array.from({ length: n }, (_, i) => ({ time: i * 86_400, open: 100 + i, high: 100 + i, low: 100 + i, close: 100 + i, volume }));
const NOW = new Date('2027-01-20T06:00:00Z');

describe('marketCheck', () => {
  it('warns that a stock buy goes against NIFTY below its 50-day average, and agrees with a sell', () => {
    const buy = marketCheck(ctx(), 'STOCK', 'RELIANCE', 'LONG', '1D', [], NOW);
    expect(buy[0]).toEqual({ level: 'warn', text: 'NIFTY is below its 50-day average (24,000 against 25,000): this buy goes against the market.' });
    expect(marketCheck(ctx(), 'STOCK', 'RELIANCE', 'SHORT', '1D', [], NOW)[0].level).toBe('ok');
  });

  it("compares a stock's 3-month move with NIFTY's and reads its daily turnover", () => {
    const lines = marketCheck(ctx(), 'STOCK', 'RELIANCE', 'LONG', '1D', daily(100), NOW);
    // 199 against 136 three months ago: +46.3%, well ahead of NIFTY's +2%.
    expect(lines.find(l => l.text.startsWith('Over 3 months'))).toEqual(jasmine.objectContaining({ level: 'ok' }));
    expect(lines.find(l => l.text.startsWith('Over 3 months'))!.text).toContain('+46.3% against NIFTY\'s +2.0%: stronger');
    // 189.5 average close × 10 lakh shares: about ₹19 crore a day.
    expect(lines.find(l => l.text.startsWith('Trades about'))!.text).toBe('Trades about ₹19 crore a day: easy to buy and sell.');
    const thin = marketCheck(ctx(), 'STOCK', 'TINY', 'LONG', '1D', daily(100, 1000), NOW);
    expect(thin.find(l => l.text.startsWith('Trades about'))!.level).toBe('warn');
  });

  it('keeps only the market trend for an index: no strength against NIFTY, turnover or volume', () => {
    const lines = marketCheck(ctx(), 'STOCK', '^NSEI', 'LONG', '1D', daily(100), NOW);
    expect(lines.map(l => l.text.slice(0, 13))).toEqual(['NIFTY is belo']);
  });

  it('reads the BTC trend for other coins only', () => {
    expect(marketCheck(ctx(), 'CRYPTO', 'ETH/USDT', 'LONG', '1h', [], NOW)[0].text).toContain('BTC is below its 50-day average ($90,000 against $95,000)');
    expect(marketCheck(ctx(), 'CRYPTO', 'BTC/USDT', 'LONG', '1h', [], NOW).some(l => l.text.startsWith('BTC is'))).toBeFalse();
  });

  it("names today's event for the market, and one coming within three days", () => {
    const events = [
      { date: '2027-01-20', market: 'CRYPTO' as const, name: 'US inflation (CPI) report' },
      { date: '2027-01-22', market: 'STOCK' as const, name: 'RBI policy decision' },
    ];
    expect(marketCheck(ctx({ events }), 'CRYPTO', 'ETH/USDT', 'LONG', '1h', [], NOW).pop()!.text)
      .toBe("US inflation (CPI) report today: prices can jump either way around it. The bot's event-day pause stops new buys.");
    expect(marketCheck(ctx({ events }), 'STOCK', 'TCS', 'LONG', '1D', [], NOW).pop())
      .toEqual({ level: 'info', text: 'RBI policy decision in 2 days (2027-01-22).' });
  });

  it("compares the last finished intraday candle's volume with the same hour on earlier days", () => {
    const hour = 3600, base = Date.UTC(2027, 0, 20, 5) / 1000;   // 05:00 UTC today, finished by 06:00
    const candles: ContextCandle[] = [
      ...[3, 2, 1].map(d => ({ time: base - d * 86_400, open: 1, high: 1, low: 1, close: 1, volume: 100 })),
      { time: base, open: 1, high: 1, low: 1, close: 1, volume: 50 },
      { time: base + hour, open: 1, high: 1, low: 1, close: 1, volume: 5 },      // still forming at 06:00
    ];
    const line = marketCheck(ctx(), 'CRYPTO', 'BTC/USDT', 'LONG', '1h', candles, NOW).find(l => l.text.includes('time of day'))!;
    expect(line).toEqual(jasmine.objectContaining({ level: 'warn' }));
    expect(line.text).toContain('0.5×');
  });

  it('says nothing about the market it could not read', () => {
    expect(marketCheck(null, 'STOCK', 'TCS', 'LONG', '1D', [], NOW)).toEqual([]);
  });
});

describe('market helpers', () => {
  it('needs enough candles before giving a number', () => {
    expect(changeOver(daily(10), 21)).toBeNull();
    expect(averageTurnover(daily(5))).toBeNull();
    expect(slotVolumeRatio(daily(1), daily(1)[0])).toBeNull();
  });
});

describe('MarketContextService', () => {
  it('reads the context once for every screen, and gives null when it fails', () => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting()] });
    const svc = TestBed.inject(MarketContextService);
    const http = TestBed.inject(HttpTestingController);
    let a: MarketContext | null | undefined, b: MarketContext | null | undefined;
    svc.context().subscribe(v => a = v);
    svc.context().subscribe(v => b = v);
    http.expectOne(`${environment.apiUrl}/market/context`).flush({ data: ctx() });
    expect(a?.nifty?.close).toBe(24_000);
    expect(b).toBe(a);
    http.verify();
  });

  it('gives null when the server cannot be read, and asks again next time', () => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting()] });
    const svc = TestBed.inject(MarketContextService);
    const http = TestBed.inject(HttpTestingController);
    let a: MarketContext | null | undefined;
    svc.context().subscribe(v => a = v);
    http.expectOne(`${environment.apiUrl}/market/context`).flush('no', { status: 503, statusText: 'Unavailable' });
    expect(a).toBeNull();
    svc.context().subscribe();
    http.expectOne(`${environment.apiUrl}/market/context`).flush({ data: ctx() });
    http.verify();
  });
});
