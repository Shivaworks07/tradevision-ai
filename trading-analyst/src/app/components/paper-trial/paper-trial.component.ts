import { ChangeDetectionStrategy, Component, DestroyRef, inject, signal } from '@angular/core';
import { DecimalPipe } from '@angular/common';
import { HttpClient } from '@angular/common/http';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { environment } from '../../../environments/environment';
import { CurrencyService } from '../../services/currency.service';

export interface TrialRule { rule: 'BREAKOUT' | 'CALLS'; closed: number; winPct: number | null; avgPct: number | null; open: number; }
export interface TrialOpen { symbol: string; time: number; entry: number; stop: number; price: number; resultPct: number; }
export interface TrialTrade { id: string; symbol: string; time: number; exitTime: number; entry: number; exit: number; resultPct: number; }
export interface PaperTrial {
  startedAt: number | null; updatedAt: number | null; coins: number; enoughTrades: number; costPct: number;
  holdingPct: number | null; rules: TrialRule[]; open: TrialOpen[]; latest: TrialTrade[];
}

/** The 1-hour breakout rule tried on new prices, next to today's buy calls. Paper only: no bot uses it. */
@Component({
  selector: 'app-paper-trial',
  imports: [DecimalPipe],
  templateUrl: './paper-trial.component.html',
  styleUrls: ['./paper-trial.component.scss'],
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class PaperTrialComponent {
  readonly currency = inject(CurrencyService);
  readonly trial = signal<PaperTrial | null>(null);
  readonly state = signal<'loading' | 'ready' | 'error'>('loading');

  constructor() {
    inject(HttpClient).get<{ data: PaperTrial }>(`${environment.apiUrl}/paper-trial`).pipe(takeUntilDestroyed(inject(DestroyRef))).subscribe({
      next: r => { this.trial.set(r?.data ?? null); this.state.set('ready'); },
      error: () => this.state.set('error'),
    });
  }

  name(rule: string): string { return rule === 'BREAKOUT' ? 'New: 1-hour breakout' : "Today's buy calls (60%+)"; }
  coin(symbol: string): string { return symbol.replace(/USDT$/, ''); }
  pct(v: number): string { return `${v >= 0 ? '+' : ''}${v.toFixed(2)}%`; }
  when(ms: number): string { return new Date(ms).toLocaleString('en-IN', { day: 'numeric', month: 'short', hour: 'numeric', minute: '2-digit' }); }
  day(ms: number): string { return new Date(ms).toLocaleDateString('en-IN', { day: 'numeric', month: 'short', year: 'numeric' }); }

  /** What the numbers allow saying so far. */
  verdict(t: PaperTrial): string {
    const b = t.rules.find(r => r.rule === 'BREAKOUT'), c = t.rules.find(r => r.rule === 'CALLS');
    const closed = b?.closed ?? 0;
    if (closed < t.enoughTrades) return `Too early to judge: ${closed} of ${t.enoughTrades} finished breakout trades so far.`;
    const against = c?.avgPct == null ? '' : b!.avgPct! > c.avgPct ? " and did better than today's calls" : " and did no better than today's calls";
    return `Over ${closed} finished trades the breakout ${b!.avgPct! > 0 ? 'made' : 'lost'} money after costs${against}.`;
  }
}
