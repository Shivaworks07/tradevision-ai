import { Component, Input, Output, EventEmitter, inject, ChangeDetectionStrategy, OnChanges, SimpleChanges } from '@angular/core';
import { CommonModule } from '@angular/common';
import { TradeCall } from '../../services/ta-engine.service';
import { CurrencyService } from '../../services/currency.service';
import { TradeHistoryService } from '../../services/trade-history.service';
import { AuthService } from '../../services/auth.service';
import { TradeOddsService, TradeOdds } from '../../services/trade-odds.service';
import { CalibrationService, Calibration, groupFor, measuredText, rText, losingLately, latelyText } from '../../services/calibration.service';
import { MarketContextService, MarketContext, MarketCheckLine, ContextCandle, marketCheck } from '../../services/market-context.service';
import { Router } from '@angular/router';
import { plainReasons } from '../../shared/plain-reasons';
import { shareCallPicture } from '../../shared/share-card';
import { TestedRateComponent } from '../../shared/tested-rate.component';

@Component({
    selector: 'app-analysis-modal',
    imports: [TestedRateComponent, CommonModule],
    templateUrl: './analysis-modal.component.html',
    changeDetection: ChangeDetectionStrategy.Eager,
    styleUrls: ['./analysis-modal.component.scss']
})
export class AnalysisModalComponent implements OnChanges {
  @Input() result: TradeCall | null = null;
  @Input() visible   = false;
  @Input() symbol    = '';
  @Input() name      = '';
  @Input() market    = 'STOCK';
  @Input() currentPrice = 0;
  /** A line shown above the analysis, e.g. that the market is closed and prices are from the last close. */
  @Input() note = '';
  @Input() priceFormatter: (v: number) => string = (v) => `₹${v}`;
  /** The candles the call was made from, for its odds and market check. Without them the call's last 50 are used. */
  @Input() candles: ContextCandle[] | null = null;
  @Output() close    = new EventEmitter<void>();
  @Output() callSaved = new EventEmitter<void>();

  private tradeHistory = inject(TradeHistoryService);
  private oddsService  = inject(TradeOddsService);
  private marketContext = inject(MarketContextService);
  private calibration = inject(CalibrationService);
  auth                 = inject(AuthService);
  private router       = inject(Router);
  currency             = inject(CurrencyService);

  /** Odds of reaching Target 1 before the stop, worked out when the call or its levels change. */
  odds: TradeOdds | null = null;
  private oddsKey = '';

  /** The market around the call: index or BTC trend, strength, turnover, volume and event days. */
  marketLines: MarketCheckLine[] = [];
  private ctx: MarketContext | null = null;

  /** How calls like this did on past prices, from the server's weekly measurement. */
  measured: { text: string; avg: string; negative: boolean; losing: boolean; lately: string | null } | null = null;
  private cal: Calibration | null = null;

  /** The call explained without jargon. */
  plain: string[] = [];
  /** "Picture saved" / an error, after Share. */
  shareMsg = '';
  sharing = false;

  saved = false;
  saveError: string | null = null;
  saving = false;
  /** Which call was saved: market, symbol, timeframe and direction. */
  private savedKey = '';

  /** Each time the analysis is opened, or it switches to another coin or stock, timeframe or
   *  direction, the call can be saved. Price polls that only move the entry while it is open keep
   *  it "saved", so the same call isn't saved twice by accident. */
  ngOnChanges(ch: SimpleChanges) {
    const reopened = ch['visible'] && ch['visible'].currentValue && !ch['visible'].previousValue;
    this.refreshOdds();
    this.plain = this.result ? plainReasons(this.result, this.priceFormatter) : [];
    if (reopened) this.shareMsg = '';
    if (reopened) {
      this.marketContext.context().subscribe(c => { this.ctx = c; this.refreshMarket(); });
      this.calibration.view().subscribe(v => { this.cal = v?.result ?? null; this.refreshMarket(); });
    }
    this.refreshMarket();
    if (reopened || (this.saved && this.callKey() !== this.savedKey)) {
      this.saved = false;
      if (!this.saving) this.saveError = null;
    }
  }

  /** Price alerts cover NSE stocks and Binance coins. */
  get canAlert(): boolean { return this.market === 'STOCK' || this.market === 'CRYPTO'; }

  /** Opens Alerts with this symbol and its price filled in. */
  setAlert() {
    const r = this.result;
    const price = this.currentPrice || r?.entry || 0;
    const symbol = (this.symbol || r?.symbol || '').replace(/\.NS$/, '').replace(/\/?USDT$/, '');
    this.close.emit();
    this.router.navigate(['/app/alerts'], { queryParams: { market: this.market, symbol, name: this.name || symbol,
      ...(price > 0 ? { price: +price.toPrecision(8) } : {}) } });
  }

