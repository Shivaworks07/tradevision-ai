import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { StockRuleResult, StockRuleTrial, StockRuleTrialComponent } from './stock-rule-trial.component';

describe('StockRuleTrialComponent', () => {
  function create(answer: Partial<StockRuleTrial> | 'fail') {
    TestBed.configureTestingModule({ imports: [StockRuleTrialComponent], providers: [provideHttpClient(), provideHttpClientTesting()] });
    const f = TestBed.createComponent(StockRuleTrialComponent);
    const req = TestBed.inject(HttpTestingController).expectOne(r => r.url.endsWith('/stock-rule-trial'));
    if (answer === 'fail') req.flush('', { status: 500, statusText: 'x' });
    else req.flush({ data: { startedOn: '2026-12-23', updatedOn: '2027-01-15', days: 16, enoughDays: 125, nextPickIn: 4, startMoney: 250000, problem: null, results: results(5, 3, 1), rules: [], ...answer } });
    f.detectChanges();
    return (f.nativeElement as HTMLElement).textContent!.replace(/\s+/g, ' ');
  }
  const results = (winners: number, model: number, fund: number): StockRuleResult[] =>
    (['WINNERS', 'MODEL', 'FUND', 'AVERAGE'] as const).map((key, i) => ({ key, value: 250000, pct: [winners, model, fund, 0][i], worstFallPct: -2.5, held: i < 2 ? 20 : null, sold: i < 2 ? 0 : null, wonPct: null }));

  it('says it is too early, and lists what is held, being bought and sold', () => {
    const text = create({ rules: [{ key: 'WINNERS', buying: ['TCS'], latest: [{ symbol: 'INFY', boughtOn: '2026-12-24', soldOn: '2027-01-14', entry: 100, exit: 90, profit: -1290.4, resultPct: -10.3 }],
      holdings: [{ symbol: 'BSE', boughtOn: '2026-12-24', shares: 4, entry: 2500, price: 2750, resultPct: 9.7, leaving: true }] }] });
    expect(text).toContain('Too early to judge: 16 of 125');
    expect(text).toContain('Paper only');
    expect(text).toContain('Next picks in 4 trading days');
    expect(text).toContain('Buying at the next open: TCS');
    expect(text).toContain('selling at the next open');
    expect(text).toContain('₹2,750.00');
    expect(text).toContain('+9.7%');
    expect(text).toContain('-₹1,290');
  });

  it('compares with the fund once there is enough', () => {
    expect(create({ days: 130, results: results(9, 8, 4) })).toContain('both rules did better than simply holding a NIFTY 50 fund');
    TestBed.resetTestingModule();
    expect(create({ days: 130, results: results(2, 8, 4) })).toContain('only "Trained model" did better');
    TestBed.resetTestingModule();
    expect(create({ days: 130, results: results(2, 1, 4) })).toContain('neither rule did better');
  });

  it('explains an empty trial, a price-file problem and a failed load', () => {
    const text = create({ startedOn: null, problem: "NSE's price file could not be read." });
    expect(text).toContain('first picks are made after the market closes');
    expect(text).toContain('could not be read');
    TestBed.resetTestingModule();
    expect(create('fail')).toContain("couldn't be loaded");
  });
});
