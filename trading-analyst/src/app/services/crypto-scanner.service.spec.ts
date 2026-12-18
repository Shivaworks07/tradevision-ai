import { TestBed } from '@angular/core/testing';
import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import { of, throwError } from 'rxjs';
import { CryptoScannerService, pickUniverse } from './crypto-scanner.service';
import { LiveDataService } from './live-data.service';
import { CryptoAnalysisService } from './crypto-analysis.service';

const t = (symbol: string, quoteVolume: number, extra: any = {}) => ({ symbol, quoteVolume: String(quoteVolume), lastPrice: '1', count: 100, ...extra });

describe('pickUniverse', () => {
  it('keeps tradable USDT pairs, most traded first, without stablecoins, wrapped coins or dead pairs', () => {
    const list = pickUniverse([
      t('BTCUSDT', 9e9), t('ETHUSDT', 5e9), t('USDCUSDT', 8e9), t('FDUSDUSDT', 7e9), t('WBTCUSDT', 1e8),
      t('SUSDT', 3e7), t('ETHBTC', 9e9), t('TINYUSDT', 5e5), t('DEADUSDT', 5e7, { count: 0 }), t('BTCUPUSDT', 5e7),
    ], { BTC: 'Bitcoin', S: 'Sonic' });
    expect(list.map(c => c.pair)).toEqual(['BTCUSDT', 'ETHUSDT', 'SUSDT']);
    expect(list[0].name).toBe('Bitcoin');
    expect(list[1].name).toBe('ETH');
    expect(list[2]).toEqual(jasmine.objectContaining({ symbol: 'S', name: 'Sonic' }));
  });

  it('caps the list', () => {
    const many = Array.from({ length: 400 }, (_, i) => t(`C${i}USDT`, 1e7 + i));
    expect(pickUniverse(many, {}).length).toBe(250);
  });
});

function klines(n: number) {
  const now = Date.now();
  return Array.from({ length: n }, (_, i) => [now - (n - i) * 900_000, '1', '1.1', '0.9', String(1 + i / 1000), '100']);
}

describe('CryptoScannerService', () => {
  const urls: string[] = [];
  let tickers: any = [t('AAAUSDT', 5e7), t('BBBUSDT', 4e7), t('CCCUSDT', 3e7)];

  beforeEach(() => {
    localStorage.removeItem('tv_crypto_scan_v1');
    urls.length = 0;
    tickers = [t('AAAUSDT', 5e7), t('BBBUSDT', 4e7), t('CCCUSDT', 3e7)];
    TestBed.configureTestingModule({
      providers: [
        { provide: LiveDataService, useValue: { ALL_CRYPTO: [{ id: 'a', symbol: 'AAA', name: 'Alpha' }, { id: 's', symbol: 'S', name: 'Sonic' }] } },
        { provide: HttpClient, useValue: { get: (url: string) => {
          urls.push(url);
          if (url.includes('ticker/24hr')) return tickers instanceof Error ? throwError(() => tickers) : of(tickers);
          if (url.includes('CCCUSDT')) return of(klines(10));       // too little history
          return of(klines(500));
        } } },
        { provide: CryptoAnalysisService, useValue: {
          higherTfs: (tf: string) => tf === '4h' ? ['1d', '1w'] : ['1h', '4h'],
          analyze: (symbol: string, base: any[], tf: string) => ({ call: { symbol, timeframe: tf, signal: symbol === 'AAA' ? 'STRONG BUY' : 'NEUTRAL', confidence: 82, entry: 1, stopLoss: 1, target1: 1, rrRatio: '1 : 2' } }),
        } },
      ],
    });
  });
  afterEach(() => localStorage.removeItem('tv_crypto_scan_v1'));

  it('scans the most traded coins on 4h with 1d and 1w, keeps buy/sell calls and remembers them', async () => {
    const svc = TestBed.inject(CryptoScannerService);
    await svc.start('SWING');

    expect(svc.running()).toBeFalse();
    expect(svc.total()).toBe(3);
    expect(svc.done()).toBe(3);
    expect(svc.failed()).toBe(1);
    expect(svc.hits().map(h => h.pair)).toEqual(['AAAUSDT']);
    expect(svc.hits()[0]).toEqual(jasmine.objectContaining({ name: 'Alpha', tf: '4h' }));
    const aaa = urls.filter(u => u.includes('symbol=AAAUSDT'));
    expect(aaa.some(u => u.includes('interval=4h&limit=500'))).toBeTrue();
    expect(aaa.some(u => u.includes('interval=1d&limit=150'))).toBeTrue();
    expect(aaa.some(u => u.includes('interval=1w&limit=100'))).toBeTrue();
    expect(JSON.parse(localStorage.getItem('tv_crypto_scan_v1')!).hits.length).toBe(1);
  }, 10_000);

  it('uses 15m with 1h and 4h for intraday', async () => {
    const svc = TestBed.inject(CryptoScannerService);
    await svc.start('INTRADAY');
    expect(urls.some(u => u.includes('symbol=AAAUSDT&interval=15m'))).toBeTrue();
    expect(svc.hits()[0].tf).toBe('15m');
  }, 10_000);

  it("falls back to the app's own coins when the Binance list can't be fetched", async () => {
    tickers = new HttpErrorResponse({ status: 0 });
    const svc = TestBed.inject(CryptoScannerService);
    await svc.start('SWING');
    expect(svc.total()).toBe(2);
    expect(urls.some(u => u.includes('symbol=SUSDT'))).toBeTrue();
    expect(svc.note()).toContain("Couldn't get Binance's coin list");
  }, 10_000);

  it('stops when asked', async () => {
    const svc = TestBed.inject(CryptoScannerService);
    const run = svc.start('SWING');
    svc.stop();
    await run;
    expect(svc.running()).toBeFalse();
    expect(svc.done()).toBeLessThan(3);
  }, 10_000);
});
