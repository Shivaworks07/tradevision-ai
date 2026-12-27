import { Router } from '@angular/router';
import { cssColor, chartTheme, ThemeService } from '../../services/theme.service';
import { Component, Input, OnChanges, SimpleChanges, ViewChild, ElementRef, AfterViewInit, OnDestroy, inject, effect, ChangeDetectionStrategy } from '@angular/core';

import { createChart, IChartApi, ISeriesApi, CandlestickSeries, LineSeries, ColorType, Time, IPriceLine } from 'lightweight-charts';
import { LiveDataService } from '../../services/live-data.service';
import { TaEngineService } from '../../services/ta-engine.service';
import { CurrencyService } from '../../services/currency.service';
import { displaySymbol, yahooStockTicker } from '../../shared/symbols';
import { fitPrices, isAwayFromLive, scrollToLive } from '../../shared/chart-live';
import { MarketHoursService } from '../../services/market-hours.service';
import { Subscription } from 'rxjs';

/**
 * Trade levels to draw on the chart as horizontal price lines — entry, stop
 * loss, and targets. Optional: the chart works standalone (used across the
 * app for plain price viewing) and also as the visual home for an intraday
 * call (used from Featured Trades / intraday call panels), in which case
 * this input is supplied and the levels render directly on the candles.
 */
export interface ChartTradeLevels {
  entry?: number;
  stopLoss?: number;
  target1?: number;
  target2?: number;
  target3?: number;
  direction?: 'LONG' | 'SHORT' | 'WAIT';
}

const STOCK_TF_KEY = 'tv_stock_chart_tf';
const STOCK_TF_KEYS = ['1m', '5m', '15m', '30m', '1h', '1mo', '3mo', '6mo', '1y'];

