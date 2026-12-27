import { cssColor, chartTheme, ThemeService } from '../../services/theme.service';
import { environment } from '../../../environments/environment';
import { Component, OnInit, OnDestroy, ViewChild, ElementRef, AfterViewInit, ChangeDetectorRef, inject, effect, ChangeDetectionStrategy } from '@angular/core';
import { CommonModule } from '@angular/common';
import { RouterLink, ActivatedRoute, Router } from '@angular/router';
import { FormsModule } from '@angular/forms';
import { HttpClient } from '@angular/common/http';
import { Subscription, debounceTime, Subject, distinctUntilChanged, switchMap, of, catchError, forkJoin, interval, filter, timeout } from 'rxjs';

/** How long the chart waits for Binance before it shows an error with a Retry button. */
const CHART_LOAD_TIMEOUT_MS = 20_000;
import { createChart, IChartApi, ISeriesApi, CandlestickSeries, LineSeries, HistogramSeries, ColorType, Time, IPriceLine } from 'lightweight-charts';
import { LiveDataService } from '../../services/live-data.service';
import { BinanceStreamService, StreamEvent } from '../../services/binance-stream.service';
import { SmcEngineService } from '../../services/smc-engine.service';
import { MarketRegimeService, RegimeState } from '../../services/market-regime.service';
import { RiskEngineService, TradeRisk } from '../../services/risk-engine.service';
import { OrderFlowService, OrderFlowAnalysis } from '../../services/order-flow.service';
import { VolumeProfileService, VolumeProfile } from '../../services/volume-profile.service';
import { TaEngineService, TradeCall, OHLCV } from '../../services/ta-engine.service';
import { AuthService } from '../../services/auth.service';
import { CurrencyService } from '../../services/currency.service';
import { NotificationService } from '../../services/notification.service';
import { AnalysisModalComponent } from '../analysis-modal/analysis-modal.component';
import { CallHistoryComponent } from '../call-history/call-history.component';
import { FearGreedComponent } from '../fear-greed/fear-greed.component';
import { SignalAlertService } from '../../services/signal-alert.service';
import { binancePair } from '../../shared/symbols';
import { fitPrices, isAwayFromLive, scrollToLive } from '../../shared/chart-live';
import { CryptoAnalysisService } from '../../services/crypto-analysis.service';
import { CryptoScannerComponent } from '../crypto-scanner/crypto-scanner.component';
import { CryptoScanHit } from '../../services/crypto-scanner.service';
import { TestedRateComponent } from '../../shared/tested-rate.component';

interface CoinResult { id:string; symbol:string; name:string; thumb?:string; market_cap_rank?:number; }

/** The coin and timeframe last open on this page. */
const LAST_PLACE_KEY = 'tv_last_crypto';

@Component({
    selector: 'app-crypto-terminal',
    imports: [TestedRateComponent, CommonModule, FormsModule, RouterLink, AnalysisModalComponent, CallHistoryComponent, FearGreedComponent, CryptoScannerComponent],
    templateUrl: './crypto-terminal.component.html',
    changeDetection: ChangeDetectionStrategy.Eager,
    styleUrls: ['./crypto-terminal.component.scss']
})
export class CryptoTerminalComponent implements OnInit, OnDestroy, AfterViewInit {
  @ViewChild('chartContainer') chartRef!: ElementRef;
  @ViewChild('rsiContainer')   rsiRef!: ElementRef;
  @ViewChild('macdContainer')  macdRef!: ElementRef;

  private readonly themeSvc = inject(ThemeService);
  /** Charts draw on a canvas, so CSS can't recolour them: re-apply the palette when the theme changes. */
  private readonly recolourCharts = effect(() => {
    this.themeSvc.theme();
    setTimeout(() => { try { this.chart?.applyOptions(chartTheme('tv-bg-1')); this.rsiChart?.applyOptions(chartTheme()); this.macdChart?.applyOptions(chartTheme()); } catch { /* chart not created yet */ } });
  });
  private liveData = inject(LiveDataService);
  private ta       = inject(TaEngineService);
  private signalAlerts = inject(SignalAlertService);
  currency         = inject(CurrencyService);
  private notif    = inject(NotificationService);
  private cdr      = inject(ChangeDetectorRef);
  private smc      = inject(SmcEngineService);
  private regime   = inject(MarketRegimeService);
  risk     = inject(RiskEngineService);
  private cryptoAnalysis = inject(CryptoAnalysisService);
  private host = inject<ElementRef<HTMLElement>>(ElementRef);
  private route = inject(ActivatedRoute);
  private nav = inject(Router);
  /** Set once the charts exist; a ?coin= link after that switches the chart in place. */
  private viewReady = false;
  regimeState: RegimeState | null = null;
  tradeRisk:   TradeRisk   | null = null;
  private of       = inject(OrderFlowService);
  private vp       = inject(VolumeProfileService);
  // Phase 1 analysis results
  smcAnalysis: any = null;
  ofAnalysis:  OrderFlowAnalysis | null = null;
  vpAnalysis:  VolumeProfile | null = null;
  loadingPhase1 = false;
  private http     = inject(HttpClient);
  auth             = inject(AuthService);

  // Timeframe descriptions
  readonly TF_INFO: Record<string,{label:string;type:string;desc:string;best:string}> = {
    '3m':  { label:'3 Minute',  type:'Scalping',      desc:'3-minute candles. Less noise than 1m. Good for quick scalp entries.', best:'Scalpers' },
    '6m':  { label:'6 Hour',    type:'Swing Trading', desc:'6-hour candles. Medium-term trend following. Good for multi-day swings.', best:'Swing traders' },
    '1y':  { label:'1 Year',    type:'Position',      desc:'Daily candles for 1 year. Long-term trend and key support/resistance.', best:'Position traders, investors' },
    '3y':  { label:'3 Year',    type:'Position',      desc:'Weekly candles for 3 years. Major bull/bear cycles, macro trends.', best:'Long-term investors' },
    '1m':  { label:'1 Minute',  type:'Scalping',      desc:'Extreme short-term. Noise-heavy, very fast signals. Only for experienced scalpers watching screen continuously.', best:'Scalpers, Market Makers' },
    '5m':  { label:'5 Minute',  type:'Scalping',      desc:'Short-term scalping. Good for quick in/out trades during high volatility. Requires tight stop losses.', best:'Day traders, Scalpers' },
    '15m': { label:'15 Minute', type:'Intraday',      desc:'Intraday trading. Sweet spot for day traders. Filters most noise while giving timely signals within the day.', best:'Day traders' },
    '30m': { label:'30 Minute', type:'Intraday',      desc:'Intraday to short swing. Good for catching intraday trends. Signals are more reliable than 15m.', best:'Day traders, Swing traders' },
    '1h':  { label:'1 Hour',    type:'Swing Trading', desc:'Best for swing trading. Balances signal quality with timeliness. Most popular timeframe for crypto traders.', best:'Swing traders (recommended)' },
    '4h':  { label:'4 Hour',    type:'Swing Trading', desc:'Medium-term swing trades lasting 1-3 days. Very reliable signals. Used by professional traders worldwide.', best:'Position traders, Professionals' },
    '1d':  { label:'Daily',     type:'Position',      desc:'Long-term position trading. Highly reliable signals. Best for identifying major trends. Hold for weeks/months.', best:'Investors, Position traders' },
  };

