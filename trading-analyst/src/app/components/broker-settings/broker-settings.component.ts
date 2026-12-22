import { Component, computed, inject, OnInit, signal, ChangeDetectionStrategy } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { Router, RouterLink } from '@angular/router';
import { Observable } from 'rxjs';
import { BrokerService, BrokerCredentialResponse, AssetBalance, RiskProfile, ExecutedOrder, BotDecision, ScanActivity, ScanCoinCall } from '../../services/broker.service';
import { serverTime } from '../../shared/format';

/**
 * Stage 1+2+3 UI in one place: connect a broker key (testnet-validated), see balances,
 * fire a manual test order, configure auto-trade risk caps, and the kill switch / live-mode
 * controls. Nothing here bypasses the backend's safety checks — every button just calls the
 * matching /api/broker/** endpoint and shows whatever it says back, including rejections.
 */
import { PagerComponent } from '../../shared/pager.component';

@Component({
    selector: 'app-broker-settings',
    imports: [CommonModule, FormsModule, RouterLink, PagerComponent],
    templateUrl: './broker-settings.component.html',
    changeDetection: ChangeDetectionStrategy.Eager,
    styleUrls: ['./broker-settings.component.scss']
})
export class BrokerSettingsComponent implements OnInit {
  broker = inject(BrokerService);
  private router = inject(Router);

  credentials = signal<BrokerCredentialResponse[]>([]);
  selected = signal<BrokerCredentialResponse | null>(null);
  balances = signal<AssetBalance[]>([]);
  riskProfile = signal<RiskProfile | null>(null);
  orders = signal<ExecutedOrder[]>([]);

  loading = signal(false);
  message = signal<{ type: 'ok' | 'error'; text: string } | null>(null);

  // Credentials and balances are paged here (their endpoints return everything); order history
  // is paged by the server. Both keep the lists a fixed height, keeping
  // the manual-order/auto-trade sections below reachable without a long scroll.
  readonly credPageSize = 5;
  readonly balPageSize = 6;
  credPage = signal(0);
  ordPage = signal(0);
  ordTotal = signal(0);
  balPage = signal(0);

  credTotalPages = computed(() => Math.max(1, Math.ceil(this.credentials().length / this.credPageSize)));
  pagedCredentials = computed(() => {
    const start = this.credPage() * this.credPageSize;
    return this.credentials().slice(start, start + this.credPageSize);
  });

  // Testnet accounts often carry dozens of near-zero asset balances; paging this list keeps
  // it a fixed, short height so the manual-order/auto-trade sections right below it stay
  // reachable without a long scroll.
  balTotalPages = computed(() => Math.max(1, Math.ceil(this.balances().length / this.balPageSize)));
  pagedBalances = computed(() => {
    const start = this.balPage() * this.balPageSize;
    return this.balances().slice(start, start + this.balPageSize);
  });

  credPrevPage() { this.credPage.set(Math.max(0, this.credPage() - 1)); }
  credNextPage() { this.credPage.set(Math.min(this.credTotalPages() - 1, this.credPage() + 1)); }
  balPrevPage() { this.balPage.set(Math.max(0, this.balPage() - 1)); }
  balNextPage() { this.balPage.set(Math.min(this.balTotalPages() - 1, this.balPage() + 1)); }

  // Connect form
  connectApiKey = '';
  connectApiSecret = '';
  // PAPER mode uses a real (testnet) API key for the same one-time permission check TESTNET
  // does (see BrokerCredentialService.doConnect's PAPER-routing on the backend) but never
  // sends an authenticated order afterward, so it reuses this same form and fields.
  connectMode: 'TESTNET' | 'PAPER' = 'TESTNET';

  // LIVE connect form — deliberately separate fields from the TESTNET connect form above:
  // a LIVE credential needs the actual Binance mainnet API key/secret, never the testnet
  // ones, since Binance treats them as genuinely different keys.
  liveConnectApiKey = '';
  liveConnectApiSecret = '';

  // Manual test order form
  testSymbol = 'BTCUSDT';
  testSide: 'BUY' | 'SELL' = 'BUY';
  testQuantity: number | null = null;
  // Optional, BUY-only — left null on a SELL or when not wanted.
  testTakeProfitPrice: number | null = null;
  testStopLossTriggerPrice: number | null = null;

