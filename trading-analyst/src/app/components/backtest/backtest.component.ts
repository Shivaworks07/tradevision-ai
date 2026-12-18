import { Component, inject, OnDestroy, ChangeDetectionStrategy } from '@angular/core';

import { FormsModule } from '@angular/forms';
import { BacktestService, BacktestConfig, BacktestResult, BacktestTrade, SweepResult } from '../../services/backtest.service';

@Component({
    selector: 'app-backtest',
    imports: [FormsModule],
    templateUrl: './backtest.component.html',
    changeDetection: ChangeDetectionStrategy.Eager,
    styleUrls: ['./backtest.component.scss']
})
export class BacktestComponent implements OnDestroy {
  bt = inject(BacktestService);

  config: BacktestConfig = {
    symbol:        'BTC',
    market:        'CRYPTO',
    timeframe:     '4h',
    startYear:     2021,
    endYear:       new Date().getFullYear(),
    riskPerTrade:  1.0,
    minConfidence: 65,
    useSMC:        true,
    useVP:         true,
    useRegime:     true,
    regimeFilter:  [],
  };

  // Presets for quick testing
  readonly PRESETS = [
    { label:'BTC 4h',        symbol:'BTC',      tf:'4h', conf:65, regimes:[] },
    { label:'BTC 1h All',    symbol:'BTC',      tf:'1h', conf:70, regimes:[] },
    { label:'ETH 4h',        symbol:'ETH',      tf:'4h', conf:65, regimes:[] },
    { label:'SOL 1h',        symbol:'SOL',      tf:'1h', conf:68, regimes:[] },
    { label:'RELIANCE Daily',symbol:'RELIANCE', tf:'1d', conf:62, regimes:[] },
  ];

  applyPreset(p: any) {
    this.symbolInput          = p.symbol;
    this.config.symbol        = p.symbol;
    this.config.timeframe     = p.tf;
    this.config.minConfidence = p.conf;
    this.config.regimeFilter  = [...p.regimes];
    this.config.market        = p.symbol === 'RELIANCE' ? 'STOCK' : 'CRYPTO';
  }

  result:   BacktestResult | null = null;
  running   = false;
  error     = '';
  activeTab: 'overview' | 'trades' | 'monthly' | 'regime' | 'equity' = 'overview';

  // Suggestions only — user can type anything
  readonly CRYPTO_SUGGEST = [
    'BTC','ETH','SOL','BNB','XRP','ADA','AVAX','DOGE','DOT','LINK',
    'MATIC','NEAR','INJ','ARB','OP','ATOM','UNI','LTC','PEPE','WIF',
    'ONDO','FET','SUI','APT','TAO','TIA','SEI','BONK','FLOKI','TON',
    'SHIB','TRX','XLM','VET','ALGO','HBAR','RNDR','IMX','GRT','AAVE',
  ];
  readonly STOCK_SUGGEST  = [
    // NIFTY 50
    'RELIANCE','TCS','HDFCBANK','INFY','ICICIBANK','HINDUNILVR','SBIN',
    'BHARTIARTL','ITC','KOTAKBANK','LT','AXISBANK','BAJFINANCE','WIPRO',
    'ASIANPAINT','MARUTI','SUNPHARMA','TATAMOTORS','ULTRACEMCO','NTPC',
    'POWERGRID','ONGC','BAJAJFINSV','HCLTECH','TITAN','TECHM','NESTLEIND',
    'TATASTEEL','JSWSTEEL','ADANIPORTS','ADANIENT','COALINDIA','BPCL',
    // Mid cap
    'ZOMATO','NAUKRI','PAYTM','POLICYBAZAAR','DELHIVERY','NYKAA',
    'IRCTC','HDFCLIFE','ICICIPRULI','SBILIFE','PIDILITIND','BERGEPAINT',
    'MUTHOOTFIN','CHOLAFIN','BAJAJ-AUTO','HEROMOTOCO','EICHERMOT',
    // Small cap popular
    'TATAPOWER','SUZLON','YESBANK','BANDHANBNK','RBLBANK','FEDERALBNK',
    'MOTHERSON','BALKRISIND','WHIRLPOOL','RAJESHEXPO','KPRMILL','DIXON',
  ];
  readonly TIMEFRAMES     = ['15m','30m','1h','4h','1d'];
  readonly YEARS          = Array.from({ length: new Date().getFullYear() - 2018 }, (_, i) => 2019 + i);
  readonly REGIMES        = ['STRONG_BULL_TREND','BULL_TREND','BEAR_TREND','STRONG_BEAR_TREND','RANGING','BREAKOUT_IMMINENT','POST_BREAKOUT_BULL','HIGH_VOLATILITY'];

  symbolInput   = 'BTC';
  showSuggest   = false;
  filteredSugg: string[] = [];

  get suggestList() {
    return this.config.market === 'CRYPTO' ? this.CRYPTO_SUGGEST : this.STOCK_SUGGEST;
  }