  readonly COIN_BINANCE_MAP: Record<string,string> = {
    'BTC':'BTCUSDT','ETH':'ETHUSDT','SOL':'SOLUSDT','BNB':'BNBUSDT','XRP':'XRPUSDT',
    'ADA':'ADAUSDT','AVAX':'AVAXUSDT','DOGE':'DOGEUSDT','DOT':'DOTUSDT','LINK':'LINKUSDT',
    'ONDO':'ONDOUSDT','FET':'FETUSDT','NEAR':'NEARUSDT','UNI':'UNIUSDT','INJ':'INJUSDT',
    'SHIB':'SHIBUSDT','LTC':'LTCUSDT','MATIC':'POLUSDT','POL':'POLUSDT','TRX':'TRXUSDT','XLM':'XLMUSDT',
    'APT':'APTUSDT','SUI':'SUIUSDT','ARB':'ARBUSDT','OP':'OPUSDT','GRT':'GRTUSDT',
    'FIL':'FILUSDT','ATOM':'ATOMUSDT','ALGO':'ALGOUSDT','VET':'VETUSDT','ICP':'ICPUSDT',
    'HBAR':'HBARUSDT','RNDR':'RENDERUSDT','RENDER':'RENDERUSDT','IMX':'IMXUSDT','WLD':'WLDUSDT','SEI':'SEIUSDT',
    'TIA':'TIAUSDT','STRK':'STRKUSDT','PEPE':'PEPEUSDT','W':'WUSDT','JUP':'JUPUSDT',
    'JTO':'JTOUSDT','PYTH':'PYTHUSDT','THETA':'THETAUSDT','AAVE':'AAVEUSDT','MKR':'MKRUSDT',
    'S':'SUSDT','FTM':'SUSDT','OM':'OMUSDT','AXL':'AXLUSDT','BONK':'BONKUSDT','WIF':'WIFUSDT',
    'POPCAT':'POPCATUSDT','NEIRO':'NEIROUSDT','FLOKI':'FLOKIUSDT','MEW':'MEWUSDT',
  };

  readonly INTERVALS = ['1m','3m','5m','15m','30m','1h','4h','1d','1w','1y','3y'];

  indicators = [
    { id:'ema',   label:'EMA 9/20/50/200', color:'#00D4FF', active:true,  desc:'Trend direction' },
    { id:'bb',    label:'Bollinger Bands', color:'#7B61FF', active:true,  desc:'Volatility bands' },
    { id:'rsi',   label:'RSI (14)',        color:'#FF9900', active:true,  desc:'Momentum oscillator' },
    { id:'macd',  label:'MACD',            color:'#00FF88', active:false, desc:'Trend + momentum' },
    { id:'vwap',  label:'VWAP',            color:'#FF3B5C', active:false, desc:'Institutional ref price' },
  ];

  // Coin search
  coinSearch     = '';
  coinResults: CoinResult[] = [];
  showCoinDrop   = false;
  searching      = false;
  private searchSubj = new Subject<string>();

  selectedSymbol  = 'BTC';
  selectedName    = 'Bitcoin';
  selectedBinance = 'BTCUSDT';
  selectedCoinId  = 'bitcoin';
  selectedInterval = '1h';

  /** Shows a scanner result on the chart: that coin on the timeframe the scan used. */
  openScanHit(h: CryptoScanHit) {
    this.selectedSymbol  = h.symbol;
    this.selectedName    = h.name;
    this.selectedCoinId  = '';
    this.selectedBinance = h.pair;
    this.selectedInterval = h.tf;
    this.coinSearch      = h.name;
    this.showCoinDrop    = false;
    this.loadCandles();
    // The app scrolls inside its main panel, not the window.
    this.host.nativeElement.scrollIntoView({ behavior: 'smooth', block: 'start' });
  }

  // Timeframe tooltip
  showTfTooltip   = false;
  tfTooltipData:  { label:string;type:string;desc:string;best:string } | null = null;

  candles:    OHLCV[] = [];
  private _tradeCall: TradeCall | null = null;
  private tradeLevelPriceLines: IPriceLine[] = [];
  private lastAlertSignal = new Map<string, string>();

  /** Alerts when the signal for the same symbol and timeframe has changed since it was last looked at. */
  private alertOnSignalChange() {
    this.signalAlerts.follow({ symbol: this.selectedSymbol, binance: this.selectedBinance, interval: this.selectedInterval });
    const call = this.tradeCall;
    if (!call) return;
    const key  = `${this.selectedSymbol}:${this.selectedInterval}`;
    const prev = this.lastAlertSignal.get(key);
    this.lastAlertSignal.set(key, call.signal);
    if (prev && prev !== call.signal && call.direction !== 'WAIT') {
      this.notif.notifySignalChange(this.selectedSymbol, prev, call.signal, call.confidence, call.entry, 'CRYPTO');
    }
  }
  get tradeCall(): TradeCall | null { return this._tradeCall; }
  set tradeCall(v: TradeCall | null) {
    this._tradeCall = v;
    this.drawTradeLevelsOnChart();
  }

