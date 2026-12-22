import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { signal } from '@angular/core';
import { PriceAlertService, formatAlertPrice } from './price-alert.service';
import { NotificationService } from './notification.service';
import { PwaService } from './pwa.service';

describe('PriceAlertService', () => {
  let svc: PriceAlertService;
  let http: HttpTestingController;
  let shown: any[], added: any[];
  const pushState = signal<'on' | 'off'>('off');

  const fired = (id: string) => ({ id, market: 'CRYPTO', symbol: 'BTCUSDT', name: 'BTC', condition: 'BELOW', price: 90000,
    active: false, createdAt: '2026-12-22T00:00:00Z', triggeredAt: '2026-12-22T05:00:00Z', triggeredPrice: 89500 });

  beforeEach(() => {
    localStorage.removeItem('tv_price_alerts_seen');
    shown = []; added = [];
    pushState.set('off');
    TestBed.configureTestingModule({
      providers: [
        provideHttpClient(), provideHttpClientTesting(),
        { provide: NotificationService, useValue: { notifyPriceAlert: (a: any, t: string) => shown.push([a, t]), addToHistory: (a: any) => added.push(a) } },
        { provide: PwaService, useValue: { pushState } },
      ],
    });
    svc = TestBed.inject(PriceAlertService);
    http = TestBed.inject(HttpTestingController);
  });
  afterEach(() => { http.verify(); localStorage.removeItem('tv_price_alerts_seen'); });

  function load(list: any[]) {
    svc.list().subscribe();
    http.expectOne('/api/price-alerts').flush({ success: true, data: list });
  }

  it('remembers alerts that fired before, and announces each new one once', () => {
    load([fired('a1')]);                 // first look on this device: nothing old pops up
    expect(shown.length).toBe(0);
    load([fired('a2'), fired('a1')]);
    expect(shown.length).toBe(1);
    expect(shown[0][1]).toBe('🔔 BTC is below $90,000');
    expect(shown[0][0].symbol).toBe('BTC');
    expect(shown[0][0].kind).toBe('price');
    load([fired('a2'), fired('a1')]);
    expect(shown.length).toBe(1);
  });

  it('with push on, only adds it to the bell (the system already showed it)', () => {
    load([]);
    pushState.set('on');
    load([fired('a3')]);
    expect(shown.length).toBe(0);
    expect(added.length).toBe(1);
  });

  it('adds and removes alerts in the list', () => {
    svc.create({ market: 'STOCK', symbol: 'RELIANCE', condition: 'ABOVE', price: 1600 }).subscribe();
    const req = http.expectOne('/api/price-alerts');
    expect(req.request.method).toBe('POST');
    req.flush({ data: { id: 'x', active: true } });
    expect(svc.alerts().map(a => a.id)).toEqual(['x']);
    svc.delete('x').subscribe();
    http.expectOne('/api/price-alerts/x').flush({});
    expect(svc.alerts()).toEqual([]);
  });

  it('formats rupees and dollars', () => {
    expect(formatAlertPrice('STOCK', 1520.5)).toBe('₹1,520.5');
    expect(formatAlertPrice('CRYPTO', 0.51234)).toBe('$0.51234');
    expect(formatAlertPrice('CRYPTO', 2.123456)).toBe('$2.1235');
  });
});