  // Risk profile form
  autoTradeEnabled = false;
  enabledSymbolsCsv = 'BTCUSDT,ETHUSDT';
  minConfidence = 75;
  maxPositionQuoteAmount = 50;
  maxConcurrentTrades = 1;
  dailyLossLimitQuote = 25;
  riskPerTradePercent = 1.0;
  // Required (non-zero) before a credential can be authorized for autonomous LIVE trading
  // (see the backend's authorizeLiveAutoTrade), so they're editable here with sane defaults
  // rather than left at the backend model's disabled defaults with no way to change them.
  maxTotalExposureQuote = 100;
  maxDrawdownPercent = 10;
  maxOrdersPerHour = 20;
  maxConsecutiveAutoTradeLosses = 3;
  // Round-tripped with the backend: loaded from the profile in loadRiskProfile below,
  // editable here, and sent back on every save, so a save never resets them to the
  // backend's bare defaults.
  maxSymbolExposureQuote = 0; // 0 = disabled, matching the backend model's own default
  maxPriceDeviationPercent = 1.5;
  circuitBreakerThreshold = 3;
  trailingStopEnabled = false;
  btcTrendFilter = false;
  eventDayPause = false;
  skipLosingSetups = false;
  // No dedicated editor UI for group membership yet, but these are loaded here and sent
  // back unmodified on save, so a save from this form never wipes out correlation
  // groups/caps configured through some other path (a future editor, or the API directly).
  correlationGroups: Record<string, string[]> = {};
  correlationGroupCaps: Record<string, number> = {};

  // Live mode
  liveConfirmToken = '';
  awaitingLiveConfirm = false;

  // Key change form
  rotateApiKeyValue = '';
  rotateApiSecret = '';
  // Live canary
  canarySymbol = 'BTCUSDT';
  canary = signal<{ symbol: string; status: string; failureReason?: string } | null>(null);
  // Alert webhook
  alertWebhookUrl = '';
  dailySummaryEmail = false;
  weeklyReportEmail = false;

  ngOnInit() {
    this.refreshList();
    this.broker.profile().subscribe({
      next: (r: any) => {
        this.alertWebhookUrl = r?.data?.alertWebhookUrl || '';
        this.dailySummaryEmail = !!r?.data?.dailySummaryEmail;
        this.weeklyReportEmail = !!r?.data?.weeklyReportEmail;
      },
      error: () => { /* the field stays empty; saving still works */ }
    });
  }

  private show(type: 'ok' | 'error', text: string) {
    this.message.set({ type, text });
    setTimeout(() => this.message.set(null), 6000);
  }

  refreshList() {
    this.broker.list().subscribe({
      next: (r: any) => {
        this.credentials.set(r.data || []);
        this.credPage.set(0);
        if (!this.selected() && r.data?.length) this.select(r.data[0]);
      },
      error: () => this.show('error', 'Could not load broker credentials.')
    });
  }

  connect() {
    if (!this.connectApiKey || !this.connectApiSecret) {
      this.show('error', 'Enter both API key and secret.');
      return;
    }
    this.loading.set(true);
    this.broker.connect('BINANCE', this.connectApiKey, this.connectApiSecret, this.connectMode).subscribe({
      next: (r: any) => {
        this.loading.set(false);
        this.connectApiKey = ''; this.connectApiSecret = '';
        this.show('ok', r.message || 'Connected.');
        this.refreshList();
      },
      error: (e) => { this.loading.set(false); this.show('error', e?.error?.message || 'Connect failed.'); }
    });
  }

  select(c: BrokerCredentialResponse) {
    this.selected.set(c);
    this.loadBalance(c.id);
    this.loadRiskProfile(c.id);
    this.loadHistory();
    this.rotateApiKeyValue = ''; this.rotateApiSecret = '';
    this.canary.set(null);
    if (c.mode === 'LIVE') this.loadCanary(c.id);
    this.loadDecisions(c.id);
  }

