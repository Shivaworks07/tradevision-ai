import { TestBed } from '@angular/core/testing';
import { HttpClient } from '@angular/common/http';
import { of, throwError } from 'rxjs';
import { StockScannerService } from './stock-scanner.service';
import { LiveDataService } from './live-data.service';
import { StockAnalysisService } from './stock-analysis.service';

/** A year of daily candles, one a day, ending now. */
function chart(days: number) {
  const now = Math.floor(Date.now() / 1000);
  const ts = Array.from({ length: days }, (_, i) => now - (days - 1 - i) * 86_400);
  const px = ts.map((_, i) => 100 + i * 0.1);
  return { chart: { result: [{ timestamp: ts, indicators: { quote: [{ open: px, high: px.map(p => p + 1), low: px.map(p => p - 1), close: px, volume: px.map(() => 1000) }] } }] } };
}

describe('StockScannerService', () => {
  const calls: { symbol: string; dailyLen: number; weeklyLen: number | undefined; tf: string }[] = [];
  const requested: string[] = [];
  let listsFile: any;

  beforeEach(() => {
    localStorage.removeItem('tv_scan_v1');
    calls.length = 0;
    requested.length = 0;
    listsFile = { updated: '2026-12-22', stocks: [
      ['AAA', 'Alpha Ltd from NSE', 'Finance', 1],
      ['DDD', 'Delta', 'Power', 1],
      ['EEE', 'Epsilon', '', 0],
    ] };
    TestBed.configureTestingModule({
      providers: [
        { provide: LiveDataService, useValue: { ALL_NSE_STOCKS: [
          { sym: 'AAA.NS', name: 'Alpha', sector: 'IT' },
          { sym: 'BBB.NS', name: 'Beta', sector: 'Banking' },
          { sym: 'CCC.NS', name: 'Gamma', sector: 'Auto' },
        ] } },
        { provide: HttpClient, useValue: { get: (url: string) => {
          requested.push(url);
          if (url === 'assets/nse-stocks.json') return listsFile ? of(listsFile) : throwError(() => new Error('offline'));
          return of(url.includes('CCC') ? { chart: { result: [] } } : chart(365));
        } } },
        { provide: StockAnalysisService, useValue: { analyze: (symbol: string, daily: any[], weekly: any[] | undefined, tf: string) => {
          calls.push({ symbol, dailyLen: daily.length, weeklyLen: weekly?.length, tf });
          return { symbol, timeframe: tf, signal: symbol === 'AAA' ? 'STRONG BUY' : 'NEUTRAL', confidence: 80, entry: 1, stopLoss: 1, target1: 1, rrRatio: '1:2' } as any;
        } } },
      ],
    });
  });
  afterEach(() => localStorage.removeItem('tv_scan_v1'));

  it('scans every stock, keeps only buy/sell calls, counts the ones without data, and remembers the result', async () => {
    const svc = TestBed.inject(StockScannerService);
    await svc.start('SWING');

    expect(svc.running()).toBeFalse();
    expect(svc.done()).toBe(3);
    expect(svc.hits().map(h => h.symbol)).toEqual(['AAA']);
    expect(svc.failed()).toBe(1);
    // Swing: about 3 months of the daily candles, plus weekly candles built from the year.
    const a = calls.find(c => c.symbol === 'AAA')!;
    expect(a.tf).toBe('1D');
    expect(a.dailyLen).toBeGreaterThan(85);
    expect(a.dailyLen).toBeLessThan(95);
    expect(a.weeklyLen).toBeGreaterThan(50);

    const saved = JSON.parse(localStorage.getItem('tv_scan_v1')!);
    expect(saved.hits.length).toBe(1);
    expect(saved.mode).toBe('SWING');
  }, 10_000);

  it('stops when asked', async () => {
    const svc = TestBed.inject(StockScannerService);
    const run = svc.start('SWING');
    svc.stop();
    await run;
    expect(svc.done()).toBeLessThan(3);
    expect(svc.note()).toContain('Stopped');
  }, 10_000);

  it('scans the NIFTY 500 list from the lists file, keeping the app\'s own name and sector for its stocks', async () => {
    const svc = TestBed.inject(StockScannerService);
    expect(svc.sizeOf('NIFTY500')).toBeNull();
    await svc.loadLists();
    expect(svc.sizeOf('POPULAR')).toBe(3);
    expect(svc.sizeOf('NIFTY500')).toBe(2);
    expect(svc.sizeOf('ALL')).toBe(3);

    await svc.start('SWING', 'NIFTY500');
    expect(svc.universe()).toBe('NIFTY500');
    expect(svc.total()).toBe(2);
    expect(requested.filter(u => u.includes('/chart/')).map(u => u.split('/chart/')[1].split('?')[0]).sort()).toEqual(['AAA.NS', 'DDD.NS']);
    const a = svc.hits().find(h => h.symbol === 'AAA')!;
    expect(a.name).toBe('Alpha');
    expect(a.sector).toBe('IT');
    expect(JSON.parse(localStorage.getItem('tv_scan_v1')!).universe).toBe('NIFTY500');
  }, 10_000);

  it('scans every main-segment stock for All NSE', async () => {
    const svc = TestBed.inject(StockScannerService);
    await svc.start('SWING', 'ALL');
    expect(svc.total()).toBe(3);
    expect(svc.done()).toBe(3);
    expect(requested.some(u => u.includes('/chart/EEE.NS'))).toBeTrue();
  }, 10_000);

  it('falls back to the app\'s own list, and says so, when the lists file cannot be loaded', async () => {
    listsFile = null;
    const svc = TestBed.inject(StockScannerService);
    await svc.start('SWING', 'ALL');
    expect(svc.universe()).toBe('POPULAR');
    expect(svc.total()).toBe(3);
    expect(svc.note()).toContain('could not be loaded');
  }, 10_000);

  it('keeps a Stop pressed while the stock list is still loading', async () => {
    const svc = TestBed.inject(StockScannerService);
    const run = svc.start('SWING', 'NIFTY500');
    svc.stop();
    await run;
    expect(svc.done()).toBe(0);
    expect(svc.running()).toBeFalse();
  }, 10_000);
});

