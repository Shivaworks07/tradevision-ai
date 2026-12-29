import { ChangeDetectionStrategy, Component, OnDestroy, OnInit, computed, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { HttpErrorResponse } from '@angular/common/http';
import { Subscription, interval } from 'rxjs';
import { StockBotService, StockBotStyle, StockBotSummary, StockBotTrade, StockBotView } from '../../services/stock-bot.service';
import { LiveDataService, StockPrice } from '../../services/live-data.service';
import { BrokerService } from '../../services/broker.service';
import { MarketHoursService } from '../../services/market-hours.service';

/**
 * The stock bot: connect Angel One, choose paper or live, set the limits, and follow the
 * bot's trades. The bot itself runs on the server every 5 minutes while NSE is open.
 */
@Component({
  selector: 'app-stock-bot',
  imports: [FormsModule, RouterLink],
  templateUrl: './stock-bot.component.html',
  styleUrls: ['./stock-bot.component.scss'],
  changeDetection: ChangeDetectionStrategy.Eager,
})
export class StockBotComponent implements OnInit, OnDestroy {
  private api = inject(StockBotService);
  private data = inject(LiveDataService);
  private broker = inject(BrokerService);
  private hours = inject(MarketHoursService);
  private refresh?: Subscription;
  private priceTimer?: Subscription;
  private priceRequest?: Subscription;

  /** Latest prices of the shares the bot holds, by symbol. The last good price stays if a request fails. */
  prices = signal<Record<string, StockPrice>>({});
  nseOpen = computed(() => this.hours.nse().open);
  /** Open trades' profit or loss at the latest prices, before charges; null until every one has a price. */
  openPnl = computed(() => this.openPnlOf(this.view()?.trades ?? []));
  /** Each style that has traded, for the results by style and the filter over the list. */
  styles = computed(() => {
    const by = this.view()?.summaryByStyle, trades = this.view()?.trades ?? [];
    return ([['SWING', 'Swing'], ['INTRADAY', 'Intraday'], ['MONTHLY', 'Monthly']] as const).flatMap(([key, name]) => {
      const own = trades.filter(t => this.styleOf(t) === key), sum = by?.[key];
      return own.length && sum ? [{ key, name, sum, count: own.length, openPnl: this.openPnlOf(own) }] : [];
    });
  });
  /** The style whose trades are listed; null lists all. */
  shown = signal<StockBotStyle | null>(null);
  /** Trades still running first, then finished ones; newest first in each group, as the server sends them. */
  trades = computed(() => {
    const done = (t: StockBotTrade) => t.status === 'CLOSED' || t.status === 'FAILED' ? 1 : 0;
    const style = this.styles().some(s => s.key === this.shown()) ? this.shown() : null;
    return (this.view()?.trades ?? []).filter(t => !style || this.styleOf(t) === style).sort((a, b) => done(a) - done(b));
  });
  pricesAt = computed(() => Math.max(0, ...this.held().map(s => this.prices()[s]?.time ?? 0)) || null);

  view = signal<StockBotView | null>(null);
  loading = signal(true);
  busy = signal(false);
  message = signal<{ type: 'ok' | 'error'; text: string } | null>(null);
  testResult = signal<{ accountName?: string; availableCash: number; holdings: number } | null>(null);
  showHelp = false;

  // Connect form. Cleared after every attempt so the PIN and secret don't stay in memory.
  clientCode = '';
  pin = '';
  apiKey = '';
  totpSecret = '';

  // Settings form, copied from the view.
  botEnabled = false;
  mode: 'PAPER' | 'LIVE' = 'PAPER';
  maxPerTradeInr = 5000;
  maxOpenTrades = 3;
  minConfidence = 70;
  dailyLossLimitInr = 2000;
  swingEnabled = true;
  intradayEnabled = false;
  intradayInterval: '5m' | '15m' = '15m';
  intradayMaxPerTradeInr = 5000;
  intradayMaxOpenTrades = 3;
  intradayMinConfidence = 65;
  intradayEntry: 'BREAKOUT' | 'SIGNAL' = 'BREAKOUT';
  intradayBreadthFilter = true;
  intradayVwapFilter = true;
  intradayHourTrendFilter = false;
  monthlyEnabled = false;
  monthlyPerStockInr = 12500;
  watchList: 'STARRED' | 'STARRED_NIFTY100' = 'STARRED';
  niftyTrendFilter = false;
  strengthFilter = false;
  liquidityFilter = false;
  eventDayPause = false;
  skipLosingSetups = false;
  livePin = '';
  liveOtp = '';
  codeSent = signal(false);

  /** Null until the saved choice is known, so the switch never shows a guess. */
  weeklyReport = signal<boolean | null>(null);

  ngOnInit() {
    this.load();
    this.broker.profile().subscribe({
      next: r => this.weeklyReport.set(!!r?.data?.weeklyReportEmail),
      error: () => { /* the switch stays hidden */ },
    });
    // Follow the bot while the page is open; it acts every 5 minutes.
    this.refresh = interval(60_000).subscribe(() => { if (!this.busy()) this.load(false); });
    this.priceTimer = interval(15_000).subscribe(() => { if (this.nseOpen() && !document.hidden) this.loadPrices(); });
  }

  ngOnDestroy() { this.refresh?.unsubscribe(); this.priceTimer?.unsubscribe(); this.priceRequest?.unsubscribe(); }

  /** Symbols of trades whose shares are held now. */
  private held(): string[] {
    return [...new Set((this.view()?.trades ?? []).filter(t => this.isHeld(t)).map(t => t.symbol))];
  }

  isHeld(t: StockBotTrade): boolean { return (t.status === 'OPEN' || t.status === 'CLOSING') && t.entryConfirmed !== false; }

  styleOf(t: StockBotTrade): StockBotStyle { return t.style ?? 'SWING'; }

  private openPnlOf(trades: StockBotTrade[]): number | null {
    const open = trades.filter(t => t.status === 'OPEN' && this.isHeld(t)).map(t => this.livePnl(t));
    return open.length && open.every(p => p !== null) ? open.reduce((a, b) => a! + b!, 0) : null;
  }

  private loadPrices() {
    const held = this.held();
    if (!held.length) return;
    this.priceRequest?.unsubscribe();
    this.priceRequest = this.data.stockPrices(held).subscribe(p => this.prices.update(old => ({ ...old, ...p })));
  }

  load(resetForm = true) {
    this.api.view().subscribe({
      next: v => { this.apply(v, resetForm); this.loading.set(false); },
      error: () => { this.loading.set(false); this.flash('error', 'Could not load the stock bot. Try again.'); },
    });
  }

  private apply(v: StockBotView, resetForm = true) {
    this.view.set(v);
    if (this.held().some(s => !this.prices()[s])) this.loadPrices();
    if (!resetForm) return;
    this.botEnabled = v.botEnabled;
    this.mode = v.live ? 'LIVE' : 'PAPER';
    this.maxPerTradeInr = v.maxPerTradeInr;
    this.maxOpenTrades = v.maxOpenTrades;
    this.minConfidence = v.minConfidence;
    this.dailyLossLimitInr = v.dailyLossLimitInr;
    this.swingEnabled = v.swingEnabled ?? true;
    this.intradayEnabled = !!v.intradayEnabled;
    this.intradayInterval = v.intradayInterval ?? '15m';
    this.intradayMaxPerTradeInr = v.intradayMaxPerTradeInr ?? 5000;
    this.intradayMaxOpenTrades = v.intradayMaxOpenTrades ?? 3;
    this.intradayMinConfidence = v.intradayMinConfidence ?? 65;
    this.intradayEntry = v.intradayEntry ?? 'BREAKOUT';
    this.intradayBreadthFilter = v.intradayBreadthFilter ?? true;
    this.intradayVwapFilter = v.intradayVwapFilter ?? true;
    this.intradayHourTrendFilter = !!v.intradayHourTrendFilter;
    this.monthlyEnabled = !!v.monthlyEnabled;
    this.monthlyPerStockInr = v.monthlyPerStockInr ?? 12500;
    this.watchList = v.watchList ?? 'STARRED';
    this.niftyTrendFilter = !!v.niftyTrendFilter;
    this.strengthFilter = !!v.strengthFilter;
    this.liquidityFilter = !!v.liquidityFilter;
    this.eventDayPause = !!v.eventDayPause;
    this.skipLosingSetups = !!v.skipLosingSetups;
    this.livePin = '';
    this.liveOtp = '';
    this.codeSent.set(false);
  }

  get switchingToLive(): boolean { return this.mode === 'LIVE' && !this.view()?.live; }

  connect() {
    if (!this.clientCode.trim() || !this.pin.trim() || !this.apiKey.trim() || !this.totpSecret.trim()) {
      this.flash('error', 'Fill in all four details.');
      return;
    }
    this.busy.set(true);
    this.api.connect({ clientCode: this.clientCode, apiKey: this.apiKey, pin: this.pin, totpSecret: this.totpSecret }).subscribe({
      next: r => { this.done(r.message); this.apply(r.data); this.clearSecrets(); },
      error: e => { this.fail(e); this.pin = ''; },
    });
  }

  private clearSecrets() { this.pin = ''; this.apiKey = ''; this.totpSecret = ''; }

  test() {
    this.busy.set(true);
    this.testResult.set(null);
    this.api.test().subscribe({
      next: r => { this.testResult.set(r.data); this.done(r.message); this.load(false); },
      error: e => this.fail(e),
    });
  }

  save() {
    if (this.switchingToLive && !this.livePin.trim()) {
      this.flash('error', 'Enter your Angel One PIN to turn on live trading.');
      return;
    }
    if (this.switchingToLive && !this.liveOtp.trim()) {
      this.flash('error', this.codeSent() ? 'Enter the code we sent to your email.' : 'Press Send code, then enter the code from your email.');
      return;
    }
    this.busy.set(true);
    this.api.saveSettings({
      botEnabled: this.botEnabled,
      live: this.mode === 'LIVE',
      maxPerTradeInr: Number(this.maxPerTradeInr),
      maxOpenTrades: Number(this.maxOpenTrades),
      minConfidence: Number(this.minConfidence),
      dailyLossLimitInr: Number(this.dailyLossLimitInr),
      swingEnabled: this.swingEnabled,
      intradayEnabled: this.intradayEnabled,
      intradayInterval: this.intradayInterval,
      intradayMaxPerTradeInr: Number(this.intradayMaxPerTradeInr),
      intradayMaxOpenTrades: Number(this.intradayMaxOpenTrades),
      intradayMinConfidence: Number(this.intradayMinConfidence),
      intradayEntry: this.intradayEntry,
      intradayBreadthFilter: this.intradayBreadthFilter,
      intradayVwapFilter: this.intradayVwapFilter,
      intradayHourTrendFilter: this.intradayHourTrendFilter,
      monthlyEnabled: this.monthlyEnabled,
      monthlyPerStockInr: Number(this.monthlyPerStockInr),
      watchList: this.watchList,
      niftyTrendFilter: this.niftyTrendFilter,
      strengthFilter: this.strengthFilter,
      liquidityFilter: this.liquidityFilter,
      eventDayPause: this.eventDayPause,
      skipLosingSetups: this.skipLosingSetups,
      pin: this.switchingToLive ? this.livePin : undefined,
      otp: this.switchingToLive ? this.liveOtp.trim() : undefined,
    }).subscribe({
      next: r => { this.done(r.message); this.apply(r.data); },
      error: e => { this.fail(e); this.livePin = ''; this.liveOtp = ''; },
    });
  }

  /** Emails the one-time code needed to switch to live trading. */
  sendLiveCode() {
    this.busy.set(true);
    this.api.requestLiveOtp().subscribe({
      next: r => { this.codeSent.set(true); this.done(r.message); },
      error: e => this.fail(e),
    });
  }

  disconnect() {
    if (!confirm('Remove the saved Angel One details? The bot goes back to paper mode and turns off.')) return;
    this.busy.set(true);
    this.api.disconnect().subscribe({
      next: r => { this.done(r.message); this.apply(r.data); this.testResult.set(null); },
      error: e => this.fail(e),
    });
  }

  saveWeeklyReport(enabled: boolean) {
    this.weeklyReport.set(enabled);
    this.broker.saveWeeklyReport(enabled).subscribe({
      next: r => {
        if (!r.success) this.weeklyReport.set(!enabled);
        this.flash(r.success ? 'ok' : 'error', r.message);
      },
      error: e => { this.weeklyReport.set(!enabled); this.fail(e); },
    });
  }

  sellNow(t: StockBotTrade) {
    const what = t.live ? `Sell ${t.quantity} ${t.symbol} on Angel One? The bot sends a limit order 1% under Angel One's current price, so it fills like a market order; anything unfilled after 3 minutes is cancelled.` : `Close the paper trade in ${t.symbol} at the latest price?`;
    if (!confirm(what)) return;
    this.busy.set(true);
    this.api.close(t.id).subscribe({
      next: r => { this.done(r.message); this.apply(r.data, false); },
      error: e => this.fail(e),
    });
  }

  markChecked(t: StockBotTrade) {
    if (!confirm(`Have you checked ${t.symbol} in the Angel One app (orders, holdings and the stop-loss GTT)? The bot will start following this trade up again.`)) return;
    this.busy.set(true);
    this.api.markChecked(t.id).subscribe({
      next: r => { this.done(r.message); this.apply(r.data, false); },
      error: e => this.fail(e),
    });
  }

  private done(text: string) { this.busy.set(false); this.flash('ok', text); }

  private fail(e: HttpErrorResponse) {
    this.busy.set(false);
    this.flash('error', e?.error?.message || 'Something went wrong. Try again.');
  }

  private flash(type: 'ok' | 'error', text: string) {
    this.message.set({ type, text });
  }

  // ── Display helpers ──────────────────────────────────────

  inr(v: number | null | undefined): string {
    if (v === null || v === undefined || !isFinite(v)) return '—';
    return '₹' + v.toLocaleString('en-IN', { maximumFractionDigits: 2 });
  }

  signedInr(v: number | null | undefined): string {
    if (v === null || v === undefined || !isFinite(v)) return '—';
    return (v > 0 ? '+' : v < 0 ? '−' : '') + this.inr(Math.abs(v));
  }

  when(iso?: string | number): string {
    if (!iso) return '—';
    const d = new Date(iso);
    if (isNaN(d.getTime())) return '—';
    return d.toLocaleString('en-IN', { timeZone: 'Asia/Kolkata', day: 'numeric', month: 'short', hour: 'numeric', minute: '2-digit' });
  }

  /** "23 Dec" from an IST date such as 2026-12-23. */
  day(date?: string): string {
    return date ? new Date(date + 'T00:00:00+05:30').toLocaleDateString('en-IN', { timeZone: 'Asia/Kolkata', day: 'numeric', month: 'short' }) : '';
  }

  /** When a day's reason was given: "9:45 am", or "9:45 am to 11:00 am, 6 runs" with its newest wording shown. */
  times(c: { firstAt: string; lastAt: string; runs: number }): string {
    const at = (iso: string) => new Date(iso).toLocaleTimeString('en-IN', { timeZone: 'Asia/Kolkata', hour: 'numeric', minute: '2-digit' });
    return c.runs > 1 ? `${at(c.firstAt)} to ${at(c.lastAt)}, ${c.runs} runs` : at(c.firstAt);
  }

  /** All the shares the trade was for: `quantity` is only what is still held, so sold ones are added back. */
  shares(t: StockBotTrade): number { return t.quantity + (t.soldQuantity || 0); }

  livePrice(t: StockBotTrade): StockPrice | null {
    return this.isHeld(t) ? this.prices()[t.symbol] ?? null : null;
  }

  /** An open trade's profit or loss at the latest price, before charges, counting any part already sold. */
  livePnl(t: StockBotTrade): number | null {
    const p = t.status === 'OPEN' ? this.livePrice(t) : null;
    return p ? (t.soldValue || 0) + p.price * t.quantity - t.entryPrice * this.shares(t) : null;
  }

  livePnlPct(t: StockBotTrade): number {
    return (this.livePnl(t) ?? 0) / (t.entryPrice * this.shares(t)) * 100;
  }

  /** How far the latest price is from the stop or target: "3.6% away", or "reached". Empty without a price. */
  distance(t: StockBotTrade, level: 'stop' | 'target'): string {
    const p = this.livePrice(t)?.price;
    if (!p || t.style === 'MONTHLY') return '';
    const gap = (level === 'stop' ? p - t.stopLoss : t.target - p) / p * 100;
    return gap > 0 ? `${gap.toFixed(1)}% away` : 'reached';
  }

  signedPct(v: number): string {
    return (v > 0 ? '+' : v < 0 ? '−' : '') + Math.abs(v).toFixed(2) + '%';
  }

  /** A closed trade's P&L after its estimated charges; null while open or when the server sent no charges. */
  netPnl(t: StockBotTrade): number | null {
    const c = this.view()?.tradeCharges?.[t.id];
    return t.status === 'CLOSED' && c !== undefined ? (t.pnl || 0) - c : null;
  }

  /** "BUY 72%", or what the breakout was, for a trade's second line. */
  callLabel(t: StockBotTrade): string {
    return t.setup === 'BREAKOUT' || t.style === 'MONTHLY' ? t.signal : `${t.signal} ${t.confidence}%`;
  }

  /** The style's result after charges, falling back to before charges from an older server. */
  net(s: StockBotSummary): number { return s.netPnl ?? s.pnl; }

  /** Where monthly picks stand, in one line. */
  monthlyStatus(v: StockBotView): string {
    if (!v.monthlyPickedOn || !v.monthlyNextPickIn) {
      return v.botEnabled ? 'The next picks are made and bought from 9:30 AM on the next trading day.' : 'Turn the bot on to start picking.';
    }
    const waiting = v.monthlyToBuy?.length ? ` Still trying to buy today: ${v.monthlyToBuy.join(', ')}.` : '';
    return `Picked from the close on ${this.day(v.monthlyPickedOn)}. Picks again in ${v.monthlyNextPickIn} trading ${v.monthlyNextPickIn === 1 ? 'day' : 'days'}.${waiting}`;
  }

  /** "Intraday 15m", "Monthly" or "Swing", for a trade's tag. */
  styleLabel(t: StockBotTrade): string {
    if (t.style === 'MONTHLY') return 'Monthly';
    return t.style === 'INTRADAY' ? 'Intraday' + (t.interval ? ' ' + t.interval : '') : 'Swing';
  }

  /** "2:45 PM" from "14:45". */
  clock(hhmm?: string): string {
    if (!hhmm) return '';
    const [h, m] = hhmm.split(':').map(Number);
    if (!isFinite(h) || !isFinite(m)) return hhmm;
    return `${h % 12 || 12}:${String(m).padStart(2, '0')} ${h < 12 ? 'AM' : 'PM'}`;
  }

  statusLabel(t: StockBotTrade): string {
    if (t.needsReview && t.status !== 'CLOSED' && t.status !== 'FAILED') return 'Check needed';
    if (t.status === 'PENDING') return 'Buying';
    if (t.status === 'CLOSING') return 'Selling';
    if (t.status === 'OPEN' && t.leaving) return 'Selling next';
    if (t.status === 'OPEN') return t.live && !t.entryConfirmed ? 'Buying' : 'Open';
    if (t.status === 'FAILED') return 'Failed';
    return ({ TARGET: 'Target hit', STOP: 'Stop-loss', SIGNAL: 'Call turned', MANUAL: 'Sold by you', BROKER_STOP: 'Stop at Angel One', SQUARE_OFF: 'Sold before close', REPICK: 'Dropped by the model' } as Record<string, string>)[t.exitReason || ''] || 'Closed';
  }
}
