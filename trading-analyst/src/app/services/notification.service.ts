import { Injectable, signal } from '@angular/core';

export interface TradeAlert {
  symbol:     string;
  signal:     string;
  direction:  string;
  confidence: number;
  price:      number;
  market?:    string;
  prevSignal?: string;
  timestamp:  number;
  /** 'price' for a price level the user set; absent for a call change. */
  kind?:      'price';
  /** For a price alert: "Above ₹1,500 · breakout". */
  note?:      string;
}

export interface NotificationPrefs {
  enabled:          boolean;  // master switch
  minConfidence:    number;   // 0-100, only alert above this
  directions:       ('LONG' | 'SHORT')[];   // BUY only, SELL only, or both
  markets:          ('CRYPTO' | 'STOCK' | 'FOREX')[];
  signalTypes:      string[]; // STRONG BUY, BUY, STRONG SELL, SELL, or all
  onlyOnChange:     boolean;  // only when signal changes, not every refresh
}

const PREFS_KEY = 'tv_notif_prefs';
const HISTORY_KEY = 'tv_alert_history';
const HISTORY_MAX = 50;

const DEFAULT_PREFS: NotificationPrefs = {
  enabled:       true,
  minConfidence: 65,
  directions:    ['LONG','SHORT'],
  // Forex is hidden for now; add 'FOREX' back with the Forex tab.
  markets:       ['CRYPTO','STOCK'],
  signalTypes:   ['STRONG BUY','BUY','STRONG SELL','SELL'],
  onlyOnChange:  true,
};

@Injectable({ providedIn: 'root' })
export class NotificationService {

  // ── Preferences (reactive signal) ────────────────────────
  readonly prefs = signal<NotificationPrefs>(this.loadPrefs());

  private loadPrefs(): NotificationPrefs {
    try {
      const stored = localStorage.getItem(PREFS_KEY);
      return stored ? { ...DEFAULT_PREFS, ...JSON.parse(stored) } : { ...DEFAULT_PREFS };
    } catch { return { ...DEFAULT_PREFS }; }
  }

  savePrefs(p: Partial<NotificationPrefs>) {
    const updated = { ...this.prefs(), ...p };
    this.prefs.set(updated);
    try { localStorage.setItem(PREFS_KEY, JSON.stringify(updated)); } catch {}
  }

  resetPrefs() { this.savePrefs(DEFAULT_PREFS); }

  // ── Permission ────────────────────────────────────────────
  async requestPermission(): Promise<boolean> {
    if (!('Notification' in window)) return false;
    if (Notification.permission === 'granted') return true;
    if (Notification.permission === 'denied')  return false;
    return (await Notification.requestPermission()) === 'granted';
  }

  get isPermitted(): boolean {
    return typeof Notification !== 'undefined' && Notification.permission === 'granted';
  }

  // ── History ───────────────────────────────────────────────
  // Kept in localStorage so a reload, or coming back to a minimized tab, still shows them.
  private history: TradeAlert[] = this.loadHistory();
  getHistory(): TradeAlert[] { return this.history; }
  clearHistory() { this.history = []; this.saveHistory(); }

  private loadHistory(): TradeAlert[] {
    try {
      const saved = JSON.parse(localStorage.getItem(HISTORY_KEY) || '[]');
      return Array.isArray(saved)
        ? saved.filter(a => a && typeof a.symbol === 'string' && typeof a.timestamp === 'number').slice(0, HISTORY_MAX)
        : [];
    } catch { return []; }
  }
  private saveHistory() {
    try { localStorage.setItem(HISTORY_KEY, JSON.stringify(this.history)); } catch {}
  }

  // ── Core notify — checks all preferences before firing ────
  notify(alert: TradeAlert): void {
    const p = this.prefs();

    // Check master switch
    if (!p.enabled) return;

    // Check min confidence
    if (alert.confidence < p.minConfidence) return;

    // Check direction filter
    const dir = alert.direction as 'LONG' | 'SHORT';
    if (!p.directions.includes(dir)) return;

    // Check market filter
    if (alert.market && !p.markets.includes(alert.market as any)) return;

    // Check signal type filter
    if (p.signalTypes.length && !p.signalTypes.includes(alert.signal)) return;

    // Store in history regardless of browser permission
    this.history.unshift(alert);
    if (this.history.length > HISTORY_MAX) this.history.length = HISTORY_MAX;
    this.saveHistory();

    // Browser push notification
    if (!this.isPermitted) return;
    const icon  = dir === 'LONG' ? '📈' : '📉';
    const title = `${icon} ${alert.signal} — ${alert.symbol}`;
    const body  = [
      alert.prevSignal ? `Was ${alert.prevSignal}, now ${alert.signal}` : '',
      `Confidence ${alert.confidence}%`,
      alertPrice(alert),
      alert.market === 'STOCK' ? 'NSE' : alert.market === 'CRYPTO' ? 'Crypto' : '',
    ].filter(Boolean).join(' · ');

    // One notification per symbol: a newer change replaces the older one and sounds again.
    this.show(title, {
      body, tag: `tradevision-${alert.symbol}`, renotify: true,
      requireInteraction: alert.confidence >= 85,
      data: { url: alertUrl(alert) },
    } as NotificationOptions, document.visibilityState === 'visible');
  }

