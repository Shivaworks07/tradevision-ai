import { Injectable, inject, signal } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Observable, Subscription, interval, of } from 'rxjs';
import { catchError, map, startWith, switchMap, tap } from 'rxjs/operators';
import { environment } from '../../environments/environment';
import { NotificationService } from './notification.service';
import { PwaService } from './pwa.service';

export type AlertMarket = 'STOCK' | 'CRYPTO';
export type AlertCondition = 'ABOVE' | 'BELOW';

export interface PriceAlert {
  id: string;
  market: AlertMarket;
  /** NSE symbol ("RELIANCE") or Binance pair ("BTCUSDT"). */
  symbol: string;
  name: string;
  condition: AlertCondition;
  price: number;
  note?: string | null;
  priceAtCreate?: number | null;
  active: boolean;
  createdAt: string;
  triggeredAt?: string | null;
  triggeredPrice?: number | null;
}

export interface NewPriceAlert {
  market: AlertMarket;
  symbol: string;
  name?: string;
  condition: AlertCondition;
  price: number;
  note?: string;
}

const SEEN_KEY = 'tv_price_alerts_seen';
const POLL_MS = 60_000;

/**
 * The user's price alerts. The server checks them (every 30 s, also with the app closed) and
 * pushes to devices that turned alerts on; while the app is open this also polls once a minute,
 * so a fired alert shows in the bell on every device.
 */
@Injectable({ providedIn: 'root' })
export class PriceAlertService {
  private http = inject(HttpClient);
  private notif = inject(NotificationService);
  private pwa = inject(PwaService);
  private readonly API = `${environment.apiUrl}/price-alerts`;
  private poll?: Subscription;

  readonly alerts = signal<PriceAlert[]>([]);

  list(): Observable<PriceAlert[]> {
    return this.http.get<any>(this.API).pipe(
      map(r => (Array.isArray(r?.data) ? r.data : []) as PriceAlert[]),
      tap(list => { this.alerts.set(list); this.announceNew(list); }));
  }

  create(a: NewPriceAlert): Observable<PriceAlert> {
    return this.http.post<any>(this.API, a).pipe(
      map(r => r.data as PriceAlert),
      tap(saved => this.alerts.update(l => [saved, ...l])));
  }

  delete(id: string): Observable<unknown> {
    return this.http.delete(`${this.API}/${encodeURIComponent(id)}`).pipe(
      tap(() => this.alerts.update(l => l.filter(a => a.id !== id))));
  }

  start() {
    if (this.poll) return;
    this.poll = interval(POLL_MS).pipe(startWith(0), switchMap(() => this.list().pipe(catchError(() => of([])))))
      .subscribe();
  }

  stop() { this.poll?.unsubscribe(); this.poll = undefined; }

  /**
   * Puts alerts that fired since the last look into the bell, once each. The first load on a
   * device only remembers them, so old alerts don't arrive all at once.
   */
  private announceNew(list: PriceAlert[]) {
    const fired = list.filter(a => !a.active && a.triggeredAt);
    let seen: string[] | null = null;
    try { seen = JSON.parse(localStorage.getItem(SEEN_KEY) || 'null'); } catch {}
    const seenSet = new Set(Array.isArray(seen) ? seen : []);
    if (seen !== null) {
      // With push on, the system already showed it: only add it to the bell.
      const pushOn = this.pwa.pushState() === 'on';
      for (const a of fired.filter(x => !seenSet.has(x.id))) {
        const title = `🔔 ${a.name} is ${a.condition === 'ABOVE' ? 'above' : 'below'} ${formatAlertPrice(a.market, a.price)}`;
        const body = `Now ${formatAlertPrice(a.market, a.triggeredPrice ?? a.price)}${a.note ? ' · ' + a.note : ''}`;
        const alert = {
          symbol: a.market === 'CRYPTO' ? a.symbol.replace(/USDT$/, '') : a.symbol,
          signal: a.condition === 'ABOVE' ? 'ABOVE' : 'BELOW',
          direction: a.condition === 'ABOVE' ? 'LONG' : 'SHORT',
          confidence: 0, price: a.triggeredPrice ?? a.price, market: a.market,
          timestamp: Date.parse(a.triggeredAt!) || Date.now(),
          kind: 'price' as const,
          note: `${a.condition === 'ABOVE' ? 'Above' : 'Below'} ${formatAlertPrice(a.market, a.price)}${a.note ? ' · ' + a.note : ''}`,
        };
        if (pushOn) this.notif.addToHistory(alert);
        else this.notif.notifyPriceAlert(alert, title, body);
      }
    }
    try { localStorage.setItem(SEEN_KEY, JSON.stringify(fired.map(a => a.id).slice(0, 200))); } catch {}
  }
}

/** "₹1,520.5" or "$0.5123" with sensible decimals. */
export function formatAlertPrice(market: AlertMarket | string, v: number): string {
  if (v == null || !isFinite(v)) return '—';
  const digits = v >= 100 ? 2 : v >= 1 ? 4 : 8;
  return market === 'STOCK'
    ? '₹' + v.toLocaleString('en-IN', { maximumFractionDigits: digits })
    : '$' + v.toLocaleString('en-US', { maximumFractionDigits: digits });
}
