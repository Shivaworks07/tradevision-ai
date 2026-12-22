import { SkeletonCardComponent } from '../../shared/skeleton.component';
import { Component, OnInit, OnDestroy, inject, ChangeDetectionStrategy } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { Subscription, of, forkJoin } from 'rxjs';
import { debounceTime, distinctUntilChanged, switchMap } from 'rxjs/operators';
import { Subject } from 'rxjs';
import { LiveDataService, LiveQuote } from '../../services/live-data.service';
import { TradeCall } from '../../services/ta-engine.service';
import { CurrencyService } from '../../services/currency.service';
import { AuthService } from '../../services/auth.service';
import { AnalysisModalComponent } from '../analysis-modal/analysis-modal.component';
import { CallHistoryComponent } from '../call-history/call-history.component';
import { StockChartComponent } from '../stock-chart/stock-chart.component';
import { OptionChainComponent } from '../option-chain/option-chain.component';
import { TradeHistoryService } from '../../services/trade-history.service';
import { formatInr } from '../../shared/format';
import { StockAnalysisService } from '../../services/stock-analysis.service';
import { MarketHoursService } from '../../services/market-hours.service';
import { SignalAlertService } from '../../services/signal-alert.service';
import { StockScannerComponent } from '../stock-scanner/stock-scanner.component';
import { ScanHit } from '../../services/stock-scanner.service';
import { OpeningRangeBreakout } from '../../services/opening-range';
import { SquareOffReminderService } from '../../services/square-off-reminder.service';
import { NSE_INDICES, displaySymbol, isIndexSymbol, yahooStockTicker } from '../../shared/symbols';
import { ActivatedRoute, Router } from '@angular/router';
import { TestedRateComponent } from '../../shared/tested-rate.component';

/** One index pill. {@code loading} only before the first answer; {@code stale} whenever the value isn't a live quote. */
interface IndexQuote { value: string; change: string; pct: string; up: boolean; stale: boolean; loading?: boolean; lastTradeTime?: number;
  price?: number; high?: number; low?: number }

@Component({
    selector: 'app-indian-market',
    imports: [TestedRateComponent, CommonModule, FormsModule, AnalysisModalComponent, CallHistoryComponent, StockChartComponent, OptionChainComponent, SkeletonCardComponent, StockScannerComponent],
    templateUrl: './indian-market.component.html',
    changeDetection: ChangeDetectionStrategy.Eager,
    styleUrls: ['./indian-market.component.scss']
})
export class IndianMarketComponent implements OnInit, OnDestroy {
  private liveData = inject(LiveDataService);
  currency         = inject(CurrencyService);
  auth             = inject(AuthService);
  private tradeHistory = inject(TradeHistoryService);
  private stockAnalysis = inject(StockAnalysisService);
  hours = inject(MarketHoursService);
  squareOff = inject(SquareOffReminderService);
  private signalAlerts = inject(SignalAlertService);
  selectedForHistory = '';
  historyRefresh = 0;
  chartSymbol = '';
  showChart = false;

  stocks:        LiveQuote[] = [];
  search         = '';
  searchResults: { sym: string; name: string; sector: string; exchange?: string }[] = [];
  showDropdown   = false;
  loading        = true;
  searching      = false;
  selectedSector = 'All';
  sectors        = ['All','IT','Banking','Energy','Auto','Pharma','FMCG','Finance','Power','Telecom','Infrastructure','Metals','Cement','Defence','Consumer','Fintech','Insurance','Healthcare','Conglomerate','Renewable'];

  analyzing      = '';
  tradeCall:     TradeCall | null = null;
  modalVisible   = false;
  selectedStock: LiveQuote | null = null;
  lastUpdated    = '';
  dataSource     = 'Loading...';
  // No made-up numbers before the first live quote arrives: a dash, marked as loading.
  nifty: IndexQuote  = { value: '—', change: '', pct: '', up: true, stale: true, loading: true };
  sensex: IndexQuote = { value: '—', change: '', pct: '', up: true, stale: true, loading: true };

  private route = inject(ActivatedRoute);
  private nav = inject(Router);
  private subs:        Subscription[] = [];
  private searchSubj = new Subject<string>();

  /** LIVE is only claimed when both indices and every listed price are real current data. */
  anyStale(): boolean {
    return this.nifty.stale || this.sensex.stale || !this.stocks.length || this.stocks.some(s => s.stale);
  }