  /** A price level the user set was reached (the server checked it). Always kept in the bell. */
  notifyPriceAlert(alert: TradeAlert, title: string, body: string): void {
    this.addToHistory(alert);
    if (!this.prefs().enabled || !this.isPermitted) return;
    this.show(title, { body, tag: `tradevision-price-${alert.symbol}`, renotify: true, data: { url: alertUrl(alert) } } as NotificationOptions, false);
  }

  /** Into the bell only, with no pop-up (the system already showed a pushed one). */
  addToHistory(alert: TradeAlert): void {
    this.history.unshift(alert);
    if (this.history.length > HISTORY_MAX) this.history.length = HISTORY_MAX;
    this.saveHistory();
  }

  /**
   * Shows a system notification. Through the service worker when there is one: Chrome on Android
   * refuses `new Notification()` and only shows ones a service worker makes. `autoClose`: while
   * the app is on screen the bell already shows it, so the pop-up goes after 12 s; in the
   * background it stays in the notification centre until the user sees it.
   */
  private show(title: string, opts: NotificationOptions, autoClose: boolean): void {
    const options = { icon: '/assets/icon-192.png', badge: '/assets/icon-192.png', ...opts };
    const sw = typeof navigator !== 'undefined' && 'serviceWorker' in navigator ? navigator.serviceWorker : null;
    const fallback = () => {
      try {
        const n = new Notification(title, options);
        n.onclick = () => { window.focus(); n.close(); };
        if (autoClose) setTimeout(() => n.close(), 12000);
      } catch {}
    };
    if (!sw?.controller) { fallback(); return; }
    sw.ready.then(reg => reg.showNotification(title, options).then(() => {
      if (!autoClose || !options.tag) return;
      setTimeout(() => reg.getNotifications({ tag: options.tag }).then(ns => ns.forEach(n => n.close())).catch(() => {}), 12000);
    })).catch(fallback);
  }

  /** A reminder that isn't a signal, such as closing intraday trades: the master switch still applies. */
  notifyReminder(title: string, body: string, tag: string): void {
    if (!this.prefs().enabled || !this.isPermitted) return;
    this.show(title, { body, tag, requireInteraction: true, data: { url: '/app/positions' } } as NotificationOptions, false);
  }

  notifySignalChange(symbol: string, prevSignal: string, newSignal: string,
                     confidence: number, price: number, market?: string) {
    // If onlyOnChange pref is set, only alert when signal actually changed
    const p = this.prefs();
    if (p.onlyOnChange && prevSignal === newSignal) return;

    this.notify({
      symbol, signal: newSignal, price, confidence, market,
      direction: newSignal.includes('BUY') ? 'LONG' : 'SHORT',
      prevSignal, timestamp: Date.now(),
    });
  }
}

/** The page a tap on the alert opens: the coin's chart or the stock's card. */
export function alertUrl(a: TradeAlert): string {
  if (a.market === 'STOCK') return '/app/stocks?open=' + encodeURIComponent(a.symbol);
  if (a.market === 'CRYPTO') return '/app/crypto?coin=' + encodeURIComponent(a.symbol.replace(/USDT$/, ''));
  return '/app';
}

/** "₹2,450.50" for NSE stocks, "$64,210" for crypto, nothing when unknown. */
function alertPrice(a: TradeAlert): string {
  if (!a.price || !isFinite(a.price)) return '';
  if (a.market === 'STOCK') return '₹' + a.price.toLocaleString('en-IN', { maximumFractionDigits: 2 });
  return '$' + a.price.toLocaleString('en-US', { maximumFractionDigits: a.price < 1 ? 6 : 2 });
}
