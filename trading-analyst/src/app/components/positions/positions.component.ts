import { Component, OnInit, OnDestroy, ChangeDetectionStrategy } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { HttpClient } from '@angular/common/http';
import { Router, RouterLink } from '@angular/router';
import { PositionService, PositionSummary, TradingIncident, TradingPerformance } from '../../services/position.service';
import { BrokerService, BrokerCredentialResponse } from '../../services/broker.service';
import { environment } from '../../../environments/environment';

/**
 * Dashboard showing the bot's current open and closed positions without the user
 * needing to check the exchange directly. Also exposes the two safe manual
 * interventions an operator may need: Emergency Flatten and Reconcile Now.
 */
import { PagerComponent } from '../../shared/pager.component';

@Component({
    selector: 'app-positions',
    imports: [CommonModule, FormsModule, PagerComponent, RouterLink],
    templateUrl: './positions.component.html',
    changeDetection: ChangeDetectionStrategy.Eager,
    styleUrl: './positions.component.scss'
})
export class PositionsComponent implements OnInit, OnDestroy {
  credentials: BrokerCredentialResponse[] = [];
  selectedCredentialId = '';
  statusFilter: 'OPEN' | 'CLOSED' | 'ALL' = 'OPEN';
  positions: PositionSummary[] = [];
  currentPrices: Record<string, number | undefined> = {};
  loading = false;
  criticalIncidentCount = 0;
  incidents: TradingIncident[] = [];
  incidentNotes: Record<string, string> = {};
  actionInFlight: Record<string, boolean> = {};
  toast: { text: string; err: boolean } | null = null;
  performance: TradingPerformance | null = null;
  btcSinceStartPct: number | null = null;
  /** Below this many closed trades, results say more about luck than about the strategy. */
  static readonly MIN_TRADES_TO_JUDGE = 30;
  readonly minTradesToJudge = PositionsComponent.MIN_TRADES_TO_JUDGE;
  /** Indian financial years (April to March), newest first; the current one is still running. */
  readonly financialYears = PositionsComponent.financialYears(new Date());
  taxYear = this.financialYears[0].start;

  static financialYears(today: Date): { start: number; label: string }[] {
    const current = today.getMonth() >= 3 ? today.getFullYear() : today.getFullYear() - 1;
    return Array.from({ length: 4 }, (_, i) => current - i)
      .map(start => ({ start, label: `FY ${start}-${String((start + 1) % 100).padStart(2, '0')}` }));
  }

  private priceRefreshHandle: any;

  constructor(
    private positionService: PositionService,
    private brokerService: BrokerService,
    private http: HttpClient,
    private router: Router
  ) {}

  ngOnInit() {
    this.brokerService.list().subscribe({
      next: (r: any) => {
        this.credentials = r?.data || [];
        if (this.credentials.length) {
          this.selectedCredentialId = this.credentials[0].id;
          this.refresh();
        }
      }
    });
    // Refresh open-position prices periodically — a static "Current: $x" would go stale within
    // seconds on a moving market, which defeats the point of a live dashboard.
    this.priceRefreshHandle = setInterval(() => this.refreshPrices(), 15000);
  }

  ngOnDestroy() {
    if (this.priceRefreshHandle) clearInterval(this.priceRefreshHandle);
  }

  page = 0;
  total = 0;

  onCredentialChange() {
    this.page = 0;
    this.refresh();
  }

  onStatusFilterChange() {
    this.page = 0;
    this.refresh();
  }

  goToPage(page: number) {
    this.page = page;
    this.refresh();
  }

  refresh() {
    if (!this.selectedCredentialId) return;
    this.loading = true;
    this.positionService.list(this.selectedCredentialId, this.statusFilter, this.page).subscribe({
      next: (r: any) => {
        this.positions = r?.data?.items || [];
        this.total = r?.data?.total || 0;
        this.loading = false;
        // Closing the last record of the last page leaves it empty; step back.
        if (!this.positions.length && this.page > 0) { this.goToPage(this.page - 1); return; }
        this.refreshPrices();
      },
      error: () => { this.loading = false; this.showToast('Could not load positions.', true); }
    });
    this.loadPerformance(this.selectedCredentialId);
    // Drives the "🔴 N CRITICAL" indicator so unresolved incidents are visible at a glance.
    this.positionService.unresolvedIncidents(this.selectedCredentialId).subscribe({
      next: (r: any) => {
        this.incidents = r?.data || [];
        this.criticalIncidentCount = this.incidents.filter(i => i.severity === 'CRITICAL').length;
      },
      error: () => { /* non-critical to the page's core function — fails silently */ }
    });
  }

  private loadPerformance(credentialId: string) {
    this.positionService.performance(credentialId).subscribe({
      next: (r: any) => {
        if (credentialId !== this.selectedCredentialId) return; // the user switched connections meanwhile
        this.performance = r?.data || null;
        this.btcSinceStartPct = null;
        if (this.performance?.firstTradeAt) this.loadBtcBenchmark(credentialId, this.performance.firstTradeAt);
      },
      error: () => { this.performance = null; }
    });
  }

