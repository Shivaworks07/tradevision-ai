import { TestBed } from '@angular/core/testing';
import { of } from 'rxjs';
import { CalibrationService } from '../services/calibration.service';
import { calibration, group } from '../services/calibration.service.spec';
import { TestedRateComponent } from './tested-rate.component';

describe('TestedRateComponent', () => {
  function text(view: any, inputs: Record<string, unknown>) {
    TestBed.resetTestingModule();
    TestBed.configureTestingModule({ imports: [TestedRateComponent], providers: [{ provide: CalibrationService, useValue: { view: () => of(view) } }] });
    const f = TestBed.createComponent(TestedRateComponent);
    for (const [k, v] of Object.entries({ market: 'CRYPTO', timeframe: '1H', direction: 'LONG', confidence: 72, ...inputs })) f.componentRef.setInput(k, v);
    f.detectChanges();
    return f.nativeElement as HTMLElement;
  }
  const losing = group({ market: 'CRYPTO', timeframe: '1h', direction: 'LONG', bucket: '70-80',
    all: { trades: 1240, target1First: 471, stopFirst: 700, target1Pct: 38, avgRAllAtTarget: -0.12, avgRHalfAndTrail: -0.1 } });
  const view = { running: false, result: calibration([losing]) };

  it('shows how such calls did in tests, and says they lost money', () => {
    const el = text(view, {});
    expect(el.textContent).toContain('38% of 1,240 past crypto calls like this reached Target 1 before the stop. On average they lost money after costs.');
    expect(el.querySelector('.lost')).not.toBeNull();
  });

  it('keeps to a few words in lists, with the sentence on hover', () => {
    const s = text(view, { short: true }).querySelector('.tr')!;
    expect(s.textContent).toBe('38% won in tests');
    expect(s.getAttribute('title')).toContain('1,240');
  });

  it('says when a kind of call was not tested, or on too few cases', () => {
    expect(text(view, { short: true, timeframe: '5m' }).textContent).toContain('not tested');
    const few = { running: false, result: calibration([{ ...losing, all: { ...losing.all, trades: 12 } }]) };
    expect(text(few, { short: true }).textContent).toContain('not tested');
  });

  it('says nothing for a call to wait, or when the record is missing', () => {
    expect(text(view, { direction: 'WAIT' }).textContent!.trim()).toBe('');
    expect(text(null, {}).textContent!.trim()).toBe('');
    expect(text({ running: true, result: null }, {}).textContent!.trim()).toBe('');
  });
});
