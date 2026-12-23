import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { LearningResult, LearningTrial, LearningTrialComponent } from './learning-trial.component';

describe('LearningTrialComponent', () => {
  function create(answer: Partial<LearningTrial> | 'fail') {
    TestBed.configureTestingModule({ imports: [LearningTrialComponent], providers: [provideHttpClient(), provideHttpClientTesting()] });
    const f = TestBed.createComponent(LearningTrialComponent);
    const req = TestBed.inject(HttpTestingController).expectOne(r => r.url.endsWith('/learning-trial'));
    if (answer === 'fail') req.flush('', { status: 500, statusText: 'x' });
    else req.flush({ data: { startedOn: '2026-12-23', updatedOn: '2027-01-15', days: 16, enoughDays: 125, startMoney: 250000, todayConfidence: 70, problem: null, results: results(5, 3, 1), sides: [],
      learning: { trainedOn: '2026-12-23', examples: 71234, challengerTrainedOn: null, nextStepIn: 47, lastCalls: 60, lastLiked: 4, checks: [] }, ...answer } });
    f.detectChanges();
    return (f.nativeElement as HTMLElement).textContent!.replace(/\s+/g, ' ');
  }
  const results = (model: number, today: number, fund: number): LearningResult[] =>
    (['MODEL', 'TODAY', 'FUND'] as const).map((key, i) => ({ key, value: 250000, pct: [model, today, fund][i], worstFallPct: -2.5, held: i < 2 ? 3 : null, sold: i < 2 ? 0 : null, wonPct: null }));

  it('says it is too early, and shows holdings, orders, sales and what it learned from', () => {
    const text = create({ sides: [{ key: 'MODEL', buying: ['TCS'], latest: [{ symbol: 'INFY', boughtOn: '2026-12-24', soldOn: '2027-01-14', entry: 100, exit: 90, reason: 'STOP', profit: -1290.4, resultPct: -10.3 }],
      holdings: [{ symbol: 'BSE', boughtOn: '2026-12-24', shares: 4, entry: 2500, stop: 2400, target: 2650, price: 2600, resultPct: 3.4 }] }] });
    expect(text).toContain('Too early to judge: 16 of 125');
    expect(text).toContain('Paper only');
    expect(text).toContain('Buying at the next open: TCS');
    expect(text).toContain('hit its stop');
    expect(text).toContain('₹2,650.00');
    expect(text).toContain('71,234 finished calls');
    expect(text).toContain('liked 4 of 60 buy calls');
    expect(text).toContain('trains a new version in 47 trading days');
  });

  it('reports each comparison of versions', () => {
    const check = { day: '2027-09-01', calls: 4200, inUsePct: 0.8, challengerPct: 1.6 };
    const learning = { trainedOn: '2027-03-01', examples: 80000, challengerTrainedOn: '2027-09-01', nextStepIn: 125, lastCalls: 60, lastLiked: 4 };
    expect(create({ learning: { ...learning, checks: [{ ...check, adopted: true }] } })).toContain("New version took over: its favourites of 4,200 new calls made +1.6% a trade, the old version's +0.8%");
    TestBed.resetTestingModule();
    expect(create({ learning: { ...learning, checks: [{ ...check, challengerPct: -1, adopted: false }] } })).toContain('New version turned down');
  });

  it('compares once there is enough', () => {
    const cases: [number, number, number, string][] = [[9, 2, 4, "better than today's way and a NIFTY 50 fund"], [3, 2, 4, 'no better than a NIFTY 50 fund'],
      [5, 7, 4, "no better than today's way."], [1, 2, 4, "no better than today's way or a NIFTY 50 fund"]];
    for (const [m, t, f, expected] of cases) {
      expect(create({ days: 130, results: results(m, t, f) })).toContain(expected);
      TestBed.resetTestingModule();
    }
  });

  it('explains an empty trial, a price problem and a failed load', () => {
    const text = create({ startedOn: null, learning: null, problem: "Today's prices could not be read." });
    expect(text).toContain('first calls are scored after the market closes');
    expect(text).toContain('could not be read');
    TestBed.resetTestingModule();
    expect(create('fail')).toContain("couldn't be loaded");
  });
});
