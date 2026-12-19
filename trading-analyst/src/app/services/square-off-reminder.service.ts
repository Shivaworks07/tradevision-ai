import { Injectable, inject, signal } from '@angular/core';
import { Subscription, interval, firstValueFrom } from 'rxjs';
import { TradeHistoryService } from './trade-history.service';
import { istParts, nseStatus } from './market-hours.service';
import { serverTime } from '../shared/format';
import { NotificationService } from './notification.service';

/** Angel One closes open intraday (MIS) cash-segment positions itself at 3:15 PM IST. */
export const SQUARE_OFF_MIN = 15 * 60 + 15;
/** The reminder comes 15 minutes before, at 3:00 PM IST. */
export const REMIND_FROM_MIN = 15 * 60;
const SESSION_END_MIN = 15 * 60 + 30;
const STORE_KEY = 'tv_squareoff_reminded_v1';
const CHECK_EVERY_MS = 60_000;
const INTRADAY_TIMEFRAMES = new Set(['1m', '5m', '15m', '30m', '1h', '60m']);

/**
 * Reminds the user at 3:00 PM IST to close intraday stock trades themselves before the broker
 * squares them off at 3:15 PM. It looks for intraday stock calls they saved today that haven't
 * reached a target or the stop, and raises one browser notification a day when there are any.
 *
 * The stock bot buys for delivery (CNC), so its own trades aren't squared off and aren't counted.
 */
@Injectable({ providedIn: 'root' })
export class SquareOffReminderService {
  private history = inject(TradeHistoryService);
  private notif   = inject(NotificationService);

  /** Intraday stock calls saved today and still open, as of the last look after 3:00 PM. */
  readonly openIntraday = signal<string[]>([]);

  private timer?: Subscription;
  private checking = false;

  start() {
    this.stop();
    void this.check();
    this.timer = interval(CHECK_EVERY_MS).subscribe(() => void this.check());
  }

  stop() { this.timer?.unsubscribe(); this.timer = undefined; }

  /** True from 3:00 PM until the close on a trading day: the stocks page shows its banner then. */
  inWindow(now: Date = new Date()): boolean {
    const m = istParts(now).minutes;
    return nseStatus(now).open && m >= REMIND_FROM_MIN && m < SESSION_END_MIN;
  }

  /** Minutes left until the square-off, or 0 once it has passed. */
  minutesLeft(now: Date = new Date()): number {
    return Math.max(0, SQUARE_OFF_MIN - istParts(now).minutes);
  }

  async check(now: Date = new Date()): Promise<void> {
    if (this.checking || !this.inWindow(now)) return;
    const today = istParts(now).dateKey;
    this.checking = true;
    try {
      const r: any = await firstValueFrom(this.history.getRecentCalls(100));
      const open = openIntradayToday(r?.data || [], today);
      this.openIntraday.set(open);
      const remindedOn = safeGet(STORE_KEY);
      if (open.length && remindedOn !== today && istParts(now).minutes < SQUARE_OFF_MIN) {
        safeSet(STORE_KEY, today);
        const left = this.minutesLeft(now);
        this.notif.notifyReminder(
          `⏰ Close intraday trades by 3:15 PM`,
          `Still open: ${open.slice(0, 6).join(', ')}${open.length > 6 ? ` and ${open.length - 6} more` : ''}. `
            + `Angel One squares off intraday stock positions at 3:15 PM, ${left} min from now.`,
          'tradevision-square-off');
      }
    } catch { /* no calls this time; the next minute tries again */ }
    finally { this.checking = false; }
  }
}

/** Symbols of the intraday NSE calls saved on `today` (an IST date) that are still pending. */
export function openIntradayToday(calls: any[], today: string): string[] {
  const out = new Set<string>();
  for (const c of calls || []) {
    if (!c || c.market !== 'STOCK' || !INTRADAY_TIMEFRAMES.has(String(c.timeframe || '').toLowerCase())) continue;
    if (c.direction !== 'LONG' && c.direction !== 'SHORT') continue;
    const result = c.result || c.outcome?.result || 'PENDING';
    if (result !== 'PENDING') continue;
    const at = serverTime(c.calledAt);
    if (!at || istParts(new Date(at)).dateKey !== today) continue;
    out.add(String(c.symbol).replace(/\.NS$/, ''));
  }
  return [...out];
}

function safeGet(k: string): string | null { try { return localStorage.getItem(k); } catch { return null; } }
function safeSet(k: string, v: string) { try { localStorage.setItem(k, v); } catch { /* not kept */ } }
