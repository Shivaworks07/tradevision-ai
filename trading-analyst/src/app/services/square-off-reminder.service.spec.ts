import { TestBed } from '@angular/core/testing';
import { of } from 'rxjs';
import { SquareOffReminderService, openIntradayToday } from './square-off-reminder.service';
import { TradeHistoryService } from './trade-history.service';
import { NotificationService } from './notification.service';

/** A moment in IST on Monday 2026-12-21, a trading day. */
const ist = (h: number, m: number, day = 21) => new Date(Date.UTC(2026, 11, day, h, m) - 330 * 60_000);
/** calledAt as the server sends it: UTC without a zone. */
const utc = (d: Date) => d.toISOString().slice(0, 19);
const call = (over: any = {}) => ({ symbol: 'INFY', market: 'STOCK', timeframe: '15m', direction: 'LONG',
  result: 'PENDING', calledAt: utc(ist(10, 5)), ...over });

describe('openIntradayToday', () => {
  it("lists today's open intraday stock calls, once each", () => {
    expect(openIntradayToday([call(), call(), call({ symbol: 'TCS.NS', timeframe: '5m', direction: 'SHORT' })], '2026-12-21'))
      .toEqual(['INFY', 'TCS']);
  });

  it('leaves out swing, crypto, finished, WAIT and earlier-day calls', () => {
    expect(openIntradayToday([
      call({ timeframe: '1D' }), call({ market: 'CRYPTO' }), call({ result: 'HIT_T1' }),
      call({ result: undefined, outcome: { result: 'HIT_SL' } }), call({ direction: 'WAIT' }),
      call({ calledAt: utc(ist(14, 0, 18)) }),
    ], '2026-12-21')).toEqual([]);
  });

  it('reads the IST day of a call saved just after midnight IST, which is the day before in UTC', () => {
    expect(openIntradayToday([call({ calledAt: utc(ist(0, 30)) })], '2026-12-21')).toEqual(['INFY']);
  });
});

describe('SquareOffReminderService', () => {
  let reminders: { title: string; body: string }[];
  let calls: any[];

  beforeEach(() => {
    localStorage.removeItem('tv_squareoff_reminded_v1');
    reminders = []; calls = [call()];
    TestBed.configureTestingModule({
      providers: [
        { provide: TradeHistoryService, useValue: { getRecentCalls: () => of({ data: calls }) } },
        { provide: NotificationService, useValue: { notifyReminder: (title: string, body: string) => reminders.push({ title, body }) } },
      ],
    });
  });
  afterEach(() => localStorage.removeItem('tv_squareoff_reminded_v1'));

  it('reminds once at 3:00 PM when an intraday call is still open', async () => {
    const svc = TestBed.inject(SquareOffReminderService);
    await svc.check(ist(14, 59));
    expect(reminders.length).toBe(0);
    await svc.check(ist(15, 0));
    expect(reminders.length).toBe(1);
    expect(reminders[0].body).toContain('INFY');
    expect(reminders[0].body).toContain('15 min');
    await svc.check(ist(15, 5));
    expect(reminders.length).toBe(1);
    expect(svc.openIntraday()).toEqual(['INFY']);
  });

  it('stays quiet with nothing open, after 3:15 PM, and on a weekend', async () => {
    const svc = TestBed.inject(SquareOffReminderService);
    calls = [];
    await svc.check(ist(15, 1));
    calls = [call()];
    await svc.check(ist(15, 16));
    await svc.check(ist(15, 5, 26));
    expect(reminders.length).toBe(0);
  });

  it('counts the minutes to the square-off', () => {
    const svc = TestBed.inject(SquareOffReminderService);
    expect(svc.minutesLeft(ist(15, 3))).toBe(12);
    expect(svc.minutesLeft(ist(15, 20))).toBe(0);
    expect(svc.inWindow(ist(15, 0))).toBeTrue();
    expect(svc.inWindow(ist(14, 59))).toBeFalse();
  });
});
