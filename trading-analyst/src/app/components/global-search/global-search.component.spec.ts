import { TestBed } from '@angular/core/testing';
import { Router } from '@angular/router';
import { of } from 'rxjs';
import { GlobalSearchComponent } from './global-search.component';
import { LiveDataService } from '../../services/live-data.service';

describe('GlobalSearchComponent', () => {
  let navs: any[];
  beforeEach(() => {
    navs = [];
    TestBed.configureTestingModule({
      imports: [GlobalSearchComponent],
      providers: [
        { provide: Router, useValue: { navigate: (...a: any[]) => { navs.push(a); return Promise.resolve(true); } } },
        { provide: LiveDataService, useValue: {
          searchCryptoCoins: (q: string) => [{ id: 'sonic', symbol: 'SONIC', name: 'Sonic' }, { id: 's', symbol: 'S', name: 'Sonic (ex-FTM)' }]
            .filter(c => c.symbol.toLowerCase().includes(q.toLowerCase())),
          searchNSEStocksLive: () => of([{ sym: 'SBIN.NS', name: 'State Bank of India', sector: '', exchange: 'NSE' }]),
        } },
      ],
    });
  });

  it('finds coins at once, puts an exact symbol first, and opens the coin on Crypto', () => {
    const f = TestBed.createComponent(GlobalSearchComponent);
    f.componentRef.setInput('pages', [{ label: 'Settings', route: '/app/settings' }]);
    f.detectChanges();
    const c = f.componentInstance;
    c.query = 's'; c.onInput();
    expect(c.coins.map(h => h.label)).toEqual(['S', 'SONIC']);
    expect(c.pageHits.map(h => h.label)).toEqual(['Settings']);
    c.pick(c.coins[0]);
    expect(navs[0]).toEqual([['/app/crypto'], { queryParams: { coin: 'S' } }]);
    expect(c.open).toBeFalse();
  });

  it('searches NSE after a pause and opens the stock on Stocks', async () => {
    const f = TestBed.createComponent(GlobalSearchComponent);
    f.detectChanges();
    const c = f.componentInstance;
    c.query = 'sbi'; c.onInput();
    await new Promise(r => setTimeout(r, 300));
    expect(c.stocks.map(h => h.label)).toEqual(['SBIN']);
    c.active = 0;
    c.onKey(new KeyboardEvent('keydown', { key: 'Enter' }));
    expect(navs[0]).toEqual([['/app/stocks'], { queryParams: { open: 'SBIN', name: 'State Bank of India' } }]);
  });

  it('puts an exact symbol first, coin or stock', () => {
    const f = TestBed.createComponent(GlobalSearchComponent);
    f.detectChanges();
    const c = f.componentInstance;
    c.query = 'sonic'; c.onInput();
    c.stocks = [{ kind: 'stock', label: 'SONICSTOCK', sub: '', route: '/app/stocks' }];
    expect(c.hits.map(h => h.label)).toEqual(['SONIC', 'SONICSTOCK']);
  });
});