@Component({
    selector: 'app-stock-chart',
    imports: [],
    template: `
    <div class="sc-wrap">
      <div class="sc-header">
        <span class="sc-sym">{{name()}} · {{ isIntraday() ? intervalLabel() + ' Intraday' : rangeLabel() + ' Daily' }} Chart
          @if (live) { <span class="sc-live" title="Updates every few seconds while NSE is open">● LIVE</span> }
          @else if (!loading && !error) { <span class="sc-closed">{{hours.nse().open ? '' : 'Market closed · last session'}}</span> }
        </span>
        <div class="sc-tfs">
          <span class="sc-tf-group-label">Intraday</span>
          @for (t of intradayTfs; track t) {
            <button [class.active]="activeTf===t.key" (click)="setTimeframe(t.key)">{{t.label}}</button>
          }
          <span class="sc-tf-divider"></span>
          <span class="sc-tf-group-label">Daily</span>
          @for (r of dailyRanges; track r) {
            <button [class.active]="activeTf===r.key" (click)="setTimeframe(r.key)">{{r.label}}</button>
          }
        </div>
        <button class="sc-alert" (click)="setAlert()" [disabled]="!candles.length" title="Get told when it reaches a price" aria-label="Set a price alert">🔔</button>
        <button class="sc-close" (click)="close()">✕</button>
      </div>
      @if (loading) {
        <div class="sc-loading"><div class="sc-spin"></div> Loading chart…</div>
      }
      @if (error) {
        <div class="sc-error">{{error}}</div>
      }
      <div class="sc-canvas-wrap">
        <div #chartEl class="sc-canvas" [style.display]="loading||error?'none':'block'"></div>
        @if (awayFromLive && !loading && !error) {
          <button class="chart-live-btn" (click)="goLive()" title="Back to the latest candle" aria-label="Back to the latest candle">↻</button>
        }
      </div>
      @if (!loading && !error) {
        <div class="sc-legend">
          <span class="le ema9">EMA9</span>
          <span class="le ema20">EMA20</span>
          <span class="le ema50">EMA50</span>
          @if (tradeLevels?.entry) {
            <span class="le entry">— Entry</span>
          }
          @if (tradeLevels?.stopLoss) {
            <span class="le sl">— Stop Loss</span>
          }
          @if (tradeLevels?.target1) {
            <span class="le tgt">— Targets</span>
          }
        </div>
      }
    </div>
    `,
    changeDetection: ChangeDetectionStrategy.Eager,
    styles: [`
    .sc-wrap { background:var(--tv-bg-0); border:1px solid var(--tv-line); border-radius:12px; overflow:hidden; margin-top:10px; }
    .sc-header { display:flex; align-items:center; gap:10px; padding:10px 14px; background:var(--tv-bg-1); border-bottom:1px solid var(--tv-line); flex-wrap:wrap; }
    .sc-sym { font-size:11px; font-weight:700; color:var(--tv-text-1); flex:1; min-width:160px; }
    .sc-tfs { display:flex; align-items:center; gap:3px; flex-wrap:wrap;
      button { padding:3px 8px; border-radius:5px; border:1px solid var(--tv-line); background:transparent; color:var(--tv-text-2); font-family:'Space Grotesk',sans-serif; font-size:11px; cursor:pointer; transition:all 0.15s; &:hover,&.active { background:rgba(255,153,0,0.1); color:var(--tv-orange); border-color:var(--tv-orange); } }
    }
    .sc-tf-group-label { font-size:11px; color:var(--tv-text-3); text-transform:uppercase; letter-spacing:0.5px; margin-right:2px; }
    .sc-tf-divider { width:1px; height:14px; background:var(--tv-line); margin:0 4px; }
    .sc-live { margin-left:8px; color:var(--tv-green); font-size:11px; font-weight:700; animation:blink 1.6s ease-in-out infinite; }
    .sc-closed { margin-left:8px; color:var(--tv-text-3); font-size:11px; font-weight:500; }
    @keyframes blink { 50% { opacity:.4; } }
    .sc-alert { background:none; border:1px solid var(--tv-line); border-radius:6px; color:var(--tv-text-2); cursor:pointer; font-size:13px; min-width:30px; min-height:28px;
      &:hover:not(:disabled) { border-color:var(--tv-cyan); } &:disabled { opacity:.4; cursor:default; } }
    .sc-close { background:none; border:none; color:var(--tv-text-3); cursor:pointer; font-size:14px; &:hover { color:var(--tv-red); } }
    .sc-loading { display:flex; align-items:center; gap:8px; padding:20px; color:var(--tv-text-2); font-size:12px; }
    .sc-spin { width:14px; height:14px; border:2px solid var(--tv-line); border-top-color:var(--tv-orange); border-radius:50%; animation:spin 0.8s linear infinite; }
    .sc-error { padding:14px; color:var(--tv-red); font-size:12px; }
    .sc-canvas { width:100%; }
    .sc-canvas-wrap { position:relative; }
    .chart-live-btn { position:absolute; right:64px; bottom:34px; z-index:3; width:28px; height:28px; padding:0; border-radius:50%;
      border:1px solid var(--tv-line-2); background:var(--tv-bg-2); color:var(--tv-text-1); font-size:15px; line-height:1;
      cursor:pointer; opacity:.9; box-shadow:0 2px 8px rgba(0,0,0,.35); }
    .chart-live-btn:hover, .chart-live-btn:focus-visible { opacity:1; border-color:var(--tv-cyan); color:var(--tv-cyan); }
    .sc-legend { display:flex; gap:10px; padding:6px 14px; background:var(--tv-bg-0); font-size:11px; font-family:'JetBrains Mono',monospace; flex-wrap:wrap; }
    .le { &.ema9 { color:#FFD700; } &.ema20 { color:var(--tv-cyan); } &.ema50 { color:var(--tv-orange); } &.entry { color:var(--tv-purple-text); } &.sl { color:var(--tv-red); } &.tgt { color:var(--tv-green); } }
    @keyframes spin { to { transform:rotate(360deg); } }
  `]
})
export class StockChartComponent implements OnChanges, AfterViewInit, OnDestroy {
  @Input() symbol = '';
  /** 'NIFTY 50' for ^NSEI; a stock's own symbol otherwise. */
  name() { return displaySymbol(this.symbol); }
  @Input() visible = false;
  @Input() tradeLevels: ChartTradeLevels | null = null;
  @ViewChild('chartEl') chartEl!: ElementRef;

