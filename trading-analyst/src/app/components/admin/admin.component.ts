import { environment } from '../../../environments/environment';
import { Component, OnInit, OnDestroy, inject, ChangeDetectionStrategy } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { HttpClient } from '@angular/common/http';
import { RouterModule } from '@angular/router';
import { interval, Subscription, timer } from 'rxjs';
import { switchMap, startWith, retry, catchError } from 'rxjs/operators';
import { of } from 'rxjs';
import { PagerComponent } from '../../shared/pager.component';


// ── Admin Dashboard Types ─────────────────────────────────
interface UserStats {
  total:        number;
  activeToday:  number;
  activeWeek:   number;
  newThisMonth: number;
  admins:       number;
}

interface MarketAccuracy {
  total:   number;
  wins:    number;
  winRate: number;
}

interface SignalStats {
  total:           number;
  today:           number;
  thisWeek:        number;
  wins:            number;
  losses:          number;
  overallWinRate:  number;
  accuracyByMarket: Record<string, MarketAccuracy>;
}

interface ApiStats {
  requests24h:  number;
  errors24h:    number;
  errorRatePct: number;
  avgLatencyMs: number;
  p95LatencyMs: number;
  topEndpoints: { endpoint: string; calls: number }[];
}

interface AdminDashboard {
  users:        UserStats;
  signals:      SignalStats;
  api:          ApiStats;
  topSymbols:   { symbol: string; calls: number }[];
  byMarket:     Record<string, number>;
  hourlyVolume: Record<number, number>;
  generatedAt:  string;
}

interface RecoveryHealth {
  protectionAttempts: { unresolvedCount: number; oldestUnresolvedAgeSeconds: number };
  orphanedOcos: { unresolvedCount: number; oldestUnresolvedAgeSeconds: number; escalatedCount: number; manualEscalationRate: number };
  criticalIncidentsLast24h: { total: number; unresolved: number; notificationDeliveryExhausted: number };
}

interface ReconciliationReport {
  lastReconciliationCompletedAt: string;
  orphanedOco: { found: number; resolved: number; stillOpen: number };
  reconciliationIncidents: { total: number; stillUnresolved: number; byType: Record<string, number> };
}

@Component({
    selector: 'app-admin',
    imports: [CommonModule, RouterModule, PagerComponent],
    templateUrl: './admin.component.html',
    changeDetection: ChangeDetectionStrategy.Eager,
    styleUrls: ['./admin.component.scss']
})
export class AdminComponent implements OnInit, OnDestroy {
  private http   = inject(HttpClient);
  private readonly API = `${environment.apiUrl}/admin`;

  dashboard: AdminDashboard | null = null;
  loading         = true;
  error           = '';
  lastRefresh     = '';
  private sub?: Subscription;

  ngOnInit() {
    // Auto-refresh every 60 seconds
    this.sub = interval(60000).pipe(
      startWith(0),
      switchMap(() =>
        this.http.get<any>(`${this.API}/dashboard`).pipe(
          // Retry up to 3 times with exponential backoff: 2s → 4s → 8s
          retry({
            count: 3,
            delay: (_, attempt) => timer(Math.pow(2, attempt) * 1000)
          }),
          catchError(e => of({ _error: e }))
        )
      )
    ).subscribe({
      next:  r  => {
        if ((r as any)?._error) {
          const e = (r as any)._error;
          this.error = e?.status === 403 ? 'Admin access required.' : 'API unavailable — retrying next cycle.';
          this.loading = false;
          return;
        }
        this.dashboard   = (r as { data: AdminDashboard })?.data;
        this.loading     = false;
        this.error       = '';
        this.lastRefresh = new Date().toLocaleTimeString('en-IN', { hour12:false });
      },
      error: () => {}   // catchError above handles all errors
    });
    this.loadOpsHealth();
    this.loadFeedback();
  }

  ngOnDestroy() { this.sub?.unsubscribe(); this.opsSub?.unsubscribe(); }

  // ── Operational health (recovery-health + reconciliation-report) ──
  recoveryHealth:       RecoveryHealth | null       = null;
  reconciliationReport: ReconciliationReport | null = null;
  opsHealthError        = '';
  loadingOpsHealth      = true;
  private opsSub?: Subscription;

  private loadOpsHealth() {
    this.opsSub = interval(60000).pipe(
      startWith(0),
      switchMap(() =>
        this.http.get<any>(`${this.API}/recovery-health`).pipe(
          switchMap(recoveryRes =>
            this.http.get<any>(`${this.API}/reconciliation-report?lookbackDays=7`).pipe(
              switchMap(reconRes => of({ recoveryRes, reconRes }))
            )
          ),
          retry({ count: 2, delay: (_, attempt) => timer(Math.pow(2, attempt) * 1000) }),
          catchError(e => of({ _error: e }))
        )
      )
    ).subscribe({
      next: r => {
        if ((r as any)?._error) {
          this.opsHealthError = 'Operational health unavailable — retrying next cycle.';
          this.loadingOpsHealth = false;
          return;
        }
        const { recoveryRes, reconRes } = r as any;
        this.recoveryHealth       = recoveryRes?.data ?? null;
        this.reconciliationReport = reconRes?.data ?? null;
        this.opsHealthError       = '';
        this.loadingOpsHealth     = false;
      },
      error: () => {} // catchError above handles all errors
    });
  }