  // Draws entry/SL/target lines from the current call directly on the
  // candle chart. Safe to call before the chart exists (e.g. tradeCall set
  // during initial load) — silently no-ops until candleSer is ready, and
  // ngAfterViewInit-adjacent chart init will trigger a redraw via the next
  // selectedInterval/symbol change that re-runs analysis anyway. Always
  // clears prior lines first so switching symbols never leaves stale levels
  // from a different coin overlaid on the new chart.
  private drawTradeLevelsOnChart() {
    if (!this.candleSer) return;
    for (const line of this.tradeLevelPriceLines) { try { this.candleSer.removePriceLine(line); } catch(e) {} }
    this.tradeLevelPriceLines = [];
    const call = this._tradeCall;
    if (!call || call.direction === 'WAIT') return;

    // The call's levels are in USD; the candles are drawn in the selected currency.
    const rate = this.displayRate();
    const add = (price: number | undefined, color: string, title: string) => {
      if (price == null || price <= 0) return;
      this.tradeLevelPriceLines.push(this.candleSer!.createPriceLine({
        price: price * rate, color, lineWidth: 2, lineStyle: 2, axisLabelVisible: true, title,
      }));
    };
    add(call.entry,    '#7B61FF', 'Entry');
    add(call.stopLoss, '#FF3B5C', 'SL');
    add(call.target1,  '#00FF88', 'T1');
    add(call.target2,  '#00FF88', 'T2');
    add(call.target3,  '#00FF88', 'T3');
  }
  loading     = true;
  error       = '';
  lastUpdated = '';
  /** Chart refresh cadence for the selected interval (Binance REST polling, not a WebSocket stream). */
  get pollSeconds(): number { return Math.round(this.liveData.tfRefresh(this.selectedInterval) / 1000); }
  modalVisible = false;
  historyRefresh = 0;
  mtfEnabled    = true;
  isFullscreen  = false;
  countdown     = 0;       // seconds until next refresh
  countdownMax  = 60;
  private countdownSub?:   Subscription;
  /** The user has scrolled back past the newest candle; shows the back-to-live button. */
  awayFromLive = false;
  private userHasZoomed    = false;   // don't reset view if user zoomed/panned
  private isLoadingHistory = false;   // prevent multiple simultaneous history loads
  private liveSub?: Subscription;
  private wsSub?: Subscription;
  private stream = inject(BinanceStreamService);
  /** 'LIVE' only while the WebSocket is connected and receiving frames; otherwise the chart is REST-polled. */
  feedMode: 'LIVE' | 'POLLING' = 'POLLING';
  private lastRestAt = 0;
  private lastFullRefresh = 0;
  private static readonly REST_HEAL_MS = 5 * 60_000;
  private static readonly FULL_REFRESH_MS = 5_000;
  get feedLabel(): string {
    return this.feedMode === 'LIVE' ? 'LIVE' : 'POLLING · ' + Math.round(this.liveData.tfRefresh(this.selectedInterval) / 1000) + 's';
  }

  private chart:      IChartApi | null = null;
  private candleSer:  ISeriesApi<'Candlestick',Time> | null = null;
  private ema9S:      ISeriesApi<'Line',Time>|null=null;
  private ema20S:     ISeriesApi<'Line',Time>|null=null;
  private ema50S:     ISeriesApi<'Line',Time>|null=null;
  private ema200S:    ISeriesApi<'Line',Time>|null=null;
  private bbUpperS:   ISeriesApi<'Line',Time>|null=null;
  private bbMidS:     ISeriesApi<'Line',Time>|null=null;
  private bbLowerS:   ISeriesApi<'Line',Time>|null=null;
  private vwapS:      ISeriesApi<'Line',Time>|null=null;
  private rsiChart:   IChartApi | null = null;
  private rsiSer:     ISeriesApi<'Line',Time>|null=null;
  private rsiUpper:   ISeriesApi<'Line',Time>|null=null;
  private rsiLower:   ISeriesApi<'Line',Time>|null=null;
  private macdChart:  IChartApi | null = null;
  private macdLineSer:ISeriesApi<'Line',Time>|null=null;
  private macdSigSer: ISeriesApi<'Line',Time>|null=null;
  private macdHistSer:ISeriesApi<'Histogram',Time>|null=null;

  private subs:     Subscription[] = [];
  private resizeObs: ResizeObserver[] = [];
  private destroyed = false;
  private klineSub?: Subscription;

  get showRSI()  { return this.indicators.find(i=>i.id==='rsi')?.active; }
  get showMACD() { return this.indicators.find(i=>i.id==='macd')?.active; }
  get showEMA()  { return this.indicators.find(i=>i.id==='ema')?.active; }
  get showBB()   { return this.indicators.find(i=>i.id==='bb')?.active; }
  get showVWAP() { return this.indicators.find(i=>i.id==='vwap')?.active; }
  get currentTickerUSD() { return this.candles[this.candles.length-1]?.close||0; }

  constructor() {
    effect(() => {
      const cur = this.currency.currency(); const rate = this.currency.usdToInr();
      if (!this.destroyed && this.candles.length>0 && this.chart) {
        try { this.rebuildChart(); } catch(e) { console.warn('Chart rebuild',e); }
        // These two panels write prices inside sentences, so they are written again in the new currency.
        if (this.smcAnalysis) this.smcAnalysis = this.smc.analyze(this.candles, this.selectedSymbol, this.getPriceFormatter());
        if (this.vpAnalysis)  this.vpAnalysis  = this.vp.analyze(this.candles, undefined, this.getPriceFormatter());
        this.cdr.markForCheck();
      }
    });
    effect(() => { this.currency.currency(); fitPrices(this.chart); });
  }

  ngOnInit() {
    this.restorePlace();
    // ?coin=BTC from an alert, the search bar or a shared link: open that coin. Later changes
    // (searching again while on this page) switch the chart in place.
    this.subs.push(this.route.queryParamMap.subscribe(q => {
      if (q.has('coin')) {
        // Used once: cleared, so opening the same one again from search still works.
        queueMicrotask(() => this.nav.navigate([], { relativeTo: this.route, queryParams: {}, replaceUrl: true }));
      }
      const sym = (q.get('coin') || '').toUpperCase().replace(/USDT$/, '');
      if (!/^[A-Z0-9]{1,15}$/.test(sym) || sym === this.selectedSymbol) return;
      const known = this.liveData.ALL_CRYPTO.find(c => c.symbol.toUpperCase() === sym);
      const coin = { id: known?.id ?? '', symbol: sym, name: known?.name ?? sym };
      if (this.viewReady) { this.selectCoin(coin); return; }
      this.selectedSymbol  = coin.symbol;
      this.selectedName    = coin.name;
      this.selectedCoinId  = coin.id;
      this.selectedBinance = this.COIN_BINANCE_MAP[coin.symbol] || binancePair(coin.symbol);
    }));
    // Live CoinGecko search
    this.subs.push(
      this.searchSubj.pipe(
        debounceTime(400),
        distinctUntilChanged(),
        switchMap(q => {
          if (!q || q.length < 2) {
            this.coinResults = this.liveData.ALL_CRYPTO.slice(0,20).map(c=>({id:c.id,symbol:c.symbol,name:c.name}));
            return of(null);
          }
          this.searching = true;
          return this.http.get<any>(`${environment.coingeckoUrl}/api/v3/search?query=${encodeURIComponent(q)}`).pipe(
            catchError(() => of(null))
          );
        })
      ).subscribe((r: any) => {
        this.searching = false;
        if (r?.coins) {
          this.coinResults = r.coins.slice(0,15).map((c:any) => ({
            id: c.id, symbol: c.symbol?.toUpperCase(), name: c.name, thumb: c.thumb, market_cap_rank: c.market_cap_rank
          }));
        }
      })
    );
    this.coinResults = this.liveData.ALL_CRYPTO.slice(0,20).map(c=>({id:c.id,symbol:c.symbol,name:c.name}));
  }

