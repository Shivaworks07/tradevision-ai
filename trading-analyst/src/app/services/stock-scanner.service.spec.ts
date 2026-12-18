import { TestBed } from '@angular/core/testing';
import { HttpClient } from '@angular/common/http';
import { of } from 'rxjs';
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

  beforeEach(() => {
    localStorage.removeItem('tv_scan_v1');
    calls.length = 0;
    TestBed.configureTestingModule({
      providers: [
        { provide: LiveDataService, useValue: { ALL_NSE_STOCKS: [
          { sym: 'AAA.NS', name: 'Alpha', sector: 'IT' },
          { sym: 'BBB.NS', name: 'Beta', sector: 'Banking' },
          { sym: 'CCC.NS', name: 'Gamma', sector: 'Auto' },
        ] } },
        { provide: HttpClient, useValue: { get: (url: string) => of(url.includes('CCC') ? { chart: { result: [] } } : chart(365)) } },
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
});
