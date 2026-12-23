import { RouterLink } from '@angular/router';
import { Component, OnInit, inject, ChangeDetectionStrategy } from '@angular/core';
import { CommonModule } from '@angular/common';
import { TradeHistoryService } from '../../services/trade-history.service';
import { AuthService } from '../../services/auth.service';

interface PeriodStats {
  label:        string;
  total:        number;
  wins:         number;
  losses:       number;
  pending:      number;
  winRate:      number;
  avgGain:      number;
  avgLoss:      number;
  profitFactor: number;
}

import { PagerComponent } from '../../shared/pager.component';
import { PaperTrialComponent } from '../paper-trial/paper-trial.component';
import { StockRuleTrialComponent } from '../stock-rule-trial/stock-rule-trial.component';
import { LearningTrialComponent } from '../learning-trial/learning-trial.component';
import { MeasuredRecordComponent } from '../measured-record/measured-record.component';
import { serverTime } from '../../shared/format';

@Component({
    selector: 'app-accuracy',
    imports: [CommonModule, PagerComponent, RouterLink, MeasuredRecordComponent, PaperTrialComponent, StockRuleTrialComponent, LearningTrialComponent],
    templateUrl: './accuracy.component.html',
    changeDetection: ChangeDetectionStrategy.Eager,
    styleUrls: ['./accuracy.component.scss']
})
export class AccuracyComponent implements OnInit {
  private history = inject(TradeHistoryService);
  auth            = inject(AuthService);

  loading = true;
  allCalls: any[] = [];
  periods: PeriodStats[] = [];
  bySignal: { signal: string; total: number; wins: number; winRate: number; avgR: number }[] = [];
  filteredCalls: any[] = [];
  page = 0;
  total = 0;
  allTimeStats: PeriodStats | null = null;

  // Filters
  filterResult = 'ALL';   // ALL | WIN | LOSS | PENDING
  filterMarket = 'ALL';   // ALL | STOCK | CRYPTO | FOREX

  readonly resultFilters = [
    { label:'All',     value:'ALL'     },
    { label:'✅ Wins',  value:'WIN'     },
    { label:'❌ Losses',value:'LOSS'    },
    { label:'⏳ Pending',value:'PENDING'},
  ];
  readonly marketFilters = [
    { label:'All Markets', value:'ALL'    },
    { label:'🇮🇳 Stocks',  value:'STOCK'  },
    { label:'₿ Crypto',   value:'CRYPTO' },
    // Forex is hidden for now; uncomment with the Forex tab.
    // { label:'💱 Forex',   value:'FOREX'  },
  ];

  /** Loads one page of the table from the server, with the chosen filters. */
  applyFilters(page = 0) {
    this.page = page;
    this.history.getHistory(this.filterMarket, this.filterResult, page).subscribe((r: any) => {
      this.filteredCalls = (r?.data?.items || []).map((c: any) => this.withOutcome(c));
      this.total = r?.data?.total || 0;
    });
  }

  private withOutcome(c: any) {
    return {
      ...c,
      result: c.result || c.outcome?.result || 'PENDING',
      pnlPct: c.pnlPct ?? c.outcome?.pnlPct,
      pnlR:   c.pnlR   ?? c.outcome?.pnlR,
    };
  }

  ngOnInit() {
    if (!this.auth.isLoggedIn) { this.loading = false; return; }
    this.history.getRecentCalls(200).subscribe({
      next: (r: any) => {
        this.allCalls  = (r?.data || []).map((c: any) => this.withOutcome(c));
        this.compute();
        this.loading = false;
      },
      error: () => this.loading = false
    });
  }