  ngAfterViewInit() {
    // Small delay to let the route container fully render before measuring width
    setTimeout(() => {
      this.initCharts();
      this.loadCandles();
      this.viewReady = true;
    }, 50);
  }
  loadMoreHistory() {
    if (this.isLoadingHistory || !this.candles.length) return;
    this.isLoadingHistory = true;
    const oldest = this.candles[0];
    const extraLimit = 500;
    const apiTf = this.liveData.TF_MAP[this.selectedInterval] || this.selectedInterval;
    // Fetch older candles ending at oldest candle time
    const endTime = oldest.time * 1000;
    this.http.get<any[]>(`${environment.binanceUrl}/api/v3/klines?symbol=${this.selectedBinance}&interval=${apiTf}&limit=${extraLimit}&endTime=${endTime}`)
      .pipe(catchError(() => of([])))
      .subscribe(raw => {
        if (!raw?.length) { this.isLoadingHistory = false; return; }
        const older = raw.map((k:any) => ({
          time: Math.floor(k[0]/1000), open: parseFloat(k[1]),
          high: parseFloat(k[2]), low: parseFloat(k[3]),
          close: parseFloat(k[4]), volume: parseFloat(k[5]),
        })).filter((c:any) => c.time < oldest.time);
        if (older.length) {
          this.candles = [...older, ...this.candles];
          this.rebuildChart();
          this.updateRSIChart();
          this.updateMACDChart();
        }
        this.isLoadingHistory = false;
      });
  }

  /** Chart feed: Binance WebSocket for sub-second candle updates, with the original REST polling kept as the fallback (and as a slow gap-healer while the socket is live). */
  startLiveStream() {
    this.liveSub?.unsubscribe();
    this.wsSub?.unsubscribe();
    this.feedMode = 'POLLING';
    const apiTf = this.liveData.TF_MAP[this.selectedInterval] || this.selectedInterval;
    if (this.stream.supports(apiTf)) {
      this.wsSub = this.stream.klines(this.selectedBinance, apiTf).subscribe({
        next: ev => this.onStreamEvent(ev),
        error: () => { this.feedMode = 'POLLING'; this.cdr.markForCheck(); },
      });
    }
    const refreshMs = this.liveData.tfRefresh(this.selectedInterval);
    this.liveSub = interval(refreshMs).pipe(
      // While the socket is healthy REST only runs every few minutes, to heal any missed frame.
      filter(() => this.feedMode !== 'LIVE' || Date.now() - this.lastRestAt > CryptoTerminalComponent.REST_HEAL_MS),
      switchMap(() => this.liveData.getCryptoKlinesOnce(this.selectedBinance, this.selectedInterval, 500))
    ).subscribe({
      next: candles => {
        if (this.destroyed || !candles.length) return;
        this.lastRestAt = Date.now();
        this.applyCandles(candles);
      }
    });
  }

  private onStreamEvent(ev: StreamEvent) {
    if (this.destroyed) return;
    if (ev.type === 'status') {
      const mode = ev.status === 'live' ? 'LIVE' : 'POLLING';
      if (mode !== this.feedMode) { this.feedMode = mode; this.cdr.markForCheck(); }
      return;
    }
    const c = ev.candle;
    const last = this.candles[this.candles.length - 1];
    if (!last || c.time < last.time) return; // history not loaded yet, or an old frame
    const bar = { time: c.time, open: c.open, high: c.high, low: c.low, close: c.close, volume: c.volume };
    this.candles = c.time === last.time ? [...this.candles.slice(0, -1), bar] : [...this.candles, bar].slice(-500);
    // Cheap: move the forming bar on the chart immediately.
    const rate = this.currency.currency() === 'INR' ? this.currency.usdToInr() : 1;
    this.candleSer?.update({ time: c.time as Time, open: c.open * rate, high: c.high * rate, low: c.low * rate, close: c.close * rate });
    // Expensive (indicator panes + full analysis): on candle close, otherwise at most every few seconds.
    const now = Date.now();
    if (c.closed || now - this.lastFullRefresh > CryptoTerminalComponent.FULL_REFRESH_MS) {
      this.lastFullRefresh = now;
      this.applyCandles(this.candles);
    }
  }

  /** Redraws charts and re-runs the analysis for the given candles; shared by the REST poll and the WebSocket path. */
  private applyCandles(candles: any[]) {
    this.candles = candles;
    this.rebuildChart();
    this.updateRSIChart();
    this.updateMACDChart();
    // Rerun analysis with fresh candles
    const regimeForTA = this.regimeState ? { regime:this.regimeState.regime, label:this.regimeState.label, emoji:this.regimeState.emoji, color:this.regimeState.color, confidence:this.regimeState.confidence, riskMultiplier:this.regimeState.strategy.riskMultiplier, slMultiplier:this.regimeState.strategy.slMultiplier, weightAdjustments:this.regimeState.weightAdjustments, strategy:this.regimeState.strategy, warnings:this.regimeState.warnings } : undefined;
    const smcForTA  = this.smcAnalysis  ? { bias:this.smcAnalysis.bias, biasStrength:this.smcAnalysis.biasStrength, entrySetup:this.smcAnalysis.entrySetup, structureBreaks:this.smcAnalysis.structureBreaks, orderBlocks:this.smcAnalysis.orderBlocks } : undefined;
    const vpForTA   = this.vpAnalysis   ? { priceLocation:this.vpAnalysis.priceLocation, poc:this.vpAnalysis.poc, vah:this.vpAnalysis.vah, val:this.vpAnalysis.val, bias:this.vpAnalysis.bias, nearestHVN:this.vpAnalysis.nearestHVN } : undefined;
    this.tradeCall  = this.ta.analyzeWithMTF(candles, this.selectedSymbol, this.selectedInterval, undefined, undefined, 'CRYPTO', smcForTA, undefined, vpForTA, regimeForTA);
    this.lastUpdated = new Date().toLocaleTimeString('en-IN',{hour12:false,timeZone:'Asia/Kolkata'}) + ' IST';
    this.cdr.markForCheck();

  }

