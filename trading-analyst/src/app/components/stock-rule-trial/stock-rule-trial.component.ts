import { ChangeDetectionStrategy, Component, DestroyRef, inject, signal } from '@angular/core';
import { DecimalPipe } from '@angular/common';
import { HttpClient } from '@angular/common/http';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { environment } from '../../../environments/environment';

type RuleKey = 'WINNERS' | 'MODEL';
export interface StockRuleResult { key: RuleKey | 'FUND' | 'AVERAGE'; value: number; pct: number; worstFallPct: number; held: number | null; sold: number | null; wonPct: number | null; }
export interface StockRuleHeld { symbol: string; boughtOn: string; shares: number; entry: number; price: number; resultPct: number; leaving: boolean; }
export interface StockRuleSold { symbol: string; boughtOn: string; soldOn: string; entry: number; exit: number; profit: number; resultPct: number; }
export interface StockRuleTrial {
  startedOn: string | null; updatedOn: string | null; days: number; enoughDays: number; nextPickIn: number; startMoney: number; problem: string | null;
  results: StockRuleResult[]; rules: { key: RuleKey; holdings: StockRuleHeld[]; buying: string[]; latest: StockRuleSold[] }[];
}

const NAMES = { WINNERS: '12-month winners', MODEL: 'Trained model', FUND: 'NIFTY 50 fund', AVERAGE: 'Average of the 300 stocks' };

/** Two monthly stock rules tried on new prices, next to a NIFTY 50 fund. Paper only: no bot uses them. */
@Component({
  selector: 'app-stock-rule-trial',
  imports: [DecimalPipe],
  templateUrl: './stock-rule-trial.component.html',
  styleUrls: ['../paper-trial/paper-trial.component.scss', './stock-rule-trial.component.scss'],
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class StockRuleTrialComponent {
  readonly trial = signal<StockRuleTrial | null>(null);
  readonly state = signal<'loading' | 'ready' | 'error'>('loading');

  constructor() {
    inject(HttpClient).get<{ data: StockRuleTrial }>(`${environment.apiUrl}/stock-rule-trial`).pipe(takeUntilDestroyed(inject(DestroyRef))).subscribe({
      next: r => { this.trial.set(r?.data ?? null); this.state.set('ready'); },
      error: () => this.state.set('error'),
    });
  }

  name(key: keyof typeof NAMES): string { return NAMES[key]; }
  pct(v: number): string { return `${v >= 0 ? '+' : ''}${v.toFixed(1)}%`; }
  day(iso: string): string { return new Date(`${iso}T00:00:00`).toLocaleDateString('en-IN', { day: 'numeric', month: 'short', year: 'numeric' }); }

  /** What the numbers allow saying so far. */
  verdict(t: StockRuleTrial): string {
    if (t.days < t.enoughDays) return `Too early to judge: ${t.days} of ${t.enoughDays} trading days so far (about six months are needed).`;
    const fund = t.results.find(r => r.key === 'FUND')!.pct;
    const better = t.results.filter(r => (r.key === 'WINNERS' || r.key === 'MODEL') && r.pct > fund).map(r => NAMES[r.key]);
    const who = better.length === 2 ? 'both rules did better' : better.length ? `only "${better[0]}" did better` : 'neither rule did better';
    return `After ${t.days} trading days, ${who} than simply holding a NIFTY 50 fund.`;
  }
}