  /** The bot's recent decisions on the selected connection; null until loaded, or when they can't be. */
  decisions = signal<BotDecision[] | null>(null);
  decisionsError = signal(false);

  loadDecisions(credentialId: string) {
    this.decisionsError.set(false);
    this.decisions.set(null);
    this.broker.decisions(credentialId).subscribe({
      next: r => { if (this.selected()?.id === credentialId) this.decisions.set(r.data || []); },
      error: () => { this.decisions.set(null); this.decisionsError.set(true); }
    });
    this.loadScanActivity(credentialId);
  }

  /** What the scanner last did on the selected connection; null until loaded, or when it can't be. */
  scan = signal<ScanActivity | null>(null);

  loadScanActivity(credentialId: string) {
    this.scan.set(null);
    this.broker.scanActivity(credentialId).subscribe({
      next: r => { if (this.selected()?.id === credentialId) this.scan.set(r.data ?? null); },
      error: () => this.scan.set(null)
    });
  }

  /** "just now", "3 min ago", "2 h ago". */
  ago(at: string | null): string {
    const t = serverTime(at);
    if (!t) return '';
    const min = Math.max(0, Math.round((Date.now() - t) / 60_000));
    if (min < 1) return 'just now';
    if (min < 60) return `${min} min ago`;
    const h = Math.round(min / 60);
    return h < 48 ? `${h} h ago` : `${Math.round(h / 24)} days ago`;
  }

  /** "18:00" in India time: when the candle the call was worked out on opened. */
  clock(at: string | null): string {
    const t = serverTime(at);
    return t ? new Date(t).toLocaleTimeString('en-IN', { timeZone: 'Asia/Kolkata', hour: '2-digit', minute: '2-digit', hour12: false }) : '';
  }

  /** The call on one coin, put the way a user reads it. */
  callText(c: ScanCoinCall, minConfidence: number | null): string {
    if (c.note) return c.note;
    const pct = c.confidence != null ? `${Math.round(c.confidence)}%` : '';
    const dir = (c.direction || '').toUpperCase();
    if (dir === 'LONG') {
      if (minConfidence != null && c.confidence != null && c.confidence < minConfidence) {
        return `Buy call at ${pct}, under your ${Math.round(minConfidence)}% minimum.`;
      }
      return `Buy call at ${pct}: strong enough, so it goes on to the bot's safety checks (see below).`;
    }
    if (dir === 'SHORT') return `Sell call at ${pct}: the bot only buys, so it waits.`;
    return 'No clear direction: the bot waits.';
  }

  /** Strength of a call for the colour: buy-ready, buy-weak, other. */
  callLevel(c: ScanCoinCall, minConfidence: number | null): string {
    // A note with a candle time is "already checked, waiting for the next candle": not a problem.
    if (c.note) return c.candleAt ? 'other' : 'note';
    if ((c.direction || '').toUpperCase() !== 'LONG') return 'other';
    return minConfidence != null && c.confidence != null && c.confidence < minConfidence ? 'weak' : 'ready';
  }

  /** "21 Dec, 10:05 am" in India time; the server sends its times in UTC without a zone. */
  decisionTime(at: string): string {
    const t = serverTime(at);
    return t ? new Date(t).toLocaleString('en-IN', { timeZone: 'Asia/Kolkata', day: 'numeric', month: 'short', hour: 'numeric', minute: '2-digit' }) : '';
  }

  removeCredential(c: BrokerCredentialResponse) {
    this.broker.remove(c.id).subscribe({
      next: () => { this.show('ok', 'Removed.'); this.selected.set(null); this.refreshList(); },
      error: (e) => this.show('error', e?.error?.message || 'Could not remove.')
    });
  }

  loadBalance(credentialId: string) {
    this.broker.balance(credentialId).subscribe({
      next: (r: any) => { this.balances.set(r.data || []); this.balPage.set(0); },
      error: (e) => this.show('error', e?.error?.message || 'Could not load balance.')
    });
  }