  toggleFullscreen() {
    const el = document.querySelector('.ct-wrap') as HTMLElement;
    if (!this.isFullscreen) {
      el?.requestFullscreen?.().catch(()=>{});
      this.isFullscreen = true;
    } else {
      document.exitFullscreen?.().catch(()=>{});
      this.isFullscreen = false;
    }
  }

  isFav()   { return this.auth.isFavorite(this.selectedSymbol, 'CRYPTO'); }
  toggleFav()    { const f = this.isFav(); this.auth.toggleFavorite(this.selectedSymbol, 'CRYPTO', !f).subscribe(); }

  ngOnDestroy() {
    this.destroyed = true;
    // Disconnect ResizeObservers FIRST to prevent callbacks on disposed charts
    this.resizeObs.forEach(ro => ro.disconnect());
    this.resizeObs = [];
    // Unsubscribe
    this.subs.forEach(s => s.unsubscribe());
    this.klineSub?.unsubscribe();
    this.liveSub?.unsubscribe();
    this.wsSub?.unsubscribe();
    this.countdownSub?.unsubscribe();
    // Null references before removing (prevents any lingering callbacks)
    const c = this.chart; const r = this.rsiChart; const m = this.macdChart;
    this.chart = null; this.rsiChart = null; this.macdChart = null;
    try { c?.remove(); } catch(e) {}
    try { r?.remove(); } catch(e) {}
    try { m?.remove(); } catch(e) {}
  }

  onCoinSearch() { this.showCoinDrop=true; this.searchSubj.next(this.coinSearch); }

  /** A coin logo that fails to load is hidden. Bound with (error): the page's CSP blocks inline onerror="...". */
  hideImage(event: Event) {
    (event.target as HTMLElement).style.display = 'none';
  }

  /** Opens Alerts with this coin and its live price filled in. */
  setPriceAlert() {
    const price = this.currentTickerUSD || this.candles[this.candles.length - 1]?.close || 0;
    this.nav.navigate(['/app/alerts'], { queryParams: { market: 'CRYPTO', symbol: this.selectedSymbol, name: this.selectedName,
      ...(price > 0 ? { price: +(+price).toPrecision(8) } : {}) } });
  }

  /** The coin and timeframe the user had open last time, so the page opens where they left it. */
  private restorePlace() {
    try {
      const p = JSON.parse(localStorage.getItem(LAST_PLACE_KEY) || 'null');
      if (!p || !/^[A-Z0-9]{1,15}$/.test(p.symbol) || !/^[A-Z0-9]{2,24}$/.test(p.binance)) return;
      this.selectedSymbol  = p.symbol;
      this.selectedName    = typeof p.name === 'string' ? p.name.slice(0, 60) : p.symbol;
      this.selectedCoinId  = typeof p.id === 'string' ? p.id.slice(0, 80) : '';
      this.selectedBinance = p.binance;
      if (this.INTERVALS.includes(p.interval)) this.selectedInterval = p.interval;
    } catch {}
  }

  private rememberPlace() {
    try {
      localStorage.setItem(LAST_PLACE_KEY, JSON.stringify({
        symbol: this.selectedSymbol, name: this.selectedName, id: this.selectedCoinId,
        binance: this.selectedBinance, interval: this.selectedInterval }));
    } catch {}
  }

  selectCoin(coin: CoinResult) {
    this.selectedSymbol  = coin.symbol;
    this.selectedName    = coin.name;
    this.selectedCoinId  = coin.id;
    this.selectedBinance = this.COIN_BINANCE_MAP[coin.symbol] || binancePair(coin.symbol);
    this.coinSearch      = coin.name;
    this.showCoinDrop    = false;
    this.loadCandles();
  }

  // Timeframe tooltip
  showTfInfo(tf: string) { this.tfTooltipData = this.TF_INFO[tf]; this.showTfTooltip = true; }
  hideTfInfo() { setTimeout(() => this.showTfTooltip = false, 200); }
  selectTf(tf: string) { this.selectedInterval = tf; this.showTfTooltip = false; this.loadCandles(); }

  toggleIndicator(ind: any) {
    ind.active = !ind.active;
    if (this.candles.length>0) {
      this.rebuildChart();
      if (ind.id==='rsi')  setTimeout(()=>this.initRSIChart(),50);
      if (ind.id==='macd') setTimeout(()=>this.initMACDChart(),50);
    }
  }

  initCharts() { this.initMainChart(); this.initRSIChart(); this.initMACDChart(); }