  // Human-readable age, e.g. 125 -> "2m 5s", 9000 -> "2h 30m"
  fmtAge(seconds: number): string {
    if (!seconds || seconds <= 0) return '—';
    const h = Math.floor(seconds / 3600);
    const m = Math.floor((seconds % 3600) / 60);
    const s = Math.floor(seconds % 60);
    if (h > 0) return `${h}h ${m}m`;
    if (m > 0) return `${m}m ${s}s`;
    return `${s}s`;
  }

  // Age-based severity color: fine under 5 min, warning under 30 min, critical beyond that.
  ageColor(seconds: number): string {
    if (!seconds) return 'var(--tv-text-3)';
    return seconds < 300 ? 'var(--tv-green)' : seconds < 1800 ? 'var(--tv-gold)' : 'var(--tv-red)';
  }

  get reconciliationIncidentTypes(): { type: string; count: number }[] {
    const byType = this.reconciliationReport?.reconciliationIncidents?.byType || {};
    return Object.entries(byType).map(([type, count]) => ({ type, count: count as number }));
  }

  // ── Computed getters ──────────────────────────────────────
  get users():     UserStats    { return this.dashboard?.users   || { total:0, activeToday:0, activeWeek:0, newThisMonth:0, admins:0 }; }
  get signals():   SignalStats  { return this.dashboard?.signals  || { total:0, today:0, thisWeek:0, wins:0, losses:0, overallWinRate:0, accuracyByMarket:{} }; }
  get apiMetrics(): ApiStats   { return this.dashboard?.api      || { requests24h:0, errors24h:0, errorRatePct:0, avgLatencyMs:0, p95LatencyMs:0, topEndpoints:[] }; }
  get topSymbols(): { symbol: string; calls: number }[] { return this.dashboard?.topSymbols || []; }
  get byMarket(): Record<string,number>  { return this.dashboard?.byMarket  || {}; }
  get topEndpoints(): { endpoint: string; calls: number }[] { return this.dashboard?.api?.topEndpoints || []; }
  get hourly(): Record<number,number>    { return this.dashboard?.hourlyVolume || {}; }

  // ── Derived stats ─────────────────────────────────────────
  get errorRateColor(): string {
    const r = this.apiMetrics.errorRatePct || 0;
    return r < 1 ? 'var(--tv-green)' : r < 5 ? 'var(--tv-gold)' : 'var(--tv-red)';
  }
  get latencyColor(): string {
    const l = this.apiMetrics.avgLatencyMs || 0;
    return l < 100 ? 'var(--tv-green)' : l < 300 ? 'var(--tv-gold)' : 'var(--tv-red)';
  }
  get wrColor(): string {
    const w = this.signals.overallWinRate || 0;
    return w >= 65 ? 'var(--tv-green)' : w >= 50 ? 'var(--tv-gold)' : 'var(--tv-red)';
  }
  accuracyOf(market: string): MarketAccuracy {
    return this.signals.accuracyByMarket?.[market] ?? { total:0, wins:0, winRate:0 };
  }

  // ── Hourly chart bars ─────────────────────────────────────
  // Feedback
  feedbackItems: any[]  = [];
  feedbackStats: any    = {};
  feedbackFilter        = '';
  feedbackTypeFilter    = '';
  selectedFeedback: any = null;
  adminNote             = '';
  loadingFeedback       = false;

  feedbackPage          = 0;
  feedbackTotal         = 0;

  loadFeedback(status='', type='', page=0) {
    this.feedbackPage = page;
    this.loadingFeedback = true;
    this.feedbackFilter = status; this.feedbackTypeFilter = type;
    // Uses environment.apiUrl so requests resolve correctly across environments,
    // consistent with the other endpoints in this component.
    let url = `${environment.apiUrl}/feedback/admin?size=20&page=${page}`;
    if (status) url += `&status=${status}`;
    if (type)   url += `&type=${type}`;
    this.http.get<any>(url).subscribe({
      next: r => { this.feedbackItems = r?.data?.items || []; this.feedbackStats = r?.data?.stats || {}; this.feedbackTotal = r?.data?.total || 0; this.loadingFeedback = false; },
      error: () => this.loadingFeedback = false
    });
  }

  updateFeedback(id: string, patch: any) {
    this.http.patch<any>(`${environment.apiUrl}/feedback/admin/${id}`, patch).subscribe({
      next: () => this.loadFeedback(this.feedbackFilter, this.feedbackTypeFilter, this.feedbackPage)
    });
  }

  deleteFeedback(id: string) {
    if (!confirm('Delete this feedback?')) return;
    this.http.delete(`${environment.apiUrl}/feedback/admin/${id}`).subscribe({
      next: () => this.loadFeedback(this.feedbackFilter, this.feedbackTypeFilter, this.feedbackPage)
    });
  }

  get hourlyBars(): { hour: number; count: number; pct: number }[] {
    const entries = Object.entries(this.hourly) as [string,number][];
    if (!entries.length) return [];
    const max = Math.max(...entries.map(([,v]) => v), 1);
    return Array.from({ length:24 }, (_, h) => {
      const count = (this.hourly[h] as number) || 0;
      return { hour: h, count, pct: Math.round(count / max * 100) };
    });
  }

  // Format endpoint for display
  fmtEndpoint(e: string): string { return e.length > 35 ? e.slice(0,35) + '…' : e; }
}