  loadRiskProfile(credentialId: string) {
    this.broker.getRiskProfile(credentialId).subscribe({
      next: (r: any) => {
        const p: RiskProfile = r.data;
        this.riskProfile.set(p);
        this.autoTradeEnabled = p.autoTradeEnabled;
        this.enabledSymbolsCsv = (p.enabledSymbols || []).join(',');
        this.minConfidence = p.minConfidence;
        this.maxPositionQuoteAmount = p.maxPositionQuoteAmount;
        this.maxConcurrentTrades = p.maxConcurrentTrades;
        this.dailyLossLimitQuote = p.dailyLossLimitQuote;
        this.riskPerTradePercent = p.riskPerTradePercent;
        // Only overwrite the form's default when the backend has a real value on file —
        // a profile with these at 0/undefined falls back to this form's own sane defaults,
        // which reads better than showing "0" as if it were a deliberately saved value.
        if (p.maxTotalExposureQuote) this.maxTotalExposureQuote = p.maxTotalExposureQuote;
        if (p.maxDrawdownPercent) this.maxDrawdownPercent = p.maxDrawdownPercent;
        if (p.maxOrdersPerHour) this.maxOrdersPerHour = p.maxOrdersPerHour;
        if (p.maxConsecutiveAutoTradeLosses) this.maxConsecutiveAutoTradeLosses = p.maxConsecutiveAutoTradeLosses;
        // Must be loaded here too, or saveRiskProfile() below would echo back this form's
        // stale/default in-memory values instead of the backend's actual current ones on
        // every save that doesn't itself change them.
        if (p.maxSymbolExposureQuote) this.maxSymbolExposureQuote = p.maxSymbolExposureQuote;
        if (p.maxPriceDeviationPercent) this.maxPriceDeviationPercent = p.maxPriceDeviationPercent;
        this.trailingStopEnabled = !!p.trailingStopEnabled;
        this.btcTrendFilter = !!p.btcTrendFilter;
        this.eventDayPause = !!p.eventDayPause;
        this.skipLosingSetups = !!p.skipLosingSetups;
        if (p.circuitBreakerThreshold) this.circuitBreakerThreshold = p.circuitBreakerThreshold;
        this.correlationGroups = p.correlationGroups || {};
        this.correlationGroupCaps = p.correlationGroupCaps || {};
      },
      error: () => this.riskProfile.set(null) // no profile configured yet — defaults in the form stand
    });
  }

  /** An order's state in plain words. */
  orderStatusText(o: ExecutedOrder): string {
    switch (o.status) {
      case 'ACKNOWLEDGED': return o.orderRole === 'OCO_EXIT' ? 'Waiting for target or stop' : 'Waiting to fill';
      case 'PARTIALLY_FILLED': return 'Partly filled';
      case 'FILLED': return 'Filled';
      case 'CREATED': case 'RISK_ACCEPTED': case 'SUBMITTING': return 'Sending';
      case 'RISK_REJECTED': return 'Blocked by your limits';
      case 'SUBMISSION_FAILED': return 'Not sent';
      case 'UNKNOWN': case 'RECONCILIATION_REQUIRED': return 'Checking with Binance';
      case 'CANCEL_PENDING': return 'Cancelling';
      case 'CANCELLED': return 'Cancelled';
      case 'EXPIRED': return 'Expired';
      case 'REJECTED': return 'Rejected by Binance';
      default: return o.status;
    }
  }

  orderFailed(o: ExecutedOrder): boolean {
    return ['REJECTED', 'RISK_REJECTED', 'SUBMISSION_FAILED'].includes(o.status);
  }

  /** What placed the order. Exit orders are saved as MANUAL although the bot places them, so their role comes first. */
  orderSourceText(o: ExecutedOrder): string {
    if (o.orderRole === 'OCO_EXIT') return 'Target and stop';
    if (o.orderRole === 'FLATTEN') return 'Position closed';
    return o.triggerSource === 'MANUAL' ? 'Placed by you' : 'Bot signal';
  }

  loadHistory(page = 0) {
    this.broker.history(page).subscribe({ next: (r: any) => {
      this.orders.set(r.data?.items || []);
      this.ordPage.set(page);
      this.ordTotal.set(r.data?.total || 0);
    } });
  }