  initMainChart() {
    if (!this.chartRef?.nativeElement) return;
    if (this.chart) { try { this.chart.remove(); } catch(e) {} this.chart = null; }
    // Force layout reflow before measuring
    const containerWidth = this.chartRef.nativeElement.getBoundingClientRect().width || 
                           this.chartRef.nativeElement.offsetWidth || 
                           window.innerWidth - 40;
    this.chart = createChart(this.chartRef.nativeElement, {
      width: containerWidth, height: 420,
      layout: { background:{type:ColorType.Solid,color:cssColor('tv-bg-1')}, textColor:cssColor('tv-text-2') },
      grid: { vertLines:{color:cssColor('tv-bg-3')}, horzLines:{color:cssColor('tv-bg-3')} },
      crosshair: { vertLine:{color:cssColor('tv-line-2')}, horzLine:{color:cssColor('tv-line-2')} },
      rightPriceScale: { borderColor:cssColor('tv-line') },
      timeScale: {
        borderColor: cssColor('tv-line'), timeVisible: true, secondsVisible: false,
        rightOffset: 5,
        barSpacing: 6,
        fixLeftEdge: true,
        fixRightEdge: false,
        lockVisibleTimeRangeOnResize: true,
      },
      localization: {
        // Convert UTC timestamps to IST (UTC+5:30)
        timeFormatter: (timestamp: number) => {
          const date = new Date((timestamp + 19800) * 1000); // +5:30 = +19800s
          const h = String(Math.floor((date.getUTCHours()) % 24)).padStart(2,'0');
          const m = String(date.getUTCMinutes()).padStart(2,'0');
          const d = date.getUTCDate();
          const mo = ['Jan','Feb','Mar','Apr','May','Jun','Jul','Aug','Sep','Oct','Nov','Dec'][date.getUTCMonth()];
          return `${d} ${mo} ${h}:${m}`;
        }
      },
    });
    this.candleSer  = this.chart.addSeries(CandlestickSeries, { upColor:'#00FF88', downColor:'#FF3B5C', borderUpColor:'#00FF88', borderDownColor:'#FF3B5C', wickUpColor:'#00FF88', wickDownColor:'#FF3B5C' });
    this.ema9S   = this.chart.addSeries(LineSeries, { color:'#FFD700', lineWidth:1, title:'EMA9',   priceLineVisible:false, lastValueVisible:true });
    this.ema20S  = this.chart.addSeries(LineSeries, { color:'#00D4FF', lineWidth:1, title:'EMA20',  priceLineVisible:false, lastValueVisible:true });
    this.ema50S  = this.chart.addSeries(LineSeries, { color:'#FF9900', lineWidth:1, title:'EMA50',  priceLineVisible:false, lastValueVisible:true });
    this.ema200S = this.chart.addSeries(LineSeries, { color:'#7B61FF', lineWidth:2, title:'EMA200', priceLineVisible:false, lastValueVisible:true });
    this.bbUpperS= this.chart.addSeries(LineSeries, { color:'rgba(123,97,255,0.5)', lineWidth:1, lineStyle:2, priceLineVisible:false, lastValueVisible:false });
    this.bbMidS  = this.chart.addSeries(LineSeries, { color:'rgba(123,97,255,0.3)', lineWidth:1, lineStyle:2, priceLineVisible:false, lastValueVisible:false });
    this.bbLowerS= this.chart.addSeries(LineSeries, { color:'rgba(123,97,255,0.5)', lineWidth:1, lineStyle:2, priceLineVisible:false, lastValueVisible:false });
    this.vwapS   = this.chart.addSeries(LineSeries, { color:'#FF3B5C', lineWidth:1, title:'VWAP', lineStyle:1, priceLineVisible:false, lastValueVisible:true });
    const ro1=new ResizeObserver(()=>{if(this.chart)try{this.chart.applyOptions({width:this.chartRef.nativeElement.offsetWidth});}catch(e){}});ro1.observe(this.chartRef.nativeElement);this.resizeObs.push(ro1);

    // Track user zoom/pan — don't auto-scroll when user is exploring
    this.chart.timeScale().subscribeVisibleLogicalRangeChange((range) => {
      if (!range) return;
      this.userHasZoomed = true;
      this.awayFromLive = isAwayFromLive(this.chart);
      // Load more history when user scrolls to left edge
      if (range.from <= 5 && !this.isLoadingHistory && this.candles.length >= 100) {
        this.loadMoreHistory();
      }
    });
  }

  initRSIChart() {
    if (!this.rsiRef?.nativeElement || !this.showRSI) return;
    this.rsiChart?.remove();
    this.rsiChart = createChart(this.rsiRef.nativeElement, {
      width:this.rsiRef.nativeElement.getBoundingClientRect().width || this.rsiRef.nativeElement.offsetWidth || 800, height:100,
      layout:{background:{type:ColorType.Solid,color:cssColor('tv-bg-0')},textColor:cssColor('tv-text-2')},
      grid:{vertLines:{color:cssColor('tv-bg-3')},horzLines:{color:cssColor('tv-bg-3')}},
      rightPriceScale:{borderColor:cssColor('tv-line'),scaleMargins:{top:0.1,bottom:0.1}},
      timeScale:{borderColor:cssColor('tv-line'),timeVisible:false},
      crosshair:{vertLine:{color:cssColor('tv-line-2')},horzLine:{color:cssColor('tv-line-2')}},
    });
    this.rsiSer    = this.rsiChart.addSeries(LineSeries,{color:'#FF9900',lineWidth:2,priceLineVisible:false,lastValueVisible:true,title:'RSI'});
    this.rsiUpper  = this.rsiChart.addSeries(LineSeries,{color:'rgba(255,59,92,0.4)',lineWidth:1,lineStyle:2,priceLineVisible:false,lastValueVisible:false});
    this.rsiLower  = this.rsiChart.addSeries(LineSeries,{color:'rgba(0,255,136,0.4)',lineWidth:1,lineStyle:2,priceLineVisible:false,lastValueVisible:false});
    const ro2=new ResizeObserver(()=>{if(this.rsiChart)try{this.rsiChart.applyOptions({width:this.rsiRef.nativeElement.offsetWidth});}catch(e){}});ro2.observe(this.rsiRef.nativeElement);this.resizeObs.push(ro2);
    if (this.candles.length) this.updateRSIChart();
  }

  initMACDChart() {
    if (!this.macdRef?.nativeElement || !this.showMACD) return;
    this.macdChart?.remove();
    this.macdChart = createChart(this.macdRef.nativeElement, {
      width:this.macdRef.nativeElement.getBoundingClientRect().width || this.macdRef.nativeElement.offsetWidth || 800, height:100,
      layout:{background:{type:ColorType.Solid,color:cssColor('tv-bg-0')},textColor:cssColor('tv-text-2')},
      grid:{vertLines:{color:cssColor('tv-bg-3')},horzLines:{color:cssColor('tv-bg-3')}},
      rightPriceScale:{borderColor:cssColor('tv-line'),scaleMargins:{top:0.1,bottom:0.1}},
      timeScale:{borderColor:cssColor('tv-line'),timeVisible:false},
      crosshair:{vertLine:{color:cssColor('tv-line-2')},horzLine:{color:cssColor('tv-line-2')}},
    });
    this.macdLineSer = this.macdChart.addSeries(LineSeries,{color:'#00D4FF',lineWidth:1,title:'MACD',priceLineVisible:false,lastValueVisible:true});
    this.macdSigSer  = this.macdChart.addSeries(LineSeries,{color:'#FF9900',lineWidth:1,title:'Signal',priceLineVisible:false,lastValueVisible:true});
    this.macdHistSer = this.macdChart.addSeries(HistogramSeries,{color:'#00FF88',priceLineVisible:false,lastValueVisible:false});
    const ro3=new ResizeObserver(()=>{if(this.macdChart)try{this.macdChart.applyOptions({width:this.macdRef.nativeElement.offsetWidth});}catch(e){}});ro3.observe(this.macdRef.nativeElement);this.resizeObs.push(ro3);
    if (this.candles.length) this.updateMACDChart();
  }

  /** Back to the newest candle on the price chart and its RSI/MACD panels, keeping the zoom. */
  goLive() { scrollToLive(this.chart, this.rsiChart, this.macdChart); this.awayFromLive = false; }

  resetZoom() {
    this.userHasZoomed = false;
    fitPrices(this.chart);
    this.chart?.timeScale().fitContent();
  }

