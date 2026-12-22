import { ComponentFixture, TestBed } from '@angular/core/testing';
import { ReplayComponent } from './replay.component';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { RouterTestingModule } from '@angular/router/testing';
import { throwError } from 'rxjs';
import { provideHttpClient, withInterceptorsFromDi, withXhr } from '@angular/common/http';

describe('ReplayComponent', () => {
  let component: ReplayComponent;
  let fixture: ComponentFixture<ReplayComponent>;

  beforeEach(async () => {
    await TestBed.configureTestingModule({
    imports: [ReplayComponent, RouterTestingModule],
    providers: [provideHttpClient(withXhr(), withInterceptorsFromDi()), provideHttpClientTesting()]
}).compileComponents();
    fixture = TestBed.createComponent(ReplayComponent);
    component = fixture.componentInstance;
    fixture.detectChanges();
  });

  it('should create', () => expect(component).toBeTruthy());

  it('should default to CRYPTO market', () => {
    expect(component.activeMarket).toBe('CRYPTO');
  });

  it('should switch market correctly', () => {
    component.setMarket('STOCK');
    expect(component.activeMarket).toBe('STOCK');
    expect(component.timeframe).toBe('1d');
    expect(component.loaded).toBeFalse();
  });

  it('should set speed correctly', () => {
    component.setSpeed(1); // 2×
    expect(component.speed).toBe(250);
    expect(component.activeSpeedIdx).toBe(1);
  });

  it('should compute win rate as 0 with no trades', () => {
    expect(component.winRate).toBe(0);
  });

  it('should compute win rate correctly', () => {
    (component as any).wins = 3;
    (component as any).losses = 1;
    expect(component.winRate).toBe(75);
  });

  it('should not step back below minimum candle index', () => {
    // stepBack() refuses to move below index 60, since the analysis logic
    // needs at least 60 candles of history to produce a meaningful result.
    component['currentIdx'] = 65;
    component.stepBack();
    expect(component['currentIdx']).toBe(64);

    component['currentIdx'] = 60;
    component.stepBack();
    expect(component['currentIdx']).toBe(60); // blocked -- must not go below the minimum
  });

  it('should export CSV only when history exists', () => {
    spyOn(document, 'createElement').and.callThrough();
    component.exportCSV(); // no history
    // Should not call createElement when no history
    expect(document.createElement).not.toHaveBeenCalled();
  });

  it('should handle keyboard Space for play/pause', () => {
    component.loaded = true;
    component['playing'] = false;
    const event = new KeyboardEvent('keydown', { code: 'Space' });
    component.onKey(event);
    // play should be triggered (timer started)
    expect(component['playing']).toBeTrue();
    component.stop();
  });

  it('checkResolved counts the stop first and never credits more than target 1', () => {
    const r = component as any;
    const call = { direction: 'LONG', stopLoss: 90, target1: 110, target2: 120, target3: 130 };
    r.allCandles = [{ high: 135, low: 85 }];
    expect(r.checkResolved(call, 0, 1)).toBe('HIT_SL');
    r.allCandles = [{ high: 135, low: 95 }];
    expect(r.checkResolved(call, 0, 1)).toBe('HIT_T1');
  });

  describe('chosen period', () => {
    const M15 = 900_000;
    // One gentle wave in place of real prices, for whatever part of the period a request asks for.
    const page = (url: string, listedAt = 0) => {
      const q = new URL(url, 'http://x').searchParams;
      const rows: any[] = [];
      for (let t = +q.get('startTime')!; t <= +q.get('endTime')! && rows.length < 1000; t += M15) {
        if (t < listedAt) continue;
        const p = 0.08 + 0.01 * Math.sin(t / M15 / 40);
        rows.push([t, `${p}`, `${p * 1.002}`, `${p * 0.998}`, `${p}`, '1000']);
      }
      return rows;
    };
    const load = (range: string, listedAt = 0) => {
      const http = TestBed.inject(HttpTestingController);
      component.timeframe = '15m';
      component.dateRange = range;
      component.load();
      let requests = 0;
      const waiting = () => http.match(q => q.url.includes('/klines'));
      for (let open = waiting(); open.length; open = waiting()) {
        expect(open.length).toBeLessThanOrEqual(4);
        open.reverse().forEach(r => { requests++; r.flush(page(r.request.url, listedAt)); });   // answers arrive out of order
      }
      return requests;
    };

    it('loads two full years of 15m candles, in order and without gaps', () => {
      expect(load('2y')).toBe(71);
      const c = component.allCandles;
      expect(c.length).toBeGreaterThanOrEqual(730 * 96 + 199);
      expect(c.every((k, i) => i === 0 || k.time - c[i - 1].time === 900)).toBeTrue();
      const start = c[component.currentIdx].time * 1000;
      expect(Math.abs(Date.now() - 730 * 86_400_000 - start)).toBeLessThanOrEqual(M15);
      expect(component.loaded).toBeTrue();
    });

    it('starts where the coin starts when it was listed later', () => {
      load('3mo', Date.now() - 10 * 86_400_000);
      expect(component.allCandles.length).toBeLessThanOrEqual(960);
      expect(component.currentIdx).toBe(60);
    });

    it('shows an error instead of replaying a period with a hole in it', () => {
      const r = component as any;
      spyOn(r.liveData, 'getCryptoKlinesSince').and.returnValue(throwError(() => new Error('x')));
      component.load();
      expect(component.loaded).toBeFalse();
      expect(component.loading).toBeFalse();
      expect(component.loadError).toContain('Could not download');
    });
  });

  describe('results', () => {
    const call = { direction: 'LONG', entry: 100, stopLoss: 98, target1: 104, confidence: 70, signal: 'BUY' };
    const run = (bars: { high: number; low: number; close: number }[]) => {
      const r = component as any;
      r.allCandles = [...Array(60).fill({ high: 100, low: 100, close: 100 }), ...bars].map((b, i) => ({ ...b, time: i * 900 }));
      r.startIdx = 60;
      r.scanCooldown = 0;
      r.pendingCall = { call, entryIdx: 60 };
      for (r.currentIdx = 61; r.pendingCall && r.currentIdx <= r.allCandles.length; r.currentIdx++) r.analyzeCurrentBar();
      r.currentIdx--;
      return component.history[0];
    };

    it('takes 0.3% costs off every trade', () => {
      expect(run([{ high: 105, low: 99, close: 104 }]).pnlPct).toBe(3.7);
      expect(component.wins).toBe(1);
      component.reset(false);
      expect(run([{ high: 101, low: 97, close: 98 }]).pnlPct).toBe(-2.3);
      expect(component.losses).toBe(1);
    });

    it('counts a trade that ran out of time at the price it was sold', () => {
      const h = run(Array(50).fill({ high: 101, low: 99, close: 99 }));
      expect(h.result).toBe('EXPIRED');
      expect(h.pnlPct).toBe(-1.3);
      expect(component.wins + component.losses).toBe(1);
    });

    it('compounds the total, so it can never fall below -100%', () => {
      for (let i = 0; i < 60; i++) run([{ high: 101, low: 97, close: 98 }]);
      expect(component.history.length).toBe(60);
      expect(component.avgPnl).toBe(-2.3);
      expect(component.totalPnl).toBeCloseTo((0.977 ** 60 - 1) * 100, 6);
    });

    it('compares with holding over the candles replayed so far', () => {
      run([{ high: 111, low: 99, close: 110 }]);
      expect(component.buyHoldReturn).toBe(9.7);
    });

    it('prices a sub-$1 coin with enough decimals', () => {
      const r = component as any;
      r.allCandles = [{ close: 0.0791 }];
      expect(r.priceFormat()).toEqual({ type: 'price', precision: 5, minMove: 0.00001 });
      r.allCandles = [{ close: 64000 }];
      expect(r.priceFormat().precision).toBe(2);
    });
  });

  it('shows chart times in the local time of the user, and leaves daily candles on their own day', () => {
    const r = component as any;
    spyOn(Date.prototype, 'getTimezoneOffset').and.returnValue(-330);   // India
    r.timeframe = '15m';
    expect(r.chartTime(1_000_000)).toBe(1_000_000 + 19_800);
    r.timeframe = '1d';
    expect(r.chartTime(1_000_000)).toBe(1_000_000);
  });

  it('Show result gives the same trades as stepping candle by candle', async () => {
    const r = component as any;
    let p = 100, seed = 7;
    const rnd = () => (seed = seed * 16807 % 2147483647) / 2147483647 - 0.5;
    r.allCandles = Array.from({ length: 900 }, (_, i) => {
      const open = p; p *= 1 + rnd() * 0.02 + Math.sin(i / 60) * 0.002;
      return { time: i * 900, open, close: p, high: Math.max(open, p) * 1.003, low: Math.min(open, p) * 0.997, volume: 1000 + rnd() * 900 };
    });
    r.startIdx = r.currentIdx = 200;
    while (r.currentIdx < 900) component.step();
    const stepped = component.history.map(h => [h.idx, h.result, h.pnlPct]);
    expect(stepped.length).toBeGreaterThan(0);
    component.reset(false);
    component.skipToEnd();
    while (component.skipping) await new Promise(f => setTimeout(f, 10));
    expect(component.history.map(h => [h.idx, h.result, h.pnlPct])).toEqual(stepped);
  });
});