  placeTestOrder() {
    const c = this.selected();
    if (!c || !this.testQuantity) { this.show('error', 'Pick a credential and enter a quantity.'); return; }
    // Mirrors the same both-or-neither / BUY-only / SL-below-TP rules the backend enforces,
    // so a bad combination is caught before the request even goes out rather than only
    // reported back as a 400. The backend remains the real source of truth for this.
    if ((this.testTakeProfitPrice == null) !== (this.testStopLossTriggerPrice == null)) {
      this.show('error', 'Take-profit and stop-loss must both be set, or both left blank.'); return;
    }
    if (this.testTakeProfitPrice != null && this.testSide !== 'BUY') {
      this.show('error', 'Take-profit/stop-loss only apply to a BUY.'); return;
    }
    if (this.testTakeProfitPrice != null && this.testStopLossTriggerPrice! >= this.testTakeProfitPrice) {
      this.show('error', 'Stop-loss must be below take-profit.'); return;
    }
    this.loading.set(true);
    this.broker.placeTestOrder(c.id, this.testSymbol, this.testSide, this.testQuantity,
      this.testTakeProfitPrice, this.testStopLossTriggerPrice).subscribe({
      next: (r: any) => {
        this.loading.set(false);
        this.show('ok', r.message || 'Order placed.');
        this.loadHistory(); this.loadBalance(c.id);
      },
      error: (e) => { this.loading.set(false); this.show('error', e?.error?.message || 'Order failed.'); }
    });
  }

  saveRiskProfile() {
    const c = this.selected();
    if (!c) return;
    if (c.mode !== 'LIVE') { this.submitRiskProfile(c.id); return; }
    // The backend requires a fresh verification code to change a LIVE profile.
    this.broker.requestRiskProfileOtp(c.id).subscribe({
      next: (r: any) => {
        const code = prompt(r.message || 'Enter the verification code we sent you.')?.trim();
        if (code) this.submitRiskProfile(c.id, code);
      },
      error: (e) => this.show('error', e?.error?.message || 'Could not send a verification code.')
    });
  }

  private submitRiskProfile(credentialId: string, stepUpOtp?: string) {
    const symbols = this.enabledSymbolsCsv.split(',').map(s => s.trim().toUpperCase()).filter(Boolean);
    this.broker.saveRiskProfile({
      credentialId,
      stepUpOtp,
      trailingStopEnabled: this.trailingStopEnabled,
      btcTrendFilter: this.btcTrendFilter,
      eventDayPause: this.eventDayPause,
      skipLosingSetups: this.skipLosingSetups,
      autoTradeEnabled: this.autoTradeEnabled,
      enabledSymbols: symbols,
      minConfidence: this.minConfidence,
      maxPositionQuoteAmount: this.maxPositionQuoteAmount,
      maxConcurrentTrades: this.maxConcurrentTrades,
      dailyLossLimitQuote: this.dailyLossLimitQuote,
      riskPerTradePercent: this.riskPerTradePercent,
      maxTotalExposureQuote: this.maxTotalExposureQuote,
      maxDrawdownPercent: this.maxDrawdownPercent,
      maxOrdersPerHour: this.maxOrdersPerHour,
      maxConsecutiveAutoTradeLosses: this.maxConsecutiveAutoTradeLosses,
      // Always echoed back so a save never wipes these: maxSymbolExposureQuote/
      // maxPriceDeviationPercent/circuitBreakerThreshold from this form's round-tripped
      // fields, and correlationGroups/correlationGroupCaps unmodified from whatever was
      // most recently loaded, since there's no dedicated editor UI for them yet.
      maxSymbolExposureQuote: this.maxSymbolExposureQuote,
      maxPriceDeviationPercent: this.maxPriceDeviationPercent,
      circuitBreakerThreshold: this.circuitBreakerThreshold,
      correlationGroups: this.correlationGroups,
      correlationGroupCaps: this.correlationGroupCaps
    }).subscribe({
      next: (r: any) => { this.show('ok', 'Risk profile saved.'); this.riskProfile.set(r.data); },
      error: (e) => this.show('error', e?.error?.message || 'Could not save risk profile.')
    });
  }

