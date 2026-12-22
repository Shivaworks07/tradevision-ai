import { ChangeDetectionStrategy, Component, OnDestroy, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { HttpErrorResponse } from '@angular/common/http';
import { Subscription, interval } from 'rxjs';
import { StockBotService, StockBotSummary, StockBotTrade, StockBotView } from '../../services/stock-bot.service';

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
  private refresh?: Subscription;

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
  watchList: 'STARRED' | 'STARRED_NIFTY100' = 'STARRED';
  niftyTrendFilter = false;
  strengthFilter = false;
  liquidityFilter = false;
  eventDayPause = false;
  skipLosingSetups = false;
  livePin = '';
  liveOtp = '';
  codeSent = signal(false);

  ngOnInit() {
    this.load();
    // Follow the bot while the page is open; it acts every 5 minutes.
    this.refresh = interval(60_000).subscribe(() => { if (!this.busy()) this.load(false); });
  }

  ngOnDestroy() { this.refresh?.unsubscribe(); }

  load(resetForm = true) {
    this.api.view().subscribe({
      next: v => { this.apply(v, resetForm); this.loading.set(false); },
      error: () => { this.loading.set(false); this.flash('error', 'Could not load the stock bot. Try again.'); },
    });
  }

  private apply(v: StockBotView, resetForm = true) {
    this.view.set(v);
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

  when(iso?: string): string {
    if (!iso) return '—';
    const d = new Date(iso);
    if (isNaN(d.getTime())) return '—';
    return d.toLocaleString('en-IN', { timeZone: 'Asia/Kolkata', day: 'numeric', month: 'short', hour: 'numeric', minute: '2-digit' });
  }

  /** A closed trade's P&L after its estimated charges; null while open or when the server sent no charges. */
  netPnl(t: StockBotTrade): number | null {
    const c = this.view()?.tradeCharges?.[t.id];
    return t.status === 'CLOSED' && c !== undefined ? (t.pnl || 0) - c : null;
  }

  /** "BUY 72%", or what the breakout was, for a trade's second line. */
  callLabel(t: StockBotTrade): string {
    return t.setup === 'BREAKOUT' ? t.signal : `${t.signal} ${t.confidence}%`;
  }

  /** The style's result after charges, falling back to before charges from an older server. */
  net(s: StockBotSummary): number { return s.netPnl ?? s.pnl; }

  /** "Intraday 15m" or "Swing", for a trade's tag. */
  styleLabel(t: StockBotTrade): string {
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
    if (t.status === 'OPEN') return t.live && !t.entryConfirmed ? 'Buying' : 'Open';
    if (t.status === 'FAILED') return 'Failed';
    return ({ TARGET: 'Target hit', STOP: 'Stop-loss', SIGNAL: 'Call turned', MANUAL: 'Sold by you', BROKER_STOP: 'Stop at Angel One', SQUARE_OFF: 'Sold before close' } as Record<string, string>)[t.exitReason || ''] || 'Closed';
  }
}
