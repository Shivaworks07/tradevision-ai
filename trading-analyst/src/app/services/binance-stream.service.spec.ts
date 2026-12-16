import { TestBed, fakeAsync, tick, discardPeriodicTasks } from '@angular/core/testing';
import { BinanceStreamService, BINANCE_WS_FACTORY, StreamEvent } from './binance-stream.service';

class FakeWs {
  static instances: FakeWs[] = [];
  onopen: (() => void) | null = null;
  onmessage: ((e: { data: string }) => void) | null = null;
  onclose: (() => void) | null = null;
  onerror: (() => void) | null = null;
  closed = false;
  constructor(public url: string) { FakeWs.instances.push(this); }
  close() { this.closed = true; this.onclose?.(); }
  open() { this.onopen?.(); }
  push(data: unknown) { this.onmessage?.({ data: typeof data === 'string' ? data : JSON.stringify(data) }); }
}
const kline = (t: number, c: string, x = false) => ({ e: 'kline', k: { t, o: '100', h: '110', l: '90', c, v: '5', x } });

describe('BinanceStreamService', () => {
  let service: BinanceStreamService;
  beforeEach(() => {
    FakeWs.instances = [];
    TestBed.configureTestingModule({ providers: [{ provide: BINANCE_WS_FACTORY, useValue: (url: string) => new FakeWs(url) as unknown as WebSocket }] });
    service = TestBed.inject(BinanceStreamService);
  });

  it('connects to the lowercase symbol@kline_interval stream and emits connecting, then live + a parsed candle on the first valid frame', () => {
    const events: StreamEvent[] = [];
    const sub = service.klines('BTCUSDT', '1m').subscribe(e => events.push(e));
    const ws = FakeWs.instances[0];
    expect(ws.url).toContain('/ws/btcusdt@kline_1m');
    ws.open();
    ws.push(kline(1_700_000_000_000, '105.5', true));
    expect(events).toEqual([
      { type: 'status', status: 'connecting' },
      { type: 'status', status: 'live' },
      { type: 'candle', candle: { time: 1_700_000_000, open: 100, high: 110, low: 90, close: 105.5, volume: 5, closed: true } },
    ]);
    sub.unsubscribe();
  });

  it('ignores malformed, non-kline and non-finite frames instead of emitting garbage candles', () => {
    const events: StreamEvent[] = [];
    const sub = service.klines('ETHUSDT', '5m').subscribe(e => events.push(e));
    const ws = FakeWs.instances[0];
    ws.open();
    ws.push('not json');
    ws.push({ result: null, id: 1 });
    ws.push({ e: 'kline', k: { t: 1, o: 'x', h: '1', l: '1', c: '1', v: '1', x: false } });
    expect(events.filter(e => e.type === 'candle')).toEqual([]);
    sub.unsubscribe();
  });

  it('errors on an interval Binance has no stream for, and on a symbol that is not alphanumeric', () => {
    let e1: Error | undefined, e2: Error | undefined;
    service.klines('BTCUSDT', '7m').subscribe({ error: e => (e1 = e) });
    service.klines('BTC/USDT?x', '1m').subscribe({ error: e => (e2 = e) });
    expect(e1).toBeDefined();
    expect(e2).toBeDefined();
    expect(FakeWs.instances.length).toBe(0);
  });

  it('after a server-side close: emits reconnecting, then opens a fresh socket after the backoff', fakeAsync(() => {
    const events: StreamEvent[] = [];
    const sub = service.klines('BTCUSDT', '1m').subscribe(e => events.push(e));
    FakeWs.instances[0].open();
    FakeWs.instances[0].push(kline(1000, '1'));
    FakeWs.instances[0].close();
    expect(events.some(e => e.type === 'status' && e.status === 'reconnecting')).toBeTrue();
    expect(FakeWs.instances.length).toBe(1);
    tick(1000); // first backoff ceiling is 1s (jittered to 0.5-1s)
    expect(FakeWs.instances.length).toBe(2);
    sub.unsubscribe();
    discardPeriodicTasks();
  }));

  it('drops and reconnects a silently dead connection (no frames for STALE_MS)', fakeAsync(() => {
    const sub = service.klines('BTCUSDT', '1m').subscribe();
    FakeWs.instances[0].open();
    tick(BinanceStreamService.STALE_MS);
    expect(FakeWs.instances[0].closed).toBeTrue();
    tick(1000);
    expect(FakeWs.instances.length).toBe(2);
    sub.unsubscribe();
    discardPeriodicTasks();
  }));

  it('unsubscribing closes the socket and never reconnects', fakeAsync(() => {
    const sub = service.klines('BTCUSDT', '1m').subscribe();
    FakeWs.instances[0].open();
    sub.unsubscribe();
    expect(FakeWs.instances[0].closed).toBeTrue();
    tick(60_000);
    expect(FakeWs.instances.length).toBe(1);
  }));
});