  haltThis() {
    const c = this.selected();
    if (!c) return;
    this.broker.halt(c.id, 'Manually halted from settings UI').subscribe({
      next: (r: any) => { this.show('ok', 'Halted.'); this.riskProfile.set(r.data); },
      error: (e) => this.show('error', e?.error?.message || 'Could not halt.')
    });
  }

  /** Ticked after a withdrawal, so drawdown is measured from the current balance again. */
  restartDrawdown = false;

  resumeThis() {
    const c = this.selected();
    if (!c) return;
    if (c.mode !== 'LIVE') { this.submitResume(c.id); return; }
    this.broker.requestResumeOtp(c.id).subscribe({
      next: (r: any) => {
        const code = prompt(r.message || 'Enter the verification code we sent you.')?.trim();
        if (code) this.submitResume(c.id, code);
      },
      error: (e) => this.show('error', e?.error?.message || 'Could not send a verification code.')
    });
  }

  private submitResume(credentialId: string, stepUpOtp?: string) {
    this.broker.resume(credentialId, stepUpOtp, this.restartDrawdown).subscribe({
      next: (r: any) => { this.restartDrawdown = false; this.show('ok', 'Resumed.'); this.riskProfile.set(r.data); },
      error: (e) => this.show('error', e?.error?.message || 'Could not resume.')
    });
  }

  killSwitchEverything() {
    if (!confirm('This halts auto-trading on every connected broker credential. Continue?')) return;
    this.broker.killSwitchAll('Global kill switch from settings UI').subscribe({
      next: () => { this.show('ok', 'Kill switch engaged everywhere.'); const c = this.selected(); if (c) this.loadRiskProfile(c.id); },
      error: (e) => this.show('error', e?.error?.message || 'Kill switch failed.')
    });
  }

  // Establishes a genuinely separate LIVE connection with its own key/secret fields,
  // validated against Binance's real LIVE endpoint — a testnet key would be rejected
  // outright there, so this can't simply reuse an existing TESTNET-validated credential.
  requestLive() {
    if (!this.liveConnectApiKey || !this.liveConnectApiSecret) {
      this.show('error', 'Enter your Binance LIVE (mainnet) API key and secret — not your testnet ones.');
      return;
    }
    if (!confirm('This validates a NEW LIVE credential against Binance mainnet. Real funds could be at risk once confirmed. Continue?')) return;
    this.broker.requestLiveConnect('BINANCE', this.liveConnectApiKey, this.liveConnectApiSecret).subscribe({
      next: (r: any) => { this.awaitingLiveConfirm = true; this.show('ok', r.message); },
      error: (e) => this.show('error', e?.error?.message || 'LIVE connect request failed.')
    });
  }

  /** Sends a verification code, asks for it, and passes it on. Every LIVE change needs one. */
  private withOtp(request: Observable<any>, then: (code: string) => void) {
    request.subscribe({
      next: (r: any) => {
        const code = prompt(r.message || 'Enter the verification code we sent you.')?.trim();
        if (code) then(code);
      },
      error: (e) => this.show('error', e?.error?.message || 'Could not send a verification code.')
    });
  }

  confirmLive() {
    if (!this.liveConfirmToken) return;
    if (!confirm('Final confirmation: this saves a LIVE credential that trades with real money. Proceed?')) return;
    this.withOtp(this.broker.requestLiveConnectOtp(), code => {
      this.broker.confirmLiveConnect(this.liveConfirmToken, code).subscribe({
        next: (r: any) => {
          this.awaitingLiveConfirm = false; this.liveConfirmToken = '';
          this.liveConnectApiKey = ''; this.liveConnectApiSecret = '';
          this.show('ok', r.message); this.refreshList();
        },
        error: (e) => this.show('error', e?.error?.message || 'LIVE connect confirmation failed.')
      });
    });
  }

  authorizeLiveAutoTrade() {
    const c = this.selected();
    if (!c) return;
    if (!confirm('This is the SECOND, separate unlock required before auto-trade will place LIVE orders. Continue?')) return;
    this.withOtp(this.broker.requestLiveAutoTradeOtp(c.id), code => {
      this.broker.authorizeLiveAutoTrade(c.id, code).subscribe({
        next: (r: any) => { this.show('ok', r.message); this.riskProfile.set(r.data); },
        error: (e) => this.show('error', e?.error?.message || 'Authorization failed.')
      });
    });
  }