  /** What simply holding BTC did since the first trade: the bar the bot has to beat. */
  private loadBtcBenchmark(credentialId: string, since: string) {
    // The server now sends its times with a zone (…Z); older responses had none and were UTC.
    const start = Date.parse(/(Z|[+-]\d\d:\d\d)$/.test(since) ? since : since + 'Z');
    if (!Number.isFinite(start)) return;
    const base = environment.binanceUrl;
    this.http.get<any[]>(`${base}/api/v3/klines?symbol=BTCUSDT&interval=1d&startTime=${start}&limit=1`).subscribe({
      next: k => {
        const open = parseFloat(k?.[0]?.[1]);
        if (!(open > 0)) return;
        this.http.get<{ price: string }>(`${base}/api/v3/ticker/price?symbol=BTCUSDT`).subscribe({
          next: t => {
            const now = parseFloat(t.price);
            if (now > 0 && credentialId === this.selectedCredentialId) {
              this.btcSinceStartPct = +((now - open) / open * 100).toFixed(2);
            }
          },
          error: () => { /* benchmark is optional */ }
        });
      },
      error: () => { /* benchmark is optional */ }
    });
  }

  private refreshPrices() {
    const openSymbols = [...new Set(this.positions.filter(p => p.status === 'OPEN').map(p => p.symbol))];
    for (const symbol of openSymbols) {
      this.http.get<{ price: string }>(`${environment.binanceUrl}/api/v3/ticker/price?symbol=${symbol}`)
        .subscribe({
          next: r => { this.currentPrices[symbol] = parseFloat(r.price); },
          error: () => { /* price unavailable this cycle — the card falls back to showing entry-only, not a stale guess */ }
        });
    }
  }

  unrealizedPnl(p: PositionSummary): number | null {
    if (p.status !== 'OPEN' || p.avgEntryPriceUnverified || p.avgEntryPrice == null) return null;
    const current = this.currentPrices[p.symbol];
    if (current == null) return null;
    return (current - p.avgEntryPrice) * p.quantity;
  }

  selectedCredential(): BrokerCredentialResponse | undefined {
    return this.credentials.find(c => c.id === this.selectedCredentialId);
  }

  confirmFlatten(p: PositionSummary) {
    const qty = p.quantity;
    if (!confirm(`Emergency flatten ${qty} ${p.symbol} right now? This closes the position at the current market price immediately.`)) return;
    this.actionInFlight[p.id] = true;
    this.positionService.emergencyFlatten(p.id).subscribe({
      next: (r: any) => { this.actionInFlight[p.id] = false; this.showToast(r?.message || 'Emergency flatten requested.', !r?.success); this.refresh(); },
      error: (e) => { this.actionInFlight[p.id] = false; this.showToast(e?.error?.message || 'Emergency flatten failed.', true); }
    });
  }

  reconcileNow() {
    if (!this.selectedCredentialId) return;
    this.actionInFlight['__reconcile'] = true;
    this.positionService.reconcileNow(this.selectedCredentialId).subscribe({
      next: (r: any) => { this.actionInFlight['__reconcile'] = false; this.showToast(r?.message || 'Reconciliation triggered.', !r?.success); setTimeout(() => this.refresh(), 2000); },
      error: (e) => { this.actionInFlight['__reconcile'] = false; this.showToast(e?.error?.message || 'Reconcile failed.', true); }
    });
  }

  // Protection status (fully/partially/unprotected) is read directly from the server's
  // protectionStatus field, since only the server knows the exchange's minQty and can
  // judge whether a residual quantity is actually protectable.

  closeAll() {
    if (!this.selectedCredentialId) return;
    if (!confirm('Sell EVERY open position on this connection at the market price now, and halt auto-trading?')) return;
    this.actionInFlight['__closeAll'] = true;
    this.positionService.closeAll(this.selectedCredentialId).subscribe({
      next: (r: any) => {
        this.actionInFlight['__closeAll'] = false;
        this.showToast(r?.message || 'Close all requested.', !r?.success || !!r?.data?.notClosed?.length);
        this.refresh();
      },
      error: (e) => { this.actionInFlight['__closeAll'] = false; this.showToast(e?.error?.message || 'Close all failed.', true); }
    });
  }

  resolveIncident(incident: TradingIncident) {
    const note = (this.incidentNotes[incident.id] || '').trim();
    if (note.length < 5) { this.showToast('Write what you checked or fixed first.', true); return; }
    this.actionInFlight[incident.id] = true;
    this.positionService.resolveIncident(incident.id, note).subscribe({
      next: (r: any) => { this.actionInFlight[incident.id] = false; this.showToast(r?.message || 'Incident resolved.', !r?.success); this.refresh(); },
      error: (e) => { this.actionInFlight[incident.id] = false; this.showToast(e?.error?.message || 'Could not resolve the incident.', true); }
    });
  }

  downloadTaxCsv() {
    if (!this.selectedCredentialId) return;
    this.actionInFlight['__tax'] = true;
    this.positionService.taxExport(this.selectedCredentialId, this.taxYear).subscribe({
      next: res => {
        this.actionInFlight['__tax'] = false;
        const name = /filename="?([^";]+)"?/.exec(res.headers.get('Content-Disposition') || '')?.[1] || `trades-FY${this.taxYear}.csv`;
        const url = URL.createObjectURL(res.body as Blob);
        const a = document.createElement('a');
        a.href = url; a.download = name; a.click();
        setTimeout(() => URL.revokeObjectURL(url), 1000);
        if (res.headers.get('X-Inr-Rates') === 'unavailable') {
          this.showToast('Downloaded, but USD/INR rates could not be fetched, so the INR columns are empty. Try again later.', true);
        }
      },
      error: () => { this.actionInFlight['__tax'] = false; this.showToast('Could not download the trades.', true); }
    });
  }

  private showToast(text: string, err: boolean) {
    this.toast = { text, err };
    setTimeout(() => { this.toast = null; }, 5000);
  }
}
