import { nseStatus } from './market-hours.service';

/** A moment given as India wall-clock time. */
const ist = (iso: string) => new Date(iso + '+05:30');
const sec = (d: Date) => Math.floor(d.getTime() / 1000);

describe('nseStatus', () => {
  // 2026-12-14 is a Monday.
  it('is open on a weekday between 9:15 and 3:30 IST', () => {
    const s = nseStatus(ist('2026-12-14T10:00:00'));
    expect(s.open).toBeTrue();
    expect(s.label).toBe('NSE open · closes 3:30 PM');
  });

  it('is closed before the open and says it opens today', () => {
    const s = nseStatus(ist('2026-12-14T08:00:00'));
    expect(s.open).toBeFalse();
    expect(s.reason).toBe('before open');
    expect(s.label).toBe('NSE closed · opens today 9:15 AM');
    expect(s.nextOpen!.getTime()).toBe(ist('2026-12-14T09:15:00').getTime());
  });

  it('is closed at 3:30 and opens tomorrow', () => {
    const s = nseStatus(ist('2026-12-14T15:30:00'));
    expect(s.open).toBeFalse();
    expect(s.reason).toBe('after hours');
    expect(s.label).toBe('NSE closed · opens tomorrow 9:15 AM');
  });

  it('skips the weekend: Friday evening and Saturday open on Monday', () => {
    expect(nseStatus(ist('2026-12-18T18:00:00')).label).toBe('NSE closed · opens Mon 9:15 AM');
    const sat = nseStatus(ist('2026-12-19T11:00:00'));
    expect(sat.reason).toBe('weekend');
    expect(sat.label).toBe('NSE closed · opens Mon 9:15 AM');
    expect(sat.nextOpen!.getTime()).toBe(ist('2026-12-21T09:15:00').getTime());
    expect(nseStatus(ist('2026-12-20T23:00:00')).label).toBe('NSE closed · opens tomorrow 9:15 AM');
  });

  it('works out India time whatever the clock zone (UTC late evening is next morning in India)', () => {
    expect(nseStatus(new Date('2026-12-14T04:00:00Z')).open).toBeTrue(); // 09:30 IST
    expect(nseStatus(new Date('2026-12-14T03:30:00Z')).open).toBeFalse(); // 09:00 IST
  });

  it('treats a weekday with no trade today as a holiday, once the feed has had time to update', () => {
    const now = ist('2026-12-14T11:00:00');
    const lastFriday = sec(ist('2026-12-11T15:29:00'));
    const holiday = nseStatus(now, lastFriday);
    expect(holiday.open).toBeFalse();
    expect(holiday.reason).toBe('holiday');
    expect(holiday.label).toBe('NSE closed · opens tomorrow 9:15 AM');
    // A trade from today means it is open; no quote at all proves nothing.
    expect(nseStatus(now, sec(ist('2026-12-14T10:59:00'))).open).toBeTrue();
    expect(nseStatus(now, null).open).toBeTrue();
    // In the first minutes after 9:15 yesterday's trade is still the newest one.
    expect(nseStatus(ist('2026-12-14T09:17:00'), lastFriday).open).toBeTrue();
  });
});
