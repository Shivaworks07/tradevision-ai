import { environment } from '../../environments/environment';
import { Injectable, signal } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Observable, tap } from 'rxjs';

export interface BrokerCredentialResponse {
  id: string;
  broker: 'BINANCE' | 'MUDREX';
  // PAPER is a real backend mode (see BrokerMode's own javadoc on the backend): a PAPER
  // credential never sends an authenticated request to Binance — everything is simulated
  // in-process against real public prices.
  mode: 'TESTNET' | 'LIVE' | 'PAPER';
  keyHint: string;
  connectedAt: string;
  lastValidatedAt: string;
  /** Set while the exchange refuses this key (deleted or reset, IP allow-list, permission): why, and since when. */
  keyProblem?: string | null;
  keyProblemSince?: string | null;
}

export interface AssetBalance { asset: string; free: string; locked: string; }

export interface ExecutedOrder {
  id: string; symbol: string; side: string; type: string;
  requestedQuantity: number; filledQuantity: number; averageFillPrice: number | null; brokerOrderId: string;
  status: string; failureReason: string | null; triggerSource: string;
  /** ENTRY, OCO_EXIT (a position's target and stop pair) or FLATTEN (closing a position); null on old orders. */
  orderRole?: string | null;
  createdAt: string;
}

export interface RiskProfile {
  trailingStopEnabled?: boolean;
  /** No buys of other coins while BTC is below its 50-day average. Off by default. */
  btcTrendFilter?: boolean;
  /** No new buys on a US Fed rate decision or inflation (CPI) report day. Off by default. */
  eventDayPause?: boolean;
  /** Skip calls of a kind that has been losing lately on past prices. Off by default. */
  skipLosingSetups?: boolean;
  id: string; credentialId: string; autoTradeEnabled: boolean;
  enabledSymbols: string[]; minConfidence: number;
  maxPositionQuoteAmount: number; maxConcurrentTrades: number;
  dailyLossLimitQuote: number; dailyRealizedLossQuote: number;
  riskPerTradePercent: number;
  maxTotalExposureQuote: number;
  maxPriceDeviationPercent: number;
  consecutiveOrderFailures: number;
  circuitBreakerThreshold: number;
  // Enforced server-side by RiskEngineService; read back here so the settings form can
  // display a user's current values for these rather than only writing new ones.
  maxDrawdownPercent: number;
  maxOrdersPerHour: number;
  maxConsecutiveAutoTradeLosses: number;
  // RiskProfileService.doUpsert on the backend unconditionally $sets these fields from
  // whatever the request DTO contains, so a save must always echo back the most recently
  // loaded value for each of these — not just the ones with a dedicated form control —
  // or an unrelated save (e.g. flipping autoTradeEnabled) would silently reset them.
  maxSymbolExposureQuote: number;
  correlationGroups: Record<string, string[]>;
  correlationGroupCaps: Record<string, number>;
  tradingHalted: boolean; haltReason: string;
  /** Paused after too many losing trades in a row: no new buys, though nothing else is halted. */
  autoTradeHalted: boolean; autoTradeHaltReason: string;
  liveAutoTradeAuthorized: boolean;
}

/**
 * Thin wrapper around /api/broker/**. Every call here relies on the same HttpOnly session
 * cookie the rest of the app already uses — nothing broker-specific about auth.
 */
/** One of the bot's recent decisions: BLOCK (a limit or safety check stopped it), SKIP (the call
 *  didn't qualify) or TRADE (it went on to buy). */
export interface BotDecision { at: string; symbol: string; level: 'BLOCK' | 'SKIP' | 'TRADE'; code: string; text: string; }

/** The latest call the scanner worked out for one coin, or why it had none (note). */
export interface ScanCoinCall {
  symbol: string; timeframe: string | null; direction: string | null; confidence: number | null;
  checkedAt: string | null; candleAt: string | null; note: string | null;
}
/** What the crypto scanner last did on one connection. lastRunAt is null when it hasn't run since the server started. */
export interface ScanActivity {
  lastRunAt: string | null; timeframe: string | null; minConfidence: number | null;
  watching: string[]; coins: ScanCoinCall[];
}

@Injectable({ providedIn: 'root' })
export class BrokerService {
  private readonly API = `${environment.apiUrl}/broker`;

  credentials = signal<BrokerCredentialResponse[]>([]);
  orderHistory = signal<ExecutedOrder[]>([]);

  constructor(private http: HttpClient) {}