  onSymbolInput() {
    const q = this.symbolInput.toUpperCase();
    this.config.symbol = q;
    if (q.length >= 1) {
      this.filteredSugg = this.suggestList
        .filter(s => s.startsWith(q) || s.includes(q))
        .slice(0, 8);
      this.showSuggest = this.filteredSugg.length > 0;
    } else {
      this.filteredSugg = this.suggestList.slice(0, 8);
      this.showSuggest  = true;
    }
  }

  selectSymbol(s: string) {
    this.symbolInput = s;
    this.config.symbol = s;
    this.showSuggest = false;
  }

  onSymbolBlur() { setTimeout(() => this.showSuggest = false, 150); }
  onSymbolFocus() {
    this.filteredSugg = this.suggestList.slice(0, 8);
    this.showSuggest  = true;
  }

  private worker?: any;

  onMarketChange() {
    // Reset to first suggestion for the new market
    this.symbolInput = this.config.market === 'CRYPTO' ? 'BTC' : 'RELIANCE';
    this.config.symbol = this.symbolInput;
    if (this.config.market === 'STOCK') this.config.timeframe = '1d';
  }

  toggleRegime(r: string) {
    const idx = this.config.regimeFilter.indexOf(r);
    if (idx >= 0) this.config.regimeFilter.splice(idx, 1);
    else          this.config.regimeFilter.push(r);
  }

  runBacktest() {
    this.running = true;
    this.error   = '';
    this.result  = null;
    this.bt.progress = 0;
    this.bt.progressMessage = 'Starting...';

    this.bt.run({ ...this.config }).subscribe({
      next: r => {
        this.result  = r;
        this.running = false;
        this.activeTab = 'overview';
      },
      error: e => {
        this.error   = e.message || 'Backtest failed. Check symbol and try again.';
        this.running = false;
      }
    });
  }

  // Settings comparison
  readonly SWEEP_COINS  = ['BTC', 'ETH', 'SOL', 'BNB', 'XRP', 'ADA', 'AVAX', 'DOGE'];
  readonly SWEEP_LEVELS = [50, 55, 60, 65, 70, 75, 80];
  readonly sweepHoldOut = 30;
  sweepSymbols = ['BTC', 'ETH', 'SOL'];
  sweepLevels  = [55, 60, 65, 70, 75];
  sweepRunning = false;
  sweepResult: SweepResult | null = null;
  sweepError   = '';

  toggleSweep<T>(list: T[], v: T) {
    const i = list.indexOf(v);
    if (i >= 0) list.splice(i, 1); else list.push(v);
  }

  runSweep() {
    this.sweepRunning = true;
    this.sweepError = '';
    this.sweepResult = null;
    this.bt.progress = 0;
    this.bt.progressMessage = 'Starting...';
    // The comparison uses the live server engine, which trades crypto only.
    this.bt.sweep([...this.sweepSymbols], [...this.sweepLevels], { ...this.config, market: 'CRYPTO' }, this.sweepHoldOut).subscribe({
      next: r => { this.sweepResult = r; this.sweepRunning = false; },
      error: e => { this.sweepError = e.message || 'The comparison failed. Try again.'; this.sweepRunning = false; }
    });
  }

  ngOnDestroy() {}

  resultColor(r: string) {
    if (r === 'HIT_T3') return 'var(--tv-green)';
    if (r === 'HIT_T2') return 'var(--tv-cyan)';
    if (r === 'HIT_T1') return 'rgba(0,212,255,0.6)';
    if (r === 'HIT_SL') return 'var(--tv-red)';
    return 'var(--tv-text-3)';
  }

  pnlColor(v: number) { return v >= 0 ? 'var(--tv-green)' : 'var(--tv-red)'; }

  fmt(s: string): string { return s ? s.replace(/_/g, ' ') : ''; }

  formatTime(ts: number): string {
    return new Date(ts * 1000).toLocaleDateString('en-IN', { day:'2-digit', month:'short', year:'2-digit' });
  }

  // SVG equity curve
  get svgPath(): string {
    if (!this.result?.equityCurve.length) return '';
    const pts = this.result.equityCurve;
    const minE = Math.min(...pts.map(p => p.equity));
    const maxE = Math.max(...pts.map(p => p.equity));
    const range = maxE - minE || 1;
    const w = 800, h = 200;
    return pts.map((p, i) => {
      const x = (i / (pts.length - 1)) * w;
      const y = h - ((p.equity - minE) / range) * (h - 20) - 10;
      return `${i === 0 ? 'M' : 'L'}${x.toFixed(1)},${y.toFixed(1)}`;
    }).join(' ');
  }

  get svgFill(): string {
    if (!this.result?.equityCurve.length) return '';
    const pts = this.result.equityCurve;
    const minE = Math.min(...pts.map(p => p.equity));
    const maxE = Math.max(...pts.map(p => p.equity));
    const range = maxE - minE || 1;
    const w = 800, h = 200;
    const first = `M0,${h}`;
    const line  = pts.map((p, i) => {
      const x = (i / (pts.length-1)) * w;
      const y = h - ((p.equity-minE)/range) * (h-20) - 10;
      return `L${x.toFixed(1)},${y.toFixed(1)}`;
    }).join(' ');
    return `${first} ${line} L${w},${h} Z`;
  }
}