  /**
   * Lets the user set the capital this manual position-size calculator sizes against,
   * since this terminal is not scoped to any one broker credential (unlike the
   * Settings → Broker & Auto-Trade screens) and so has no single server-side
   * RiskProfile to bind these numbers to. This panel is a what-if calculator only —
   * it never drives actual order execution, which happens server-side via
   * AutoTradeService/RiskEngineService.java's own enforced limits, independent of this file.
   */
  onAccountSizeChange(value: number) {
    if (!Number.isFinite(value) || value <= 0) return;
    // The input shows the account in the selected currency; the risk engine works in USD.
    this.risk.updateParams({ accountSize: value / this.displayRate() });
    this.recomputeTradeRisk();
    this.cdr.markForCheck();
  }

  /** USD → display-currency multiplier (1 in USD mode). */
  private displayRate(): number {
    return this.currency.currency() === 'INR' ? this.currency.usdToInr() : 1;
  }

  /** Account size as shown in the input, in the selected currency. */
  accountDisplay(): number {
    return Math.round(this.risk.getParams().accountSize * this.displayRate());
  }

  /** Formats a USD money amount (risk, size, reward) in the selected currency.
   *  `usdDigits` decimals apply in USD only; rupee amounts are rounded to whole ₹. */
  money(usd: number, usdDigits = 0): string {
    const inr = this.currency.currency() === 'INR';
    const v = Math.abs(usd) * this.displayRate();
    return inr
      ? '₹' + v.toLocaleString('en-IN', { maximumFractionDigits: 0 })
      : '$' + v.toLocaleString('en-US', { maximumFractionDigits: usdDigits });
  }

  private recomputeTradeRisk() {
    if (this.tradeCall && this.tradeCall.direction !== 'WAIT') {
      const ml = this.ta.getMLMemory(this.selectedSymbol, 'CRYPTO');
      this.tradeRisk = this.risk.calculateRisk(
        this.tradeCall.entry, this.tradeCall.stopLoss,
        this.tradeCall.target1, this.tradeCall.target2, this.tradeCall.target3,
        this.tradeCall.atr, this.tradeCall.confidence,
        ml?.winRate || 50,
        this.regimeState?.strategy.riskMultiplier || 1.0
      );
    } else { this.tradeRisk = null; }
  }

  loadCandles() {
    this.rememberPlace();
    this.userHasZoomed = false;  // reset zoom on new symbol/timeframe
    this.klineSub?.unsubscribe();
    this.liveSub?.unsubscribe();
    this.wsSub?.unsubscribe();
    this.countdownSub?.unsubscribe();
    this.loading=true; this.error='';

    const [higherTF1, higherTF2] = this.cryptoAnalysis.higherTfs(this.selectedInterval);
    const refreshMs = this.liveData.tfRefresh(this.selectedInterval);

    // Start countdown timer
    this.countdownMax = Math.floor(refreshMs / 1000);
    this.countdown    = this.countdownMax;
    this.countdownSub = interval(1000).subscribe(() => {
      this.countdown = Math.max(0, this.countdown - 1);
      if (this.countdown === 0) this.countdown = this.countdownMax;
    });

    const base$ = this.liveData.getCryptoKlinesOnce(this.selectedBinance, this.selectedInterval, 500);
    const htf1$ = this.liveData.getCryptoKlinesOnce(this.selectedBinance, higherTF1, 150);
    const htf2$ = this.liveData.getCryptoKlinesOnce(this.selectedBinance, higherTF2, 100);

    this.klineSub = forkJoin({ base: base$, htf1: htf1$, htf2: htf2$ }).pipe(timeout(CHART_LOAD_TIMEOUT_MS)).subscribe({
      next: ({ base, htf1, htf2 }) => {
        // A failed or blocked request comes back as an empty list, not an error.
        if (!base.length) {
          this.error = this.liveData.binanceLimitedMessage
            ? `Couldn't load ${this.selectedName} right now. ${this.liveData.binanceLimitedMessage}`
            : `Couldn't load ${this.selectedName} (${this.selectedBinance}) from Binance. It may not trade on Binance spot, or the connection failed.`;
          this.loading = false; this.cdr.markForCheck();
          return;
        }
        this.candles = base;
        fitPrices(this.chart, this.rsiChart, this.macdChart);
        this.rebuildChart();
        this.updateRSIChart();
        this.updateMACDChart();
        // Regime + SMC + volume profile + higher timeframes: the same call the crypto scanner makes.
        const a = this.cryptoAnalysis.analyze(this.selectedSymbol, base, this.selectedInterval, htf1, htf2, this.getPriceFormatter());
        this.regimeState = a.regime;
        this.smcAnalysis = a.smc;
        this.vpAnalysis  = a.vp;
        const { smc: smcForTA, vp: vpForTA, regime: regimeForTA } = a.inputs;
        this.tradeCall = a.call;

        this.alertOnSignalChange();
        // Risk Engine
        this.recomputeTradeRisk();
        this.lastUpdated=new Date().toLocaleTimeString('en-IN',{hour12:false,timeZone:'Asia/Kolkata'})+' IST';
        this.loading=false; this.cdr.markForCheck();
        setTimeout(() => {
          if (this.chart && this.chartRef?.nativeElement) {
            const w = this.chartRef.nativeElement.getBoundingClientRect().width;
            if (w > 100) this.chart.applyOptions({ width: w });
          }
        }, 100);
        // Start REST polling (Binance klines) for current-candle updates -- not a WebSocket stream
        this.startLiveStream();
        // Trigger resize to ensure chart fills container after content renders
        setTimeout(() => {
          if (this.chart && this.chartRef?.nativeElement) {
            const w = this.chartRef.nativeElement.getBoundingClientRect().width;
            if (w > 100) this.chart.applyOptions({ width: w });
          }
        }, 100);

        // Fetch Order Flow async (doesn't block chart)
        this.loadingPhase1 = true;
        this.of.analyze(this.selectedSymbol).subscribe(ofResult => {
          this.ofAnalysis = ofResult;
          this.loadingPhase1 = false;
          // Re-run analysis with OF data if significant
          if (ofResult.isLoaded && Math.abs(ofResult.score) >= 15) {
            const ofForTA = { overallBias: ofResult.overallBias, score: ofResult.score, reasons: ofResult.reasons };
            this.tradeCall = this.ta.analyzeWithMTF(base, this.selectedSymbol, this.selectedInterval, htf1.length>=30?htf1:undefined, htf2.length>=30?htf2:undefined, 'CRYPTO', smcForTA, ofForTA, vpForTA, regimeForTA);
          }
          this.cdr.markForCheck();
        });
      },
      error: ()=>{ this.error=`Couldn't load ${this.selectedName} prices from Binance. Check your connection and try again.`; this.loading=false; this.cdr.markForCheck(); }
    });
  }

