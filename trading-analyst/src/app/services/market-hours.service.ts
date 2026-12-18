import { Injectable, signal, computed, OnDestroy } from '@angular/core';

/** NSE cash market: 09:15 to 15:30 IST, Monday to Friday. India has no daylight saving. */
const IST_OFFSET_MIN = 330;
const OPEN_MIN  = 9 * 60 + 15;
const CLOSE_MIN = 15 * 60 + 30;
const DAY_NAMES = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'];

export interface NseStatus {
  open: boolean;
  /** Short chip text, e.g. "NSE open · closes 3:30 PM" or "NSE closed · opens Mon 9:15 AM". */
  label: string;
  /** Why it is closed: "weekend", "after hours", "before open" or "holiday". Empty while open. */
  reason: '' | 'weekend' | 'after hours' | 'before open' | 'holiday';
  /** Next opening time (a weekday at 9:15 IST). Holidays ahead are not known, so it can be a day early. */
  nextOpen: Date | null;
}

/** The wall-clock parts of a moment in India time, whatever the device's own time zone. */
export function istParts(d: Date): { day: number; minutes: number; dateKey: string } {
  const ist = new Date(d.getTime() + IST_OFFSET_MIN * 60_000);
  return {
    day: ist.getUTCDay(),
    minutes: ist.getUTCHours() * 60 + ist.getUTCMinutes(),
    dateKey: ist.toISOString().slice(0, 10),
  };
}

/** The moment it is 09:15 IST on the given IST calendar day offset from `d`. */
function istOpenOn(d: Date, addDays: number): Date {
  const ist = new Date(d.getTime() + IST_OFFSET_MIN * 60_000);
  const day = Date.UTC(ist.getUTCFullYear(), ist.getUTCMonth(), ist.getUTCDate() + addDays, 9, 15);
  return new Date(day - IST_OFFSET_MIN * 60_000);
}

function fmtTime(min: number): string {
  const h = Math.floor(min / 60), m = min % 60;
  const h12 = ((h + 11) % 12) + 1;
  return `${h12}:${String(m).padStart(2, '0')} ${h < 12 ? 'AM' : 'PM'}`;
}

/**
 * Works out whether NSE is trading at `now`.
 *
 * `lastTradeSec` is the time of the latest NIFTY trade from a fresh quote, if one came in.
 * During trading hours on a weekday, a last trade from an earlier day means no trading today:
 * an exchange holiday. A missing quote proves nothing (the data source may just be down), so
 * then the clock alone decides.
 */
export function nseStatus(now: Date, lastTradeSec?: number | null): NseStatus {
  const { day, minutes, dateKey } = istParts(now);
  const weekday = day >= 1 && day <= 5;
  const inHours = weekday && minutes >= OPEN_MIN && minutes < CLOSE_MIN;
  // Allow the first few minutes after 9:15 for the first trade to show up in the feed.
  const holiday = inHours && minutes >= OPEN_MIN + 10 && lastTradeSec != null
    && istParts(new Date(lastTradeSec * 1000)).dateKey !== dateKey;

  if (inHours && !holiday) {
    return { open: true, label: `NSE open · closes ${fmtTime(CLOSE_MIN)}`, reason: '', nextOpen: null };
  }

  // Next weekday 09:15 at or after now; today counts only if it is a weekday before the open.
  let add = (weekday && minutes < OPEN_MIN) ? 0 : 1;
  while (true) {
    const d = (day + add) % 7;
    if (d >= 1 && d <= 5) break;
    add++;
  }
  const nextOpen = istOpenOn(now, add);
  const when = add === 0 ? 'today' : add === 1 ? 'tomorrow' : DAY_NAMES[(day + add) % 7];
  const reason: NseStatus['reason'] = holiday ? 'holiday' : !weekday ? 'weekend' : minutes < OPEN_MIN ? 'before open' : 'after hours';
  return { open: false, label: `NSE closed · opens ${when} ${fmtTime(OPEN_MIN)}`, reason, nextOpen };
}

/** Keeps the NSE open/closed status current for the screens that need it. */
@Injectable({ providedIn: 'root' })
export class MarketHoursService implements OnDestroy {
  private readonly now = signal(new Date());
  private readonly lastTrade = signal<number | null>(null);
  private readonly timer = setInterval(() => this.now.set(new Date()), 30_000);

  readonly nse = computed(() => nseStatus(this.now(), this.lastTrade()));

  /** Feed in NIFTY's latest trade time (seconds) whenever a fresh quote arrives. */
  noteLastTrade(sec: number | null | undefined) {
    if (sec) this.lastTrade.set(sec);
    this.now.set(new Date());
  }

  ngOnDestroy() { clearInterval(this.timer); }
}