  /** Phones show the first few cards and a "Show all" button instead of one very long page. */
  static readonly PHONE_CARD_LIMIT = 6;
  showAll = false;
  readonly skeletons = [1, 2, 3, 4, 5, 6, 7, 8];
  readonly isPhone = typeof window !== 'undefined' && !!window.matchMedia?.('(max-width: 600px)').matches;

  get visible(): LiveQuote[] {
    const all = this.filtered;
    return this.showAll || !this.isPhone ? all : all.slice(0, IndianMarketComponent.PHONE_CARD_LIMIT);
  }

  get filtered(): LiveQuote[] {
    if (this.selectedSector === 'All') return this.stocks;
    return this.stocks.filter(s => s.sector === this.selectedSector);
  }

  ngOnInit() {
    // ?open=RELIANCE from an alert, the search bar or a shared link: open that stock's chart.
    this.subs.push(this.route.queryParamMap.subscribe(q => {
      if (q.has('open')) {
        // Used once: cleared, so opening the same one again from search still works.
        queueMicrotask(() => this.nav.navigate([], { relativeTo: this.route, queryParams: {}, replaceUrl: true }));
      }
      const sym = (q.get('open') || '').toUpperCase().trim();
      if (!/^\^?[A-Z0-9&_.-]{1,24}$/.test(sym)) return;
      if (isIndexSymbol(sym)) { if (this.openIndexSymbol() !== sym) this.openIndex(sym); return; }
      const bare = sym.replace(/\.NS$/, '');
      if (this.showChart && this.chartSymbol.replace(/\.NS$/, '') === bare) return;
      this.selectFromDropdown({ sym: bare.includes('.') ? bare : bare + '.NS', name: (q.get('name') || bare).slice(0, 60), sector: '' });
    }));
    this.subs.push(
      this.liveData.getIndianStocks().subscribe(stocks => {
        this.stocks  = stocks;
        this.loading = false;
        this.lastUpdated = new Date().toLocaleTimeString('en-IN', { hour12: false });
        const hasLive = stocks.some(s => !s.stale);
        this.dataSource = hasLive ? '✅ Yahoo Finance (Live)' : '⚠️ Live prices unavailable';
      })
    );
    this.subs.push(
      this.liveData.getIndexQuotes().subscribe(idx => {
        this.nifty = idx.nifty; this.sensex = idx.sensex;
        // A fresh NIFTY quote tells whether there was trading today (holidays).
        if (!idx.nifty.stale) this.hours.noteLastTrade(idx.nifty.lastTradeTime);
      })
    );

    // Debounced live search — searches the full ~2000-symbol NSE universe
    // via the backend, not just the curated large-cap list.
    this.subs.push(
      this.searchSubj.pipe(
        debounceTime(300),
        distinctUntilChanged(),
        switchMap(q => q.length > 0 ? this.liveData.searchNSEStocksLive(q) : of([]))
      ).subscribe(results => {
        this.searchResults = results;
        this.showDropdown  = this.search.length > 0;
      })
    );
  }

  ngOnDestroy() { this.subs.forEach(s => s.unsubscribe()); }

  onSearchInput() {
    this.searchSubj.next(this.search);
    if (!this.search) { this.showDropdown = false; }
  }

  selectFromDropdown(item: { sym: string; name: string; sector: string }) {
    this.showDropdown = false;
    this.search = item.name;
    this.searching = true;
    this.liveData.fetchStockQuote(item).subscribe(q => {
      if (q) {
        // Put it first and clear the sector filter, so its card is on screen
        // (phones only show the first few cards).
        this.stocks = [q, ...this.stocks.filter(s => s.symbol !== q.symbol)];
        this.selectedSector = 'All';
        // Open its chart immediately — picking a stock from the full NSE
        // search (not just the curated grid) should lead straight to
        // viewing it, not just silently add a row further down the page.
        this.openChart(q.symbol);
      }
      this.searching = false;
      this.search = '';
    });
  }

  setSector(sec: string) { this.selectedSector = sec; this.showAll = false; }

  analyze(stock: LiveQuote) {
    this.analyzing     = stock.symbol;
    this.selectedStock = stock;
    this.callMode       = 'SWING';
    // MTF: Daily + Weekly — for positional/swing calls
    forkJoin({
      daily:  this.liveData.getIndianKlines(yahooStockTicker(stock.symbol)),
      weekly: this.liveData.getIndianKlinesOnce(yahooStockTicker(stock.symbol), '1y', '1wk')
    }).subscribe(({ daily, weekly }) => {
      // Require enough real daily candles before running the signal pipeline —
      // refuse to analyze rather than fabricate a call on insufficient data,
      // the same guard analyzeIntraday() below applies for its timeframe.
      if (daily.length < 20) {
        this.analyzing = '';
        this.tradeCall = null as any;
        this.analysisUnavailable = stock.symbol;
        return;
      }
      this.analysisUnavailable = '';
      const weeklyData = weekly.length >= 20 ? weekly : undefined;
      this.runAnalysisPipeline(stock, daily, weeklyData, '1D');
    });
  }
  analysisUnavailable = '';

