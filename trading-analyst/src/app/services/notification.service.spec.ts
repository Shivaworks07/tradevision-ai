import { TestBed } from '@angular/core/testing';
import { NotificationService } from './notification.service';

describe('NotificationService', () => {
  const alert = (symbol: string, signal = 'BUY') => ({
    symbol, signal, direction: signal.includes('BUY') ? 'LONG' : 'SHORT', confidence: 80,
    price: 2450.5, market: 'STOCK', prevSignal: 'SELL', timestamp: Date.now() });

  beforeEach(() => {
    localStorage.removeItem('tv_alert_history');
    localStorage.removeItem('tv_notif_prefs');
    TestBed.resetTestingModule();
  });
  afterEach(() => {
    localStorage.removeItem('tv_alert_history');
    localStorage.removeItem('tv_notif_prefs');
  });

  it('does not include Forex in the default markets', () => {
    expect(TestBed.inject(NotificationService).prefs().markets).toEqual(['CRYPTO', 'STOCK']);
  });

  it('keeps alert history across a reload, and clearing it sticks', () => {
    TestBed.inject(NotificationService).notify(alert('RELIANCE'));

    TestBed.resetTestingModule();
    const reloaded = TestBed.inject(NotificationService);
    expect(reloaded.getHistory().map(a => a.symbol)).toEqual(['RELIANCE']);

    reloaded.clearHistory();
    TestBed.resetTestingModule();
    expect(TestBed.inject(NotificationService).getHistory()).toEqual([]);
  });

  it('applies the preference filters before keeping an alert', () => {
    const svc = TestBed.inject(NotificationService);
    svc.savePrefs({ minConfidence: 90 });
    svc.notify(alert('TCS'));
    expect(svc.getHistory()).toEqual([]);
  });

  it('leaves the system notification open while the tab is hidden', () => {
    const created: any[] = [];
    class FakeNotification {
      static permission = 'granted';
      close = jasmine.createSpy('close');
      onclick: any;
      constructor(public title: string, public options: any) { created.push(this); }
    }
    const realNotification = (window as any).Notification;
    (window as any).Notification = FakeNotification;
    spyOnProperty(document, 'visibilityState', 'get').and.returnValue('hidden');
    jasmine.clock().install();
    try {
      TestBed.inject(NotificationService).notify(alert('INFY'));
      jasmine.clock().tick(13000);
      expect(created.length).toBe(1);
      expect(created[0].title).toContain('INFY');
      expect(created[0].options.body).toContain('Was SELL, now BUY');
      expect(created[0].options.body).toContain('₹2,450.5');
      expect(created[0].options.tag).toBe('tradevision-INFY');
      expect(created[0].close).not.toHaveBeenCalled();
    } finally {
      jasmine.clock().uninstall();
      (window as any).Notification = realNotification;
    }
  });
});