  runCanary() {
    const c = this.selected();
    const symbol = this.canarySymbol.trim().toUpperCase();
    if (!c || !symbol) return;
    if (!confirm(`This places one small REAL order on ${symbol} with real money. Continue?`)) return;
    this.broker.startLiveCanary(c.id, symbol).subscribe({
      next: (r: any) => { this.canary.set(r.data); this.show('ok', r.message); },
      error: (e) => this.show('error', e?.error?.message || 'Canary order failed.')
    });
  }

  loadCanary(credentialId: string) {
    this.broker.liveCanaryStatus(credentialId).subscribe({
      next: (r: any) => this.canary.set(r.data || null),
      error: (e) => this.show('error', e?.error?.message || 'Could not load the canary status.')
    });
  }

  changeKey() {
    const c = this.selected();
    const key = this.rotateApiKeyValue.trim(), secret = this.rotateApiSecret.trim();
    if (!c || !key || !secret) { this.show('error', 'Enter the new API key and secret.'); return; }
    const done = (r: any) => {
      this.rotateApiKeyValue = ''; this.rotateApiSecret = '';
      this.show('ok', r.message || 'API key changed.');
      this.selected.set(null); this.refreshList();
    };
    const failed = (e: any) => this.show('error', e?.error?.message || 'Could not change the key.');
    if (c.mode !== 'LIVE') { this.broker.rotateKey(c.id, key, secret).subscribe({ next: done, error: failed }); return; }
    this.broker.requestLiveKeyRotation(c.id, key, secret).subscribe({
      next: (r: any) => this.withOtp(this.broker.requestKeyRotationOtp(c.id), code =>
        this.broker.confirmLiveKeyRotation(c.id, r.data.confirmToken, code).subscribe({ next: done, error: failed })),
      error: failed
    });
  }

  revokeAll() {
    if (!confirm('Emergency: this halts all auto-trading, disconnects every broker key and signs you out everywhere. Continue?')) return;
    this.broker.emergencyRevokeAll('Emergency revoke from settings UI').subscribe({
      next: (r: any) => { alert(r.message); this.leaveAfterRevoke(); },
      error: (e) => this.show('error', e?.error?.message || 'Emergency revoke failed. Delete the key on Binance.')
    });
  }

  /** The session no longer exists on the server, so reload from the start. */
  leaveAfterRevoke() { window.location.assign('/'); }

  saveAlertWebhook() {
    this.broker.saveAlertWebhook(this.alertWebhookUrl.trim()).subscribe({
      next: (r: any) => this.show(r.success ? 'ok' : 'error', r.message),
      error: (e) => this.show('error', e?.error?.message || 'Could not save the webhook.')
    });
  }

  saveWeeklyReport(enabled: boolean) {
    this.broker.saveWeeklyReport(enabled).subscribe({
      next: (r: any) => {
        if (!r.success) this.weeklyReportEmail = !enabled;
        this.show(r.success ? 'ok' : 'error', r.message);
      },
      error: (e) => {
        this.weeklyReportEmail = !enabled;
        this.show('error', e?.error?.message || 'Could not change the weekly report.');
      }
    });
  }

  saveDailySummary(enabled: boolean) {
    this.broker.saveDailySummary(enabled).subscribe({
      next: (r: any) => {
        if (!r.success) this.dailySummaryEmail = !enabled;
        this.show(r.success ? 'ok' : 'error', r.message);
      },
      error: (e) => {
        this.dailySummaryEmail = !enabled;
        this.show('error', e?.error?.message || 'Could not change the daily email.');
      }
    });
  }

  revokeLiveAutoTrade() {
    const c = this.selected();
    if (!c) return;
    this.broker.revokeLiveAutoTrade(c.id).subscribe({
      next: (r: any) => { this.show('ok', 'Live auto-trade authorization revoked.'); this.riskProfile.set(r.data); },
      error: (e) => this.show('error', e?.error?.message || 'Could not revoke.')
    });
  }
}