  private compute() {
    const now   = Date.now();
    const day   = 86400000;
    const resolved = this.allCalls.filter(c => c.result && c.result !== 'PENDING' && c.result !== 'EXPIRED' && c.result !== 'UNKNOWN');

    const periodDefs = [
      { label:'Today',    ms: day },
      { label:'7 Days',   ms: 7*day },
      { label:'30 Days',  ms: 30*day },
      { label:'90 Days',  ms: 90*day },
      { label:'All Time', ms: Infinity },
    ];

    this.periods = periodDefs.map(p => {
      const calls = p.ms === Infinity
        ? resolved
        : resolved.filter(c => now - serverTime(c.calledAt) < p.ms);
      return this.calcStats(p.label, calls);
    });

    // By signal type
    const signalMap = new Map<string, any[]>();
    resolved.forEach(c => {
      const k = c.signal || 'NEUTRAL';
      if (!signalMap.has(k)) signalMap.set(k, []);
      signalMap.get(k)!.push(c);
    });
    this.bySignal = Array.from(signalMap.entries()).map(([signal, calls]) => {
      const wins = calls.filter(c => c.result?.startsWith('HIT_T'));
      const avgR = calls.filter(c => c.pnlR != null).reduce((a,c)=>a+c.pnlR,0) / (calls.length || 1);
      return { signal, total: calls.length, wins: wins.length, winRate: Math.round(wins.length/calls.length*100), avgR: +avgR.toFixed(2) };
    }).sort((a,b) => b.total - a.total);

    this.allTimeStats = this.periods.length > 4 ? this.periods[4] : null;
    this.applyFilters();
  }

  private calcStats(label: string, calls: any[]): PeriodStats {
    const wins   = calls.filter(c => c.result?.startsWith('HIT_T'));
    const losses = calls.filter(c => c.result === 'HIT_SL');
    const winPnls  = wins.filter(c => c.pnlPct != null).map(c => c.pnlPct);
    const lossPnls = losses.filter(c => c.pnlPct != null).map(c => Math.abs(c.pnlPct));
    const avgGain  = winPnls.length  ? +(winPnls.reduce((a,b)=>a+b,0)/winPnls.length).toFixed(2) : 0;
    const avgLoss  = lossPnls.length ? +(lossPnls.reduce((a,b)=>a+b,0)/lossPnls.length).toFixed(2) : 0;
    const grossW   = winPnls.reduce((a,b)=>a+b,0);
    const grossL   = lossPnls.reduce((a,b)=>a+b,0);
    const pending  = calls.filter(c => c.result === 'PENDING' || !c.result).length;
    const winRate  = calls.length > 0 ? Math.round(wins.length / calls.length * 100) : 0;
    const pf       = grossL > 0 ? +(grossW/grossL).toFixed(2) : grossW > 0 ? 99 : 0;
    return { label, total:calls.length, wins:wins.length, losses:losses.length, pending, winRate, avgGain, avgLoss, profitFactor:pf };
  }

  resultLabel(r: string): string {
    if (!r || r === 'PENDING') return '⏳ Pending';
    if (r.startsWith('HIT_T'))  return '✅ Target Hit';
    if (r === 'HIT_SL')         return '❌ SL Hit';
    if (r === 'BREAKEVEN')      return 'Closed flat';
    if (r === 'UNKNOWN')        return 'Closed (P&L unknown)';
    return '⏰ Expired';
  }

  resultClass(r: string): string {
    if (!r || r === 'PENDING') return 'pending';
    if (r.startsWith('HIT_T')) return 'win';
    if (r === 'HIT_SL')        return 'loss';
    return 'expired';
  }

  wrColor(wr: number): string { return wr>=60?'var(--tv-green)':wr>=50?'var(--tv-gold)':'var(--tv-red)'; }
  pfColor(pf: number): string { return pf>=1.5?'var(--tv-green)':pf>=1?'var(--tv-gold)':'var(--tv-red)'; }
  timeAgo(iso: string): string {
    const m = Math.max(0, Math.floor((Date.now() - serverTime(iso)) / 60000));
    if (m < 60) return `${m}m ago`;
    const h = Math.floor(m/60); if (h < 24) return `${h}h ago`;
    return `${Math.floor(h/24)}d ago`;
  }
}