  // ── Stage 1 ──────────────────────────────────────────────
  // Connects a TESTNET or PAPER credential (TESTNET is the default if mode is omitted).
  // A LIVE credential is a genuinely separate two-step flow below, not a flag flipped on
  // this same connection afterward — Binance testnet and mainnet keys are different
  // credentials entirely.
  connect(broker: string, apiKey: string, apiSecret: string, mode: 'TESTNET' | 'PAPER' = 'TESTNET'): Observable<any> {
    return this.http.post(`${this.API}/connect`, { broker, apiKey, apiSecret, mode });
  }

  list(): Observable<any> {
    return this.http.get(`${this.API}/list`).pipe(
      tap((r: any) => { if (r.success) this.credentials.set(r.data); })
    );
  }

  remove(credentialId: string): Observable<any> {
    return this.http.delete(`${this.API}/${credentialId}`);
  }

  balance(credentialId: string): Observable<any> {
    return this.http.get(`${this.API}/${credentialId}/balance`);
  }

  openOrders(credentialId: string): Observable<any> {
    return this.http.get(`${this.API}/${credentialId}/open-orders`);
  }

  // takeProfitPrice/stopLossTriggerPrice are optional and only meaningful for a BUY; without
  // them, a manually placed order has no protection once the backend's reconciliation pass
  // discovers its fill, and gets emergency-flattened unprotected. Sent as undefined (dropped
  // from the JSON body entirely, not sent as null) when not provided.
  placeTestOrder(credentialId: string, symbol: string, side: string, quantity: number,
                 takeProfitPrice?: number | null, stopLossTriggerPrice?: number | null): Observable<any> {
    return this.http.post(`${this.API}/test-order`, {
      credentialId, symbol, side, quantity,
      takeProfitPrice: takeProfitPrice ?? undefined,
      stopLossTriggerPrice: stopLossTriggerPrice ?? undefined,
    });
  }

  history(page = 0): Observable<any> {
    return this.http.get(`${this.API}/orders/history?page=${page}&size=20`).pipe(
      tap((r: any) => { if (r.success) this.orderHistory.set(r.data?.items || []); })
    );
  }

  // ── Stage 2: risk profile / auto-trade ──────────────────
  /**
   * Saves a credential's risk profile. maxSymbolExposureQuote/maxPriceDeviationPercent/
   * circuitBreakerThreshold/correlationGroups/correlationGroupCaps are optional so a caller
   * with no value yet (a brand-new, unconfigured profile) doesn't have to fabricate one — but
   * the settings component always passes through whatever it most recently loaded for every
   * one of these, even fields with no dedicated form control, so a save can never silently
   * reset a previously-configured value back to the backend's bare defaults. Every numeric
   * field on RiskProfileRequest is a primitive with its own validation default, so there is
   * no null-vs-zero distinction on the backend to lean on instead — the request must always
   * carry the full profile.
   */
  saveRiskProfile(req: {
    credentialId: string; autoTradeEnabled: boolean; enabledSymbols: string[];
    minConfidence: number; maxPositionQuoteAmount: number; maxConcurrentTrades: number;
    dailyLossLimitQuote: number; riskPerTradePercent: number;
    trailingStopEnabled?: boolean; btcTrendFilter?: boolean; eventDayPause?: boolean; skipLosingSetups?: boolean; stepUpOtp?: string;
    // Optional so a caller that doesn't pass them keeps the backend DTO's existing
    // "disabled" default; the settings form passes them so a user can configure
    // the LIVE-required limits.
    maxTotalExposureQuote?: number;
    maxDrawdownPercent?: number; maxOrdersPerHour?: number; maxConsecutiveAutoTradeLosses?: number;
    maxSymbolExposureQuote?: number; maxPriceDeviationPercent?: number; circuitBreakerThreshold?: number;
    correlationGroups?: Record<string, string[]>; correlationGroupCaps?: Record<string, number>;
  }): Observable<any> {
    return this.http.post(`${this.API}/risk-profile`, req);
  }

  getRiskProfile(credentialId: string): Observable<any> {
    return this.http.get(`${this.API}/risk-profile/${credentialId}`);
  }

  // ── Stage 3 (fix): explicit second unlock required before LIVE auto-trading can fire ──
  requestLiveAutoTradeOtp(credentialId: string): Observable<any> {
    return this.http.post(`${this.API}/risk-profile/${credentialId}/authorize-live-autotrade/request-otp`, {});
  }

  authorizeLiveAutoTrade(credentialId: string, stepUpOtp: string): Observable<any> {
    return this.http.post(`${this.API}/risk-profile/${credentialId}/authorize-live-autotrade`,
      { confirm: 'I UNDERSTAND THIS ENABLES AUTONOMOUS LIVE TRADING', stepUpOtp });
  }

  revokeLiveAutoTrade(credentialId: string): Observable<any> {
    return this.http.post(`${this.API}/risk-profile/${credentialId}/revoke-live-autotrade`, {});
  }