  private rebuildChart() {
    if (!this.chart||!this.candleSer||!this.candles.length) return;
    const rate=this.currency.currency()==='INR'?this.currency.usdToInr():1;
    const closes=this.candles.map(c=>c.close);
    this.candleSer.setData(this.candles.map(c=>({time:c.time as Time,open:c.open*rate,high:c.high*rate,low:c.low*rate,close:c.close*rate})));
    const setEMA=(s:ISeriesApi<'Line',Time>|null,p:number,vis:boolean)=>{
      if(!s||closes.length<p)return; const k=2/(p+1);
      let v=closes.slice(0,p).reduce((a,b)=>a+b,0)/p; const d:any[]=[];
      for(let i=p;i<closes.length;i++){v=closes[i]*k+v*(1-k);d.push({time:this.candles[i].time as Time,value:v*rate});}
      s.setData(d); s.applyOptions({visible:vis});
    };
    const emaOn=!!this.showEMA;
    setEMA(this.ema9S,9,emaOn);setEMA(this.ema20S,20,emaOn);setEMA(this.ema50S,50,emaOn);setEMA(this.ema200S,200,emaOn);
    const bbOn=!!this.showBB;
    if(this.bbUpperS&&this.bbLowerS&&this.bbMidS){
      const bb=this.ta.bollingerArray(closes); const up:any[]=[],mi:any[]=[],lo:any[]=[];
      bb.upper.forEach((v,i)=>{if(v>0){up.push({time:this.candles[i].time as Time,value:v*rate});mi.push({time:this.candles[i].time as Time,value:bb.mid[i]*rate});lo.push({time:this.candles[i].time as Time,value:bb.lower[i]*rate});}});
      this.bbUpperS.setData(up);this.bbMidS.setData(mi);this.bbLowerS.setData(lo);
      [this.bbUpperS,this.bbMidS,this.bbLowerS].forEach(s=>s?.applyOptions({visible:bbOn}));
    }
    if(this.vwapS){
      let cv=0,v=0; const vd:any[]=this.candles.map(c=>{const tp=(c.high+c.low+c.close)/3;cv+=tp*c.volume;v+=c.volume;return{time:c.time as Time,value:(v>0?cv/v:c.close)*rate};});
      this.vwapS.setData(vd);this.vwapS.applyOptions({visible:!!this.showVWAP});
    }
    this.updatePriceFormatter(rate);
    this.drawTradeLevelsOnChart(); // redraw the levels in the new currency
    // Only auto-fit on initial load, not on live refresh if user has zoomed
    if (!this.userHasZoomed) {
      this.chart.timeScale().fitContent();
    }
  }

  private updateRSIChart() {
    if(!this.rsiChart||!this.rsiSer||!this.candles.length||!this.showRSI)return;
    const closes=this.candles.map(c=>c.close);
    const period=14; const rd:any[]=[],ud:any[]=[],ld:any[]=[];
    for(let i=period;i<closes.length;i++){
      let ag=0,al=0;
      for(let j=i-period+1;j<=i;j++){const d=closes[j]-closes[j-1];if(d>0)ag+=d;else al-=d;}
      const rs=(ag/period)/((al/period)||0.0001);
      const rsi=100-100/(1+rs); const t=this.candles[i].time as Time;
      rd.push({time:t,value:rsi});ud.push({time:t,value:70});ld.push({time:t,value:30});
    }
    this.rsiSer.setData(rd);this.rsiUpper?.setData(ud);this.rsiLower?.setData(ld);
    if (!this.userHasZoomed) this.rsiChart.timeScale().fitContent();
  }

  private updateMACDChart() {
    if(!this.macdChart||!this.macdLineSer||!this.candles.length||!this.showMACD)return;
    const closes=this.candles.map(c=>c.close);
    const emaA=(d:number[],p:number)=>{const k=2/(p+1);const out:number[]=[];let v=d.slice(0,p).reduce((a,b)=>a+b,0)/p;out.push(...new Array(p).fill(null));for(let i=p;i<d.length;i++){v=d[i]*k+v*(1-k);out.push(v);}return out;};
    const e12=emaA(closes,12);const e26=emaA(closes,26);
    const ml=closes.map((_,i)=>(e12[i]!=null&&e26[i]!=null)?e12[i]-e26[i]:null);
    const vml=ml.filter(v=>v!=null) as number[];
    const sig=emaA(vml,9); let si=0;
    const md:any[]=[],sd:any[]=[],hd:any[]=[];
    ml.forEach((v,i)=>{if(v==null)return;const sg=sig[si]||0;si++;const t=this.candles[i].time as Time;md.push({time:t,value:v});sd.push({time:t,value:sg});hd.push({time:t,value:v-sg,color:(v-sg)>=0?'rgba(0,255,136,0.6)':'rgba(255,59,92,0.6)'});});
    this.macdLineSer.setData(md);this.macdSigSer?.setData(sd);this.macdHistSer?.setData(hd);
    if (!this.userHasZoomed) this.macdChart.timeScale().fitContent();
  }

  private updatePriceFormatter(rate:number) {
    this.chart?.applyOptions({localization:{priceFormatter:(p:number)=>{
      if(this.currency.currency()==='INR'){
        if(p>=10000000)return`₹${(p/10000000).toFixed(2)}Cr`;
        if(p>=100000)return`₹${(p/100000).toFixed(2)}L`;
        if(p>=1000)return`₹${p.toLocaleString('en-IN',{maximumFractionDigits:2})}`;
        if(p>=1)return`₹${p.toFixed(4)}`;
        return`₹${p.toFixed(6)}`;
      }
      if(p>=1000)return`$${p.toLocaleString('en-US',{maximumFractionDigits:2})}`;
      if(p>=1)return`$${p.toFixed(4)}`;
      return`$${p.toFixed(6)}`;
    }}});
  }

  formatPrice(usdPrice:number):string{ return this.currency.formatPrice(usdPrice); }

  getPriceFormatter(){return(v:number)=>this.formatPrice(v);}

  // Template helpers (Angular doesn't support regex in templates)
  formatSignal(s: string|undefined|null): string { return s ? s.replace(/_/g, ' ') : ''; }
  range(n: number): number[] { return Array.from({length: Math.min(n||0, 5)}, (_,i) => i); }
}