  private readonly themeSvc = inject(ThemeService);
  /** Charts draw on a canvas, so CSS can't recolour them: re-apply the palette when the theme changes. */
  private readonly recolourCharts = effect(() => {
    this.themeSvc.theme();
    setTimeout(() => { try { this.chart?.applyOptions(chartTheme()); } catch { /* chart not created yet */ } });
  });
  private liveData = inject(LiveDataService);
  private ta       = inject(TaEngineService);
  currency         = inject(CurrencyService);

  // Yahoo keeps 1-minute candles for 7 days and 5- to 30-minute ones for 60.
  readonly intradayTfs = [
    { key: '1m',  label: '1m',  range: '5d',  interval: '1m',  pollMs: 5_000 },
    { key: '5m',  label: '5m',  range: '5d',  interval: '5m',  pollMs: 10_000 },
    { key: '15m', label: '15m', range: '1mo', interval: '15m', pollMs: 15_000 },
    { key: '30m', label: '30m', range: '1mo', interval: '30m', pollMs: 15_000 },
    { key: '1h',  label: '1H',  range: '3mo', interval: '60m', pollMs: 30_000 },
  ];
  readonly dailyRanges = [
    { key: '1mo', label: '1M', range: '1mo', interval: '1d' },
    { key: '3mo', label: '3M', range: '3mo', interval: '1d' },
    { key: '6mo', label: '6M', range: '6mo', interval: '1d' },
    { key: '1y',  label: '1Y', range: '1y',  interval: '1d' },
  ];

  /** The timeframe last picked on any stock chart, so the next chart opens on it. */
  activeTf = StockChartComponent.savedTf();
  loading = false;
  error   = '';

  private chart: IChartApi | null = null;
  /** The user has scrolled back past the newest candle; shows the back-to-live button. */
  awayFromLive = false;
  private candleSer: ISeriesApi<'Candlestick',Time>|null=null;
  private ema9S: ISeriesApi<'Line',Time>|null=null;
  private ema20S:ISeriesApi<'Line',Time>|null=null;
  private ema50S:ISeriesApi<'Line',Time>|null=null;
  private priceLines: IPriceLine[] = [];

  constructor() {
    effect(() => {
      this.currency.currency(); this.currency.usdToInr();
    });
  }

  ngAfterViewInit() { if (this.visible && this.symbol) this.initAndLoad(); }

  ngOnChanges(c: SimpleChanges) {
    if (c['visible']?.currentValue && this.symbol && this.chartEl) {
      setTimeout(() => this.initAndLoad(), 50);
    }
    if (c['tradeLevels'] && !c['tradeLevels'].firstChange && this.candleSer) {
      this.drawTradeLevels();
    }
  }

  /** Back to the newest candle, keeping the zoom. */
  goLive() { scrollToLive(this.chart); this.awayFromLive = false; }

  ngOnDestroy() { this.stopLive(); try { this.chart?.remove(); } catch(e) {} this.chart = null; }

  isIntraday(): boolean { return this.intradayTfs.some(t => t.key === this.activeTf); }
  intervalLabel(): string { return this.intradayTfs.find(t => t.key === this.activeTf)?.label ?? ''; }
  rangeLabel(): string { return this.dailyRanges.find(r => r.key === this.activeTf)?.label ?? '3M'; }

  setTimeframe(key: string) {
    this.activeTf = key;
    try { localStorage.setItem(STOCK_TF_KEY, key); } catch {}
    this.loadData();
  }

