import { Injectable, InjectionToken, inject } from '@angular/core';
import { Observable } from 'rxjs';
import { environment } from '../../environments/environment';

/**
 * Live Binance candle updates over Binance's public market-data WebSocket (no API key, nothing
 * account-specific -- order and balance data stay server-side). Each browser connects directly,
 * so adding users adds no load to this application's backend.
 *
 * Reliability model: this is a UI feed, never an execution input (the server computes its own
 * signals from its own candles). It therefore fails soft: any drop emits a 'reconnecting'
 * status and retries with jittered exponential backoff, and callers keep REST polling as the
 * fallback while the status is not 'live'.
 */
export interface StreamCandle {
  time: number;     // candle open time, unix seconds (same as the REST-based candles)
  open: number; high: number; low: number; close: number; volume: number;
  closed: boolean;  // true once Binance marks this candle final
}
export type StreamStatus = 'connecting' | 'live' | 'reconnecting';
export type StreamEvent =
  | { type: 'status'; status: StreamStatus }
  | { type: 'candle'; candle: StreamCandle };

export type WsFactory = (url: string) => WebSocket;
export const BINANCE_WS_FACTORY = new InjectionToken<WsFactory>('BINANCE_WS_FACTORY', {
  providedIn: 'root',
  factory: () => (url: string) => new WebSocket(url),
});

// Kline intervals the Binance stream accepts.
const VALID_INTERVALS = new Set(['1s','1m','3m','5m','15m','30m','1h','2h','4h','6h','8h','12h','1d','3d','1w','1M']);

@Injectable({ providedIn: 'root' })
export class BinanceStreamService {
  private readonly createSocket = inject(BINANCE_WS_FACTORY);

  /** No message for this long means a silently dead connection: drop it and reconnect. */
  static readonly STALE_MS = 60_000;
  /** Binance closes every connection after 24h; reconnect ourselves just before, on our own terms. */
  static readonly MAX_AGE_MS = 23 * 60 * 60 * 1000;
  static readonly BACKOFF_BASE_MS = 1_000;
  static readonly BACKOFF_MAX_MS = 30_000;

  supports(interval: string): boolean { return VALID_INTERVALS.has(interval); }

  klines(symbol: string, interval: string): Observable<StreamEvent> {
    return new Observable<StreamEvent>(sub => {
      if (!this.supports(interval) || !/^[A-Za-z0-9]{2,20}$/.test(symbol)) {
        sub.error(new Error(`Unsupported kline stream ${symbol}@${interval}`));
        return;
      }
      const url = `${environment.binanceWsUrl}/ws/${symbol.toLowerCase()}@kline_${interval}`;

      let ws: WebSocket | null = null;
      let attempt = 0;
      let tornDown = false;
      let live = false;
      let retryTimer: ReturnType<typeof setTimeout> | undefined;
      let staleTimer: ReturnType<typeof setTimeout> | undefined;
      let ageTimer: ReturnType<typeof setTimeout> | undefined;

      const clearTimers = () => { clearTimeout(retryTimer); clearTimeout(staleTimer); clearTimeout(ageTimer); };

      const scheduleRetry = () => {
        if (tornDown) return;
        live = false;
        sub.next({ type: 'status', status: 'reconnecting' });
        const ceiling = Math.min(BinanceStreamService.BACKOFF_MAX_MS, BinanceStreamService.BACKOFF_BASE_MS * 2 ** attempt);
        attempt++;
        retryTimer = setTimeout(connect, ceiling * (0.5 + Math.random() * 0.5)); // jitter: don't reconnect in lockstep
      };

      const connect = () => {
        if (tornDown) return;
        if (attempt === 0) sub.next({ type: 'status', status: 'connecting' });
        let sock: WebSocket;
        try { sock = this.createSocket(url); } catch { scheduleRetry(); return; }
        ws = sock;

        const armStale = () => {
          clearTimeout(staleTimer);
          staleTimer = setTimeout(() => { if (ws === sock) sock.close(); }, BinanceStreamService.STALE_MS);
        };
        sock.onopen = () => {
          if (ws !== sock) return;
          armStale();
          ageTimer = setTimeout(() => { if (ws === sock) { attempt = 0; sock.close(); } }, BinanceStreamService.MAX_AGE_MS);
        };
        sock.onmessage = (ev: MessageEvent) => {
          if (ws !== sock) return;
          armStale();
          let msg: any;
          try { msg = JSON.parse(typeof ev.data === 'string' ? ev.data : ''); } catch { return; }
          const k = msg?.k;
          if (msg?.e !== 'kline' || !k) return;
          const candle: StreamCandle = {
            time: Math.floor(Number(k.t) / 1000),
            open: parseFloat(k.o), high: parseFloat(k.h), low: parseFloat(k.l), close: parseFloat(k.c),
            volume: parseFloat(k.v), closed: k.x === true,
          };
          if (![candle.time, candle.open, candle.high, candle.low, candle.close, candle.volume].every(Number.isFinite)) return;
          if (!live) { live = true; attempt = 0; sub.next({ type: 'status', status: 'live' }); } // first valid frame proves the link is healthy
          sub.next({ type: 'candle', candle });
        };
        sock.onclose = () => {
          if (ws !== sock) return;
          clearTimeout(staleTimer); clearTimeout(ageTimer);
          scheduleRetry();
        };
        sock.onerror = () => { /* a close event always follows; handled there */ };
      };

      connect();

      return () => {
        tornDown = true;
        clearTimers();
        const sock = ws; ws = null;
        if (sock) { sock.onopen = sock.onmessage = sock.onclose = sock.onerror = null; try { sock.close(); } catch { /* already closed */ } }
      };
    });
  }
}
