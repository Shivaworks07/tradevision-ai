import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { PaperTrial, PaperTrialComponent } from './paper-trial.component';
import { CurrencyService } from '../../services/currency.service';

describe('PaperTrialComponent', () => {
  function create(answer: Partial<PaperTrial> | 'fail') {
    TestBed.configureTestingModule({
      imports: [PaperTrialComponent],
      providers: [provideHttpClient(), provideHttpClientTesting(), { provide: CurrencyService, useValue: { formatPrice: (p: number) => `₹${p * 90}` } }],
    });
    const f = TestBed.createComponent(PaperTrialComponent);
    const req = TestBed.inject(HttpTestingController).expectOne(r => r.url.endsWith('/paper-trial'));
    if (answer === 'fail') req.flush('', { status: 500, statusText: 'x' });
    else req.flush({ data: { startedAt: 1_798_000_000_000, updatedAt: 1_798_100_000_000, coins: 16, enoughTrades: 200, costPct: 0.3, holdingPct: -4.2, rules: [], open: [], latest: [], ...answer } });
    f.detectChanges();
    return (f.nativeElement as HTMLElement).textContent!.replace(/\s+/g, ' ');
  }
  const rules = (closed: number, avg: number | null) => [
    { rule: 'BREAKOUT' as const, closed, winPct: avg == null ? null : 35, avgPct: avg, open: 1 },
    { rule: 'CALLS' as const, closed: 400, winPct: 38, avgPct: -0.41, open: 5 }];

  it('says it is too early until enough trades have finished, and shows prices in the chosen currency', () => {
    const text = create({ rules: rules(12, 1.5), open: [{ symbol: 'ETHUSDT', time: 1_798_000_000_000, entry: 10, stop: 9, price: 11, resultPct: 9.7 }] });
    expect(text).toContain('Too early to judge: 12 of 200');
    expect(text).toContain('Paper only');
    expect(text).toContain('ETH');
    expect(text).toContain('₹900');
    expect(text).toContain('+9.70%');
    expect(text).toContain('holding the same coins since the start: -4.20%');
  });

  it('gives a plain verdict once there are enough', () => {
    expect(create({ rules: rules(250, 0.2) })).toContain("made money after costs and did better than today's calls");
  });

  it('says so when the breakout loses', () => {
    expect(create({ rules: rules(250, -0.6) })).toContain("lost money after costs and did no better than today's calls");
  });

  it('explains an empty trial and a failed load', () => {
    expect(create({ startedAt: null })).toContain('starts a few minutes after');
    TestBed.resetTestingModule();
    expect(create('fail')).toContain("couldn't be loaded");
  });
});
