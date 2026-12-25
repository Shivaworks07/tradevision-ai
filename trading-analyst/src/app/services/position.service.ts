import { environment } from '../../environments/environment';
import { Injectable, signal } from '@angular/core';
import { HttpClient, HttpResponse } from '@angular/common/http';
import { Observable, tap } from 'rxjs';

// Mirrors the backend's PositionSummaryDto exactly, so there is one contract
// for the position shape rather than a separately-maintained frontend copy.
export interface PositionSummary {
  id: string;
  credentialId: string;
  symbol: string;
  mode: 'TESTNET' | 'LIVE';
  status: string; // OPEN, CLOSED, CLOSED_UNVERIFIED_PNL, NAKED_FLATTENED
  quantity: number;
  closedQuantity: number | null;
  avgEntryPrice: number | null;
  avgEntryPriceUnverified: boolean;
  stopLossPrice: number | null;
  takeProfitPrice: number | null;
  protectedByOco: boolean;
  // Quantity actually covered by a stop/OCO order, so the UI can distinguish
  // "fully protected" from "partially protected" instead of a single binary badge.
  protectedQuantity: number | null;
  // Server-computed classification using the real exchange minQty, so a genuine
  // residual gap can be told apart from harmless exchange-rounding dust.
  protectionStatus: 'FULL' | 'DUST_RESIDUAL' | 'PARTIAL' | 'UNPROTECTED' | 'N/A';
  exitPrice: number | null;
  realizedPnlQuote: number | null;
  entryFeeQuote: number | null;
  exitFeeQuote: number | null;
  /** The usual exchange fee taken off a practice trade that was charged none; 0 or absent otherwise. */
  estimatedFeeQuote?: number | null;
  closeReason: string | null;
  triggerSource: string;
  openedAt: string;
  closedAt: string | null;
}

/** Mirrors TradingPerformanceService.Performance: results of a connection's closed positions. */
export interface TradingPerformance {
  mode: 'TESTNET' | 'LIVE' | 'PAPER';
  startingCapital: number | null;
  firstTradeAt: string | null;
  closedTrades: number;
  wins: number;
  losses: number;
  winRatePct: number;
  netPnl: number;
  netReturnPct: number | null;
  avgWin: number;
  avgLoss: number;
  profitFactor: number | null;
  expectancy: number;
  feesPaid: number;
  /** The part of feesPaid nobody charged: the usual fee, taken off practice trades. */
  feesEstimated?: number;
  maxDrawdown: number;
  maxDrawdownPct: number | null;
  longestLosingStreak: number;
  openPositions: number;
  unverifiedTrades: number;
  excludedTrades: number;
  equityCurve: { time: string; cumulativePnl: number }[];
}

export interface TradingIncident {
  id: string;
  type: string;
  severity: 'CRITICAL' | 'WARNING';
  symbol: string | null;
  message: string;
  createdAt: string;
}

/**
 * Thin wrapper around /api/positions/**, following the same auth pattern as every
 * other service in this app.
 */
@Injectable({ providedIn: 'root' })
export class PositionService {
  private readonly API = `${environment.apiUrl}/positions`;

  positions = signal<PositionSummary[]>([]);

  constructor(private http: HttpClient) {}

  list(credentialId: string, status: string = 'ALL', page = 0): Observable<any> {
    return this.http.get(`${this.API}/${credentialId}?status=${status}&page=${page}&size=20`).pipe(
      tap((r: any) => { if (r.success) this.positions.set(r.data?.items || []); })
    );
  }

  emergencyFlatten(positionId: string): Observable<any> {
    return this.http.post(`${this.API}/${positionId}/emergency-flatten`, {});
  }

  closeAll(credentialId: string): Observable<any> {
    return this.http.post(`${this.API}/credential/${credentialId}/close-all`, {});
  }

  reconcileNow(credentialId: string): Observable<any> {
    return this.http.post(`${this.API}/credential/${credentialId}/reconcile-now`, {});
  }

  performance(credentialId: string): Observable<any> {
    return this.http.get(`${this.API}/credential/${credentialId}/performance`);
  }

  /** One Indian financial year of closed trades as CSV (fy=2025 is 1 April 2025 to 31 March 2026). */
  taxExport(credentialId: string, fy: number): Observable<HttpResponse<Blob>> {
    return this.http.get(`${this.API}/credential/${credentialId}/tax-export?fy=${fy}`, { responseType: 'blob', observe: 'response' });
  }

  // Backs the dashboard's incident indicator.
  unresolvedIncidents(credentialId: string): Observable<any> {
    return this.http.get(`${this.API}/credential/${credentialId}/incidents`);
  }

  resolveIncident(incidentId: string, note: string): Observable<any> {
    return this.http.post(`${this.API}/incidents/${incidentId}/resolve`, { note });
  }
}