  async share() {
    const r = this.result;
    if (!r || this.sharing) return;
    this.sharing = true; this.shareMsg = '';
    const f = this.priceFormatter;
    try {
      const how = await shareCallPicture({
        symbol: (this.symbol || r.symbol || '').replace(/\.NS$/, ''), name: this.name || this.symbol,
        signal: r.signal, direction: r.direction, confidence: r.confidence, timeframe: r.timeframe || '',
        entry: f(r.entry), stopLoss: f(r.stopLoss), target1: f(r.target1), target2: f(r.target2), target3: f(r.target3),
        rr: r.rrRatio || '—', when: new Date(),
      });
      this.shareMsg = how === 'downloaded' ? 'Picture saved to your downloads.' : '';
    } catch {
      this.shareMsg = "Couldn't make the picture on this browser.";
    }
    this.sharing = false;
  }

  /** 10,000 replays take a few milliseconds, so they run only when the levels or candles change. */
  private refreshOdds() {
    const r = this.result;
    if (!r || r.direction === 'WAIT' || !this.visible) { this.odds = null; this.oddsKey = ''; return; }
    const candles = this.candles?.length ? this.candles : TradeOddsService.fromRows(r.rawCandles);
    const last = candles[candles.length - 1];
    const key = [this.symbol, r.timeframe, r.direction, r.entry, r.stopLoss, r.target1, candles.length, last?.close].join('|');
    if (key === this.oddsKey) return;
    this.oddsKey = key;
    this.odds = this.oddsService.compute(candles, r.direction, r.entry, r.stopLoss, r.target1, r.timeframe);
  }

  private refreshMarket() {
    const r = this.result;
    if (!r || r.direction === 'WAIT' || !this.visible) { this.marketLines = []; this.measured = null; return; }
    const g = groupFor(this.cal, this.market, r.timeframe, r.direction, r.confidence);
    const text = g ? measuredText(g) : null;
    this.measured = g && text ? {
      text, avg: rText(g.all.avgRAllAtTarget), negative: g.all.avgRAllAtTarget < 0, losing: losingLately(g), lately: latelyText(g),
    } : null;
    const candles = this.candles?.length ? this.candles
      : (r.rawCandles || []).map(([time, open, high, low, close, volume]) => ({ time, open, high, low, close, volume }));
    this.marketLines = marketCheck(this.ctx, this.market, this.symbol, r.direction, r.timeframe, candles);
  }

  oddsVerdictText(o: TradeOdds): string {
    return o.verdict === 'FAVOURABLE' ? 'Odds favour this trade'
      : o.verdict === 'UNFAVOURABLE' ? 'Odds are against this trade' : 'Odds are about even for this reward to risk';
  }

  private callKey(): string {
    const r = this.result;
    return r ? [this.market, this.symbol, r.timeframe, r.direction].join('|') : '';
  }

  getSignalClass(): string {
    if (!this.result) return '';
    return this.result.direction === 'LONG' ? 'bull' : this.result.direction === 'SHORT' ? 'bear' : 'neutral';
  }

  getConfColor(conf: number): string {
    if (conf >= 80) return 'var(--tv-green)';
    if (conf >= 65) return 'var(--tv-cyan)';
    if (conf >= 50) return 'var(--tv-gold)';
    if (conf >= 35) return 'var(--tv-orange)';
    return 'var(--tv-red)';
  }

  getStars(conf: number): string {
    const stars = Math.round(conf / 20);
    return '★'.repeat(Math.max(1, stars)) + '☆'.repeat(Math.max(0, 5 - stars));
  }

  getScoreRows(sb: any): { label: string; value: number }[] {
    if (!sb) return [];
    return [
      { label: 'Trend',              value: sb.trend },
      { label: 'Momentum',           value: sb.momentum },
      { label: 'Volume',             value: sb.volume },
      { label: 'Candlestick',        value: sb.candlestick },
      { label: 'Support/Resistance', value: sb.supportResistance },
    ];
  }

  getChecks(r: TradeCall): { label: string; pass: boolean }[] {
    return [
      { label: 'RSI Signal',     pass: r.rsi < 40 || r.rsi > 60 },
      { label: 'MACD Direction', pass: (r.direction === 'LONG' && r.macdBull) || (r.direction === 'SHORT' && !r.macdBull) },
      { label: 'EMA Alignment',  pass: !!(r.trendEMA?.includes('TREND')) },
      { label: 'Volume Confirm', pass: r.volumeRatio > 1.2 },
      { label: 'VWAP Direction', pass: (r.direction === 'LONG' && r.vwapSignal === 'ABOVE') || (r.direction === 'SHORT' && r.vwapSignal === 'BELOW') },
      { label: 'ADX Strength',   pass: r.adx > 20 },
    ];
  }

  getPassCount(r: TradeCall): number {
    return this.getChecks(r).filter(c => c.pass).length;
  }

  saveCall() {
  if (!this.result || !this.symbol || this.result.direction === 'WAIT') return;
  this.saving = true;
  this.saveError = null;
  this.tradeHistory.saveCall(this.result as any, this.symbol, this.market).subscribe({
    next: () => { this.saving = false; this.saved = true; this.savedKey = this.callKey(); this.callSaved.emit(); },
    error: (err: Error) => { this.saving = false; this.saveError = err.message || 'Could not save. Please try again.'; }
  });
}
}
