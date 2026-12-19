import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { CalibrationService, Calibration, CalibrationGroup, CalibrationStats, groupFor, measuredText, confidenceBucket, rText, losingLately, latelyText } from './calibration.service';
import { environment } from '../../environments/environment';

const stats = (trades: number, pct: number | null, a = 0.1, b = 0.12): CalibrationStats =>
  ({ trades, target1First: 0, stopFirst: 0, target1Pct: pct, avgRAllAtTarget: a, avgRHalfAndTrail: b });
export const group = (over: Partial<CalibrationGroup> = {}): CalibrationGroup => ({
  market: 'CRYPTO', timeframe: '1h', direction: 'LONG', bucket: '70-80', recentFrom: 0,
  all: stats(1240, 48), older: stats(940, 49), recent: stats(300, 45), ...over,
});
export const calibration = (groups: CalibrationGroup[] = [group()]): Calibration =>
  ({ status: 'DONE', finishedAt: '2026-12-19T10:00:00Z', message: 'Measured 1240 past calls.', groups, exits: [], notes: [] });

describe('calibration helpers', () => {
  it('finds the group a call belongs to by market, timeframe, direction and confidence', () => {
    expect(groupFor(calibration(), 'CRYPTO', '1h', 'LONG', 74)).toBeTruthy();
    expect(groupFor(calibration(), 'CRYPTO', '1H', 'LONG', 74)).toBeTruthy();
    expect(groupFor(calibration(), 'CRYPTO', '1h', 'LONG', 81)).toBeNull();
    expect(groupFor(calibration(), 'STOCK', '1h', 'LONG', 74)).toBeNull();
    expect(groupFor(null, 'CRYPTO', '1h', 'LONG', 74)).toBeNull();
    expect([59, 60, 70, 80].map(confidenceBucket)).toEqual(['<60', '60-70', '70-80', '80+']);
  });

  it('says how often calls like this reached Target 1, and only with enough of them', () => {
    expect(measuredText(group())).toBe(
      'Buy calls on this timeframe with 70–80% confidence reached Target 1 before the stop in 48% of 1,240 past cases (the last year: 45% of 300).');
    expect(measuredText(group({ recent: stats(10, 50) }))).not.toContain('the last year');
    expect(measuredText(group({ all: stats(12, 50) }))).toBeNull();
    expect(rText(0.123)).toBe('+0.12R');
    expect(rText(-0.2)).toBe('-0.20R');
  });

  it('flags a kind of call losing over its last 90 days, with 30 calls or more', () => {
    expect(losingLately(group({ lately: stats(64, 30, -0.21) }))).toBeTrue();
    expect(latelyText(group({ lately: stats(64, 30, -0.21) }))).toBe('Over the last 90 days calls like this lost -0.21R a trade over 64 calls.');
    expect(losingLately(group({ lately: stats(20, 30, -0.5) }))).toBeFalse();
    expect(losingLately(group({ lately: stats(64, 50, 0.1) }))).toBeFalse();
    expect(losingLately(group())).toBeFalse();   // saved before the last 90 days were counted
    expect(latelyText(group())).toBeNull();
  });
});

describe('CalibrationService', () => {
  it('reads the measured record once and asks again after a run is started', () => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting()] });
    const svc = TestBed.inject(CalibrationService);
    const http = TestBed.inject(HttpTestingController);
    let got: any;
    svc.view().subscribe(v => got = v);
    svc.view().subscribe();
    http.expectOne(`${environment.apiUrl}/calibration`).flush({ data: { running: false, result: calibration() } });
    expect(got.result.groups.length).toBe(1);
    svc.run().subscribe();
    http.expectOne(r => r.method === 'POST' && r.url === `${environment.apiUrl}/admin/calibration/run`).flush({ message: 'ok' });
    svc.view().subscribe();
    http.expectOne(`${environment.apiUrl}/calibration`).flush({ data: { running: true, result: null } });
    http.verify();
  });
});