  // Intraday call: 15m entry timeframe confirmed against 1h higher-timeframe
  // trend — the standard intraday MTF pairing, as distinct from analyze()
  // above which is Daily+Weekly for swing/positional calls. Uses the same
  // SMC/Volume-Profile/Regime pipeline, just on intraday candles, so the
  // resulting entry/SL/targets are genuinely intraday-appropriate rather
  // than daily levels mislabeled as intraday.
  callMode: 'SWING' | 'INTRADAY' = 'SWING';
  analyzeIntraday(stock: LiveQuote) {
    // Out of hours the newest 15-minute candle is from the last session, so an "intraday"
    // call would look fresh while being stale. The button is disabled then; this is the guard.
    if (!this.hours.nse().open) return;
    this.analyzing     = stock.symbol;
    this.selectedStock = stock;
    this.callMode       = 'INTRADAY';
    forkJoin({
      m15: this.liveData.getIndianKlinesOnce(yahooStockTicker(stock.symbol), '5d', '15m'),
      h1:  this.liveData.getIndianKlinesOnce(yahooStockTicker(stock.symbol), '1mo', '60m'),
    }).subscribe(({ m15, h1 }) => {
      if (m15.length < 20) {
        // Intraday candles genuinely may not exist yet (pre-market, illiquid
        // stock) — don't fabricate a call on synthetic data for something
        // labeled "intraday", unlike the swing path's synthetic fallback.
        this.analyzing = '';
        this.tradeCall = null as any;
        this.intradayUnavailable = stock.symbol;
        return;
      }
      this.intradayUnavailable = '';
      const h1Data = h1.length >= 20 ? h1 : undefined;
      this.runAnalysisPipeline(stock, m15, h1Data, '15m');
    });
  }
  intradayUnavailable = '';

  /** The candles the open call was made from, for its odds. A scanner hit brings only its last 50. */
  callCandles: any[] | null = null;

  private runAnalysisPipeline(stock: LiveQuote, data: any[], higherTf: any[] | undefined, tf: string) {
    this.callCandles = data;
    this.tradeCall = this.stockAnalysis.analyze(stock.symbol, data, higherTf, tf);
    // A swing call is watched afterwards, so a change raises an alert from any screen.
    // Alerts follow stocks only: an index has no .NS listing to watch.
    if (tf === '1D' && !isIndexSymbol(stock.symbol)) this.signalAlerts.followStock(stock.symbol);
    this.modalVisible = true;
    this.analyzing    = '';
    this.selectedForHistory = stock.symbol;

    // If the chart for this symbol is already open, draw the new levels on
    // it immediately rather than requiring the user to reopen the chart.
    if (this.chartSymbol === stock.symbol) this.showChart = true;
  }

  // Bound into <app-stock-chart [tradeLevels]="chartTradeLevels()"> — only
  // supplies levels when they belong to the symbol currently on screen, so
  // switching charts never shows a stale call from a different stock.
  /** Opens the full analysis for a scanner result, as if its card had been tapped. */
  openScanHit(h: ScanHit) {
    const onPage = this.stocks.find(s => s.symbol === h.symbol);
    this.selectedStock = onPage ?? { symbol: h.symbol, name: h.name, sector: h.sector, price: h.price,
      change: 0, changePct: 0, high: h.price, low: h.price, open: h.price, volume: 0 };
    this.callMode = h.call.timeframe === '1D' ? 'SWING' : 'INTRADAY';
    this.tradeCall = h.call;
    this.callCandles = null;
    this.openOrb = h.orb ? { symbol: h.symbol, orb: h.orb } : null;
    this.selectedForHistory = h.symbol;
    this.modalVisible = true;
  }

  /** The breakout an opened opening-range scan result came with, said above its analysis. */
  private openOrb: { symbol: string; orb: OpeningRangeBreakout } | null = null;

