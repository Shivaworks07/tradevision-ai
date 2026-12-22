/** The app screens that can be reopened at start, and where the last one is kept. */
export const LAST_ROUTE_KEY = 'tv_last_route';
export const REOPENABLE = ['stocks', 'crypto', 'ipo', 'backtest', 'watchlist', 'positions', 'alerts', 'analytics',
  'replay', 'accuracy', 'news', 'strategy-plans', 'stock-bot', 'broker', 'settings'];

/** The screen to open at /app: the last one used, else Stocks. */
export function lastRoute(): string {
  try {
    const r = localStorage.getItem(LAST_ROUTE_KEY) || '';
    return REOPENABLE.includes(r) ? r : 'stocks';
  } catch { return 'stocks'; }
}

/** Remembers the screen from a URL such as "/app/crypto?coin=BTC". */
export function rememberRoute(url: string): void {
  const m = /^\/app\/([a-z-]+)/.exec(url);
  if (!m || !REOPENABLE.includes(m[1])) return;
  try { localStorage.setItem(LAST_ROUTE_KEY, m[1]); } catch {}
}