describe('StockScannerService opening-range scan', () => {
  /** Seconds at an IST time on 2026-12-21 plus `day` days. */
  const ist = (h: number, m: number, day = 0) => Date.UTC(2026, 11, 21 + day, h, m) / 1000 - 330 * 60;
  /** Four days of flat 5-minute candles, then today's: a 99-101 range and, for AAA, a close above it at 9:35. */
  function fiveMinute(breaks: boolean) {
    const ts: number[] = [], o: number[] = [], h: number[] = [], l: number[] = [], c: number[] = [], v: number[] = [];
    const push = (t: number, op: number, hi: number, lo: number, cl: number) => { ts.push(t); o.push(op); h.push(hi); l.push(lo); c.push(cl); v.push(1000); };
    for (let d = -4; d < 0; d++) for (let k = 0; k < 75; k++) push(ist(9, 15, d) + k * 300, 100, 100.5, 99.5, 100);
    push(ist(9, 15), 100, 101, 99.5, 100.5); push(ist(9, 20), 100.5, 100.8, 99, 99.6); push(ist(9, 25), 99.6, 100.4, 99.4, 100);
    push(ist(9, 30), 100, 100.9, 99.8, 100.7);
    push(ist(9, 35), 100.7, breaks ? 101.6 : 100.9, 100.6, breaks ? 101.5 : 100.8);
    return { chart: { result: [{ timestamp: ts, indicators: { quote: [{ open: o, high: h, low: l, close: c, volume: v }] } }] } };
  }
  const urls: string[] = [];
  const tfs: string[] = [];

  beforeEach(() => {
    localStorage.removeItem('tv_scan_v1');
    urls.length = 0; tfs.length = 0;
    TestBed.configureTestingModule({
      providers: [
        { provide: LiveDataService, useValue: { ALL_NSE_STOCKS: [
          { sym: 'AAA.NS', name: 'Alpha', sector: 'IT' },
          { sym: 'BBB.NS', name: 'Beta', sector: 'Banking' },
        ] } },
        { provide: HttpClient, useValue: { get: (url: string) => { urls.push(url); return of(fiveMinute(url.includes('AAA'))); } } },
        { provide: StockAnalysisService, useValue: { analyze: (symbol: string, _c: any[], _h: any, tf: string) => {
          tfs.push(tf);
          return { symbol, timeframe: tf, signal: 'NEUTRAL', confidence: 40, entry: 1, stopLoss: 1, target1: 1, rrRatio: '1:2' } as any;
        } } },
      ],
    });
  });
  afterEach(() => localStorage.removeItem('tv_scan_v1'));

  it('reads 5-minute candles and keeps only the stocks that broke out, whatever their call', async () => {
    const svc = TestBed.inject(StockScannerService);
    svc.now = () => new Date(ist(9, 45) * 1000);
    await svc.start('ORB');
    expect(urls.every(u => u.includes('range=5d') && u.includes('interval=5m'))).toBeTrue();
    expect(tfs).toEqual(['5m', '5m']);
    expect(svc.hits().map(h => h.symbol)).toEqual(['AAA']);
    expect(svc.hits()[0].orb!.side).toBe('UP');
    expect(svc.hits()[0].orb!.entry).toBe(101.5);
    expect(svc.failed()).toBe(0);
  }, 10_000);
});