  /** Shown on the analysis while NSE is closed: the call is built on the last session's prices. */
  modalNote(): string {
    const s = this.hours.nse();
    const o = this.openOrb?.symbol === this.selectedStock?.symbol && this.tradeCall?.timeframe === '5m' ? this.openOrb!.orb : null;
    if (o) {
      const t = new Date(o.breakoutTime * 1000).toLocaleTimeString('en-IN', { timeZone: 'Asia/Kolkata', hour: 'numeric', minute: '2-digit' });
      return `Opening-range breakout ${o.side === 'UP' ? 'above' : 'below'} today's 9:15 to 9:30 AM range at ${t}: `
        + `entry ${formatInr(o.entry)}, stop ${formatInr(o.stop)}, Target 1 ${formatInr(o.target1)}. `
        + `The levels below are from the 5-minute analysis and can differ.`;
    }
    return s.open ? '' : `${s.label}. This call uses prices up to the last close, so check it again once trading starts.`;
  }

  chartTradeLevels() {
    if (!this.tradeCall || this.selectedStock?.symbol !== this.chartSymbol) return null;
    return {
      entry: this.tradeCall.entry, stopLoss: this.tradeCall.stopLoss,
      target1: this.tradeCall.target1, target2: this.tradeCall.target2, target3: this.tradeCall.target3,
      direction: this.tradeCall.direction,
    };
  }

  openChart(symbol: string, event?: Event) {
    event?.stopPropagation();
    if (this.chartSymbol === symbol && this.showChart) { this.showChart = false; this.chartSymbol = ''; return; }
    this.chartSymbol = symbol;
    this.showChart = true;
  }

  // ── NIFTY 50 and SENSEX: a tap opens the index's chart and its swing call ──
  readonly indexSymbols = Object.keys(NSE_INDICES);
  indexName(symbol: string) { return displaySymbol(symbol); }
  indexQuote(symbol: string): IndexQuote { return symbol === '^BSESN' ? this.sensex : this.nifty; }

  /** The index on screen, or '' when its panel is closed. */
  openIndexSymbol(): string { return this.showChart && isIndexSymbol(this.chartSymbol) ? this.chartSymbol : ''; }

  /** The index as a quote the analysis and its pop-up can use. Volume is not a share count for an index, so it stays 0. */
  indexStock(symbol: string): LiveQuote {
    const q = this.indexQuote(symbol);
    const price = q.price ?? 0;
    return { symbol, name: displaySymbol(symbol), sector: 'Index', price, change: Number(q.change) || 0,
      changePct: Number(q.pct) || 0, high: q.high ?? price, low: q.low ?? price, open: price, volume: 0, stale: q.stale };
  }

  /** Opens the index's chart and runs its swing call; a second tap closes it. */
  openIndex(symbol: string) {
    if (this.openIndexSymbol() === symbol) { this.showChart = false; this.chartSymbol = ''; return; }
    this.chartSymbol = symbol;
    this.showChart = true;
    this.analyze(this.indexStock(symbol));
  }

  toggleFavorite(symbol: string, event: Event) {
    event.stopPropagation();
    const isFav = this.auth.isFavorite(symbol, 'STOCK');
    this.auth.toggleFavorite(symbol, 'STOCK', !isFav).subscribe();
  }

  isFav(symbol: string) { return this.auth.isFavorite(symbol, 'STOCK'); }

  /** Full rupee price with Indian digit grouping (₹1,262.40), not a rounded ₹1.26K. Always INR. */
  formatPrice(inrPrice: number): string {
    return IndianMarketComponent.inr(inrPrice);
  }
  static inr(v: number): string { return formatInr(v); }

  priceFormatter = (v: number) => this.formatPrice(v);

  // Signal filters (feature 8)
  activeSignalFilter = 'ALL';
  activeHoldFilter   = 'ALL';

  readonly signalFilters = [
    { label: 'All',          value: 'ALL' },
    { label: '🔥 Strong Buy', value: 'STRONG BUY' },
    { label: '▲ Buy',        value: 'BUY' },
    { label: '— Hold',       value: 'NEUTRAL' },
    { label: '▼ Sell',       value: 'SELL' },
    { label: '🔻 Strong Sell',value: 'STRONG SELL' },
  ];
  readonly holdFilters = [
    { label: 'All',       value: 'ALL' },
    { label: 'Intraday',  value: 'INTRADAY' },
    { label: 'Swing',     value: 'SWING' },
    { label: 'Long Term', value: 'LONGTERM' },
  ];

  setSignalFilter(v: string) { this.activeSignalFilter = v; }
  setHoldFilter(v: string)   { this.activeHoldFilter = v; }

  load() {
    // Re-trigger the subscription to reload data
    this.liveData.getIndianStocks().subscribe(stocks => {
      if (stocks?.length) { this.stocks = stocks; this.loading = false; }
    });
  }
}