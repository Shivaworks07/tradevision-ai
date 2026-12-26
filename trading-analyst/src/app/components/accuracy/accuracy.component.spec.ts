import { TestBed } from '@angular/core/testing';
import { of } from 'rxjs';
import { AccuracyComponent } from './accuracy.component';
import { AuthService } from '../../services/auth.service';
import { TradeHistoryService } from '../../services/trade-history.service';

describe('AccuracyComponent', () => {
  const ago = (days: number) => new Date(Date.now() - days * 86400000).toISOString();

  it('counts every finished call the server lists, however many there are', () => {
    const calls = [
      { symbol: 'BTCUSDT', signal: 'BUY', calledAt: ago(0.1), result: 'PENDING', pnlPct: null, pnlR: null },
      { symbol: 'BTCUSDT', signal: 'BUY', calledAt: ago(0.2), result: 'HIT_SL', pnlPct: -1, pnlR: -1 },
      ...Array.from({ length: 150 }, () => ({ symbol: 'ETHUSDT', signal: 'BUY', calledAt: ago(120), result: 'HIT_T1', pnlPct: 2, pnlR: 1.5 })),
    ];
    const history = { getResults: () => of({ data: calls }), getHistory: () => of({ data: { items: [], total: 153 } }) };
    TestBed.configureTestingModule({ providers: [{ provide: AuthService, useValue: { isLoggedIn: true } }, { provide: TradeHistoryService, useValue: history }] });
    const c = TestBed.runInInjectionContext(() => new AccuracyComponent());

    c.ngOnInit();

    const by = (label: string) => c.periods.find(p => p.label === label)!;
    expect(by('Today').total).toBe(1);
    expect(by('Today').losses).toBe(1);
    expect(by('90 Days').total).toBe(1);
    expect(c.allTimeStats!.total).toBe(151);
    expect(c.allTimeStats!.wins).toBe(150);
    expect(c.loading).toBeFalse();
  });
});