  // ── Stage 3: kill switch ────────────────────────────────
  halt(credentialId: string, reason?: string): Observable<any> {
    return this.http.post(`${this.API}/risk-profile/${credentialId}/halt`, { reason });
  }

  requestRiskProfileOtp(credentialId: string): Observable<any> {
    return this.http.post(`${this.API}/risk-profile/${credentialId}/request-otp`, {});
  }

  requestResumeOtp(credentialId: string): Observable<any> {
    return this.http.post(`${this.API}/risk-profile/${credentialId}/resume/request-otp`, {});
  }

  resume(credentialId: string, stepUpOtp?: string, restartDrawdown = false): Observable<any> {
    return this.http.post(`${this.API}/risk-profile/${credentialId}/resume`,
      { ...(stepUpOtp ? { stepUpOtp } : {}), ...(restartDrawdown ? { restartDrawdown: 'true' } : {}) });
  }

  killSwitchAll(reason?: string): Observable<any> {
    return this.http.post(`${this.API}/kill-switch`, { reason });
  }

  // ── Stage 3: LIVE connect (two-step, a genuinely separate credential) ──
  // There is no "mode toggle" or "revert" between TESTNET and LIVE, since a LIVE credential
  // is never the same row as a TESTNET one. Connecting LIVE means providing an actual Binance
  // mainnet API key/secret (not the testnet ones), validated against Binance's real LIVE endpoint.
  requestLiveConnect(broker: string, apiKey: string, apiSecret: string): Observable<any> {
    return this.http.post(`${this.API}/connect/live/request`, { broker, apiKey, apiSecret, mode: 'LIVE' });
  }

  requestLiveConnectOtp(): Observable<any> {
    return this.http.post(`${this.API}/connect/live/request-otp`, {});
  }

  confirmLiveConnect(confirmToken: string, stepUpOtp: string): Observable<any> {
    return this.http.post(`${this.API}/connect/live/confirm`, { confirmToken, stepUpOtp });
  }

  // ── Live canary: one small real order to prove a LIVE key works end to end ──
  startLiveCanary(credentialId: string, symbol: string): Observable<any> {
    return this.http.post(`${this.API}/${credentialId}/live-canary`,
      { symbol, confirm: 'I CONFIRM THIS PLACES A REAL LIVE ORDER WITH REAL MONEY' });
  }

  /** Why the bot did or didn't trade each coin it looked at lately, newest first. */
  decisions(credentialId: string, limit = 15): Observable<{ data: BotDecision[] }> {
    return this.http.get<{ data: BotDecision[] }>(`${this.API}/${credentialId}/decisions?limit=${limit}`);
  }

  /** When the scanner last ran on this connection and the latest call on each coin it watches. */
  scanActivity(credentialId: string): Observable<{ data: ScanActivity }> {
    return this.http.get<{ data: ScanActivity }>(`${this.API}/${credentialId}/scan-activity`);
  }

  liveCanaryStatus(credentialId: string): Observable<any> {
    return this.http.get(`${this.API}/${credentialId}/live-canary`);
  }

  // ── Key change ───────────────────────────────────────────
  rotateKey(credentialId: string, apiKey: string, apiSecret: string): Observable<any> {
    return this.http.post(`${this.API}/${credentialId}/rotate-key`, { apiKey, apiSecret });
  }

  requestLiveKeyRotation(credentialId: string, apiKey: string, apiSecret: string): Observable<any> {
    return this.http.post(`${this.API}/${credentialId}/rotate-key/request`, { apiKey, apiSecret });
  }

  requestKeyRotationOtp(credentialId: string): Observable<any> {
    return this.http.post(`${this.API}/${credentialId}/rotate-key/request-otp`, {});
  }

  confirmLiveKeyRotation(credentialId: string, confirmToken: string, stepUpOtp: string): Observable<any> {
    return this.http.post(`${this.API}/${credentialId}/rotate-key/confirm`, { confirmToken, stepUpOtp });
  }

  // ── Emergency and alerts ─────────────────────────────────
  emergencyRevokeAll(reason: string): Observable<any> {
    return this.http.post(`${this.API}/emergency-revoke-all`, { reason });
  }

  profile(): Observable<any> {
    return this.http.get(`${environment.apiUrl}/user/profile`);
  }

  saveAlertWebhook(url: string): Observable<any> {
    return this.http.put(`${environment.apiUrl}/user/alert-webhook`, { url });
  }

  saveDailySummary(enabled: boolean): Observable<any> {
    return this.http.put(`${environment.apiUrl}/user/daily-summary`, { enabled });
  }

  saveWeeklyReport(enabled: boolean): Observable<any> {
    return this.http.put(`${environment.apiUrl}/user/weekly-report`, { enabled });
  }
}