  private static savedTf(): string {
    try {
      const k = localStorage.getItem(STOCK_TF_KEY);
      return k && STOCK_TF_KEYS.includes(k) ? k : '15m';
    } catch { return '15m'; }
  }
  close() { this.stopLive(); this.chart?.remove(); this.chart=null; }

  private router = inject(Router);
  /** Opens Alerts with this stock (or index) and its last price filled in. */
  setAlert() {
    const last = this.candles[this.candles.length - 1]?.close;
    const symbol = this.symbol.replace(/\.NS$/, '');
    this.router.navigate(['/app/alerts'], { queryParams: { market: 'STOCK', symbol, name: this.name(),
      ...(last ? { price: +last.toFixed(2) } : {}) } });
  }

  // ── Live updates: while NSE is open the newest candles are read again every few seconds
  // and merged in, so the forming candle moves and a new one starts on time. ──
  readonly hours = inject(MarketHoursService);
  live = false;
  candles: { time: number; open: number; high: number; low: number; close: number }[] = [];
  private liveTimer?: ReturnType<typeof setInterval>;
  private liveSub?: Subscription;
  /** Bumped on every full load, so a slow answer for an earlier timeframe is dropped. */
  private loadSeq = 0;

  private startLive() {
    this.stopLive();
    const tf = this.intradayTfs.find(t => t.key === this.activeTf);
    const every = tf?.pollMs ?? 30_000;
    this.live = this.hours.nse().open;
    this.liveTimer = setInterval(() => this.pollLatest(), every);
  }

  private stopLive() {
    if (this.liveTimer) clearInterval(this.liveTimer);
    this.liveTimer = undefined;
    this.liveSub?.unsubscribe();
    this.live = false;
  }

  /** Reads today's candles for the current timeframe and merges them into the chart. */
  private pollLatest() {
    this.live = this.hours.nse().open;
    if (!this.live || !this.candleSer || (typeof document !== 'undefined' && document.hidden)) return;
    if (this.liveSub && !this.liveSub.closed) return;   // the last read hasn't answered yet
    const tf = this.intradayTfs.find(t => t.key === this.activeTf);
    const seq = this.loadSeq;
    this.liveSub = this.liveData.getIndianKlinesRange(yahooStockTicker(this.symbol), tf ? '1d' : '5d', tf?.interval ?? '1d')
      .subscribe(latest => { if (seq === this.loadSeq) this.merge(latest); });
  }

  /** Replaces candles with the same time and appends newer ones; older history stays as it is. */
  merge(latest: { time: number; open: number; high: number; low: number; close: number }[]) {
    if (!latest.length || !this.candles.length || !this.candleSer) return;
    const last = this.candles[this.candles.length - 1].time;
    for (const c of latest) {
      if (c.time < last) continue;
      if (c.time === this.candles[this.candles.length - 1].time) this.candles[this.candles.length - 1] = c;
      else this.candles.push(c);
      this.candleSer.update({ time: c.time as Time, open: c.open, high: c.high, low: c.low, close: c.close });
    }
    this.drawEmas();
  }

  private drawEmas() {
    const closes = this.candles.map(c => c.close);
    const setE = (s: ISeriesApi<'Line', Time> | null, p: number) => {
      if (!s || closes.length < p) return; const k = 2 / (p + 1);
      let v = closes.slice(0, p).reduce((a, b) => a + b, 0) / p; const d: any[] = [];
      for (let i = p; i < closes.length; i++) { v = closes[i] * k + v * (1 - k); d.push({ time: this.candles[i].time as Time, value: v }); }
      s.setData(d);
    };
    setE(this.ema9S, 9); setE(this.ema20S, 20); setE(this.ema50S, 50);
  }

