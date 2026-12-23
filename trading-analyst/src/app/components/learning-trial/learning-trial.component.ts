import { ChangeDetectionStrategy, Component, DestroyRef, inject, signal } from '@angular/core';
import { DecimalPipe } from '@angular/common';
import { HttpClient } from '@angular/common/http';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { environment } from '../../../environments/environment';

type SideKey = 'MODEL' | 'TODAY';
export interface LearningResult { key: SideKey | 'FUND'; value: number; pct: number; worstFallPct: number; held: number | null; sold: number | null; wonPct: number | null; }
export interface LearningHeld { symbol: string; boughtOn: string; shares: number; entry: number; stop: number; target: number; price: number; resultPct: number; }
export interface LearningSold { symbol: string; boughtOn: string; soldOn: string; entry: number; exit: number; reason: 'TARGET' | 'STOP' | 'TIME'; profit: number; resultPct: number; }
export interface LearningCheck { day: string; calls: number; inUsePct: number; challengerPct: number; adopted: boolean; }
export interface LearningTrial {
  startedOn: string | null; updatedOn: string | null; days: number; enoughDays: number; startMoney: number; todayConfidence: number; problem: string | null;
  results: LearningResult[]; sides: { key: SideKey; holdings: LearningHeld[]; buying: string[]; latest: LearningSold[] }[];
  learning: { trainedOn: string; examples: number; challengerTrainedOn: string | null; nextStepIn: number; lastCalls: number; lastLiked: number; checks: LearningCheck[] } | null;
}

const NAMES = { MODEL: 'Learning model', TODAY: "Today's way", FUND: 'NIFTY 50 fund' };
const REASONS = { TARGET: 'reached its target', STOP: 'hit its stop', TIME: 'closed after 60 days' };

/** A model that learns from the app's own swing calls, next to how the stock bot chooses today. Paper only: no bot uses it. */
@Component({
  selector: 'app-learning-trial',
  imports: [DecimalPipe],
  templateUrl: './learning-trial.component.html',
  styleUrls: ['../paper-trial/paper-trial.component.scss', '../stock-rule-trial/stock-rule-trial.component.scss', './learning-trial.component.scss'],
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class LearningTrialComponent {
  readonly trial = signal<LearningTrial | null>(null);
  readonly state = signal<'loading' | 'ready' | 'error'>('loading');

  constructor() {
    inject(HttpClient).get<{ data: LearningTrial }>(`${environment.apiUrl}/learning-trial`).pipe(takeUntilDestroyed(inject(DestroyRef))).subscribe({
      next: r => { this.trial.set(r?.data ?? null); this.state.set('ready'); },
      error: () => this.state.set('error'),
    });
  }

  name(key: keyof typeof NAMES): string { return NAMES[key]; }
  reason(key: keyof typeof REASONS): string { return REASONS[key]; }
  pct(v: number): string { return `${v >= 0 ? '+' : ''}${v.toFixed(1)}%`; }
  day(iso: string): string { return new Date(`${iso}T00:00:00`).toLocaleDateString('en-IN', { day: 'numeric', month: 'short', year: 'numeric' }); }

  /** What the numbers allow saying so far. */
  verdict(t: LearningTrial): string {
    if (t.days < t.enoughDays) return `Too early to judge: ${t.days} of ${t.enoughDays} trading days so far (about six months are needed).`;
    const of = (key: LearningResult['key']) => t.results.find(r => r.key === key)!.pct;
    const today = of('MODEL') > of('TODAY'), fund = of('MODEL') > of('FUND');
    const did = today && fund ? "better than today's way and a NIFTY 50 fund" : today ? "better than today's way, but no better than a NIFTY 50 fund"
      : fund ? "better than a NIFTY 50 fund, but no better than today's way" : "no better than today's way or a NIFTY 50 fund";
    return `After ${t.days} trading days, the learning model did ${did}.`;
  }

  check(c: LearningCheck): string {
    const how = `its favourites of ${c.calls.toLocaleString('en-IN')} new calls made ${this.pct(c.challengerPct)} a trade, the old version's ${this.pct(c.inUsePct)}`;
    return c.adopted ? `New version took over: ${how}.` : `New version turned down: ${how}.`;
  }
}
