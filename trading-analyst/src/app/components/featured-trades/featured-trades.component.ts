import { Component, Input, OnInit, OnDestroy, inject, ChangeDetectionStrategy } from '@angular/core';

import { FeaturedTradesService, FeaturedTrade } from '../../services/featured-trades.service';
import { MarketHoursService } from '../../services/market-hours.service';

@Component({
    selector: 'app-featured-trades',
    imports: [],
    templateUrl: './featured-trades.component.html',
    changeDetection: ChangeDetectionStrategy.Eager,
    styleUrls: ['./featured-trades.component.scss']
})
export class FeaturedTradesComponent implements OnInit, OnDestroy {
  @Input() market: 'CRYPTO' | 'STOCK' = 'CRYPTO';

  private svc = inject(FeaturedTradesService);
  hours = inject(MarketHoursService);

  /** Stock setups here are intraday (15m-1h): out of hours they would be built on the last session. */
  get marketClosed(): boolean { return this.market === 'STOCK' && !this.hours.nse().open; }

  trades:      FeaturedTrade[] = [];
  selectedTf   = '15m';
  loadedCount  = 0;
  private refreshTimer?: any;
  private pending: ReturnType<typeof setTimeout>[] = [];

  readonly cryptoTfs = ['5m','15m','30m','1h'];
  readonly stockTfs  = ['15m','30m','1h'];

  get tfs() { return this.market === 'CRYPTO' ? this.cryptoTfs : this.stockTfs; }

  ngOnInit() {
    this.selectedTf = this.market === 'CRYPTO' ? '15m' : '15m';
    this.load();
    // Auto refresh every 5 min
    this.refreshTimer = setInterval(() => this.load(), 300_000);
  }

  ngOnDestroy() { clearInterval(this.refreshTimer); this.pending.forEach(clearTimeout); }

  setTf(tf: string) {
    this.selectedTf = tf;
    this.load();
  }

  load() {
    // A timeframe change mid-load must not let the old staggered requests land on the new cards.
    this.pending.forEach(clearTimeout);
    this.pending = [];
    this.loadedCount = 0;
    // The 5-minute refresh picks them up again once the market opens.
    if (this.marketClosed) { this.trades = []; return; }
    this.trades = this.market === 'CRYPTO'
      ? this.svc.getFeaturedCrypto(12)
      : this.svc.getFeaturedStocks(12);

    // Load signals with 300ms stagger to avoid rate limits
    this.trades.forEach((t, i) => {
      this.pending.push(setTimeout(() => {
        if (this.market === 'CRYPTO') {
          this.svc.loadCryptoSignal(t, this.selectedTf);
        } else {
          this.svc.loadStockSignal(t, this.selectedTf);
        }
        this.loadedCount++;
      }, i * 350));
    });
  }

  get longTrades()  { return this.trades.filter(t => !t.loading && t.call?.direction === 'LONG'); }
  get shortTrades() { return this.trades.filter(t => !t.loading && t.call?.direction === 'SHORT'); }
  get waitTrades()  { return this.trades.filter(t => !t.loading && t.call?.direction === 'WAIT'); }
  get loadingCount(){ return this.trades.filter(t => t.loading).length; }
  get failedCount() { return this.trades.filter(t => !t.loading && t.failed).length; }
  /** Every card finished and none has data: show one message instead of a grid of empty cards. */
  get allFailed()   { return this.trades.length > 0 && this.loadingCount === 0 && this.failedCount === this.trades.length; }

  dirLabel(t: FeaturedTrade): string {
    if (!t.call) return '';
    if (t.call.direction === 'LONG')  return '▲ LONG';
    if (t.call.direction === 'SHORT') return '▼ SHORT';
    return '⏸ WAIT';
  }
  dirClass(t: FeaturedTrade): string {
    if (!t.call) return '';
    if (t.call.direction === 'LONG')  return 'long';
    if (t.call.direction === 'SHORT') return 'short';
    return 'wait';
  }
  confColor(c: number): string {
    if (c >= 75) return 'var(--tv-green)';
    if (c >= 60) return 'var(--tv-gold)';
    return 'var(--tv-red)';
  }
  fmtPrice(p: number): string {
    if (!p) return '—';
    if (p > 1000)    return `$${Math.round(p).toLocaleString()}`;
    if (p > 1)       return `$${p.toFixed(3)}`;
    return `$${p.toFixed(5)}`;
  }
  fmtStockPrice(p: number): string {
    if (!p) return '—';
    return `₹${p.toFixed(2)}`;
  }
  priceStr(t: FeaturedTrade): string {
    return t.market === 'CRYPTO' ? this.fmtPrice(t.price) : this.fmtStockPrice(t.price);
  }
  riskPct(t: FeaturedTrade): string {
    if (!t.call?.riskPct) return '';
    return `Risk ${t.call.riskPct.toFixed(1)}%`;
  }
}