  private initAndLoad() {
    if (!this.chartEl?.nativeElement) return;
    this.chart?.remove();
    this.chart = createChart(this.chartEl.nativeElement, {
      width: this.chartEl.nativeElement.offsetWidth, height: 340,
      layout: { background:{type:ColorType.Solid,color:cssColor('tv-bg-0')}, textColor:cssColor('tv-text-2') },
      grid: { vertLines:{color:cssColor('tv-bg-3')}, horzLines:{color:cssColor('tv-bg-3')} },
      rightPriceScale: { borderColor:cssColor('tv-line') },
      timeScale: { borderColor:cssColor('tv-line'), timeVisible:true, secondsVisible:false },
    });
    this.candleSer = this.chart.addSeries(CandlestickSeries, { upColor:'#00FF88', downColor:'#FF3B5C', borderUpColor:'#00FF88', borderDownColor:'#FF3B5C', wickUpColor:'#00FF88', wickDownColor:'#FF3B5C' });
    this.ema9S  = this.chart.addSeries(LineSeries, { color:'#FFD700', lineWidth:1, priceLineVisible:false, lastValueVisible:false });
    this.ema20S = this.chart.addSeries(LineSeries, { color:'#00D4FF', lineWidth:1, priceLineVisible:false, lastValueVisible:false });
    this.ema50S = this.chart.addSeries(LineSeries, { color:'#FF9900', lineWidth:1, priceLineVisible:false, lastValueVisible:false });
    new ResizeObserver(()=>{if(this.chart)try{this.chart.applyOptions({width:this.chartEl.nativeElement.offsetWidth});}catch(e){}}).observe(this.chartEl.nativeElement);
    this.awayFromLive = false;
    this.chart.timeScale().subscribeVisibleLogicalRangeChange(() => { this.awayFromLive = isAwayFromLive(this.chart); });
    this.loadData();
  }

  private loadData() {
    if (!this.chart || !this.candleSer) return;
    this.loading = true; this.error = '';
    this.stopLive();
    const seq = ++this.loadSeq;

    const tf = this.intradayTfs.find(t => t.key === this.activeTf) ?? this.dailyRanges.find(r => r.key === this.activeTf)!;

    this.liveData.getIndianKlinesRange(yahooStockTicker(this.symbol), tf.range, tf.interval).subscribe({
      next: candles => {
        if (seq !== this.loadSeq) return;
        if (!candles.length) {
          this.error = this.isIntraday()
            ? `No ${this.intervalLabel()} intraday data available for ${this.name()} right now.`
            : 'No chart data available';
          this.loading = false;
          return;
        }
        this.candles = candles.map(c => ({ time: c.time, open: c.open, high: c.high, low: c.low, close: c.close }));
        this.candleSer!.setData(this.candles.map(c=>({time:c.time as Time,open:c.open,high:c.high,low:c.low,close:c.close})));
        this.drawEmas();
        this.chart!.timeScale().fitContent();
        fitPrices(this.chart);
        this.drawTradeLevels();
        this.loading = false;
        this.startLive();
      },
      error: () => { this.error = 'Chart data unavailable'; this.loading = false; }
    });
  }

  private drawTradeLevels() {
    if (!this.candleSer) return;
    for (const line of this.priceLines) { try { this.candleSer.removePriceLine(line); } catch(e) {} }
    this.priceLines = [];
    if (!this.tradeLevels) return;

    const add = (price: number | undefined, color: string, title: string) => {
      if (price == null || price <= 0) return;
      this.priceLines.push(this.candleSer!.createPriceLine({
        price, color, lineWidth: 2, lineStyle: 2, axisLabelVisible: true, title,
      }));
    };

    add(this.tradeLevels.entry,    '#7B61FF', 'Entry');
    add(this.tradeLevels.stopLoss, '#FF3B5C', 'SL');
    add(this.tradeLevels.target1,  '#00FF88', 'T1');
    add(this.tradeLevels.target2,  '#00FF88', 'T2');
    add(this.tradeLevels.target3,  '#00FF88', 'T3');
  }
}
