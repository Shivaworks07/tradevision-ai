import { ComponentFixture, TestBed } from '@angular/core/testing';
import { of } from 'rxjs';
import { MeasuredRecordComponent } from './measured-record.component';
import { CalibrationService } from '../../services/calibration.service';
import { AuthService } from '../../services/auth.service';
import { calibration, group } from '../../services/calibration.service.spec';

describe('MeasuredRecordComponent', () => {
  let fixture: ComponentFixture<MeasuredRecordComponent>;
  let api: jasmine.SpyObj<CalibrationService>;

  function create(view: any, admin = false) {
    api = jasmine.createSpyObj('CalibrationService', ['view', 'run']);
    api.view.and.returnValue(of(view));
    api.run.and.returnValue(of({ message: 'Measuring past calls in the background; it takes a few minutes.' }));
    TestBed.configureTestingModule({
      imports: [MeasuredRecordComponent],
      providers: [{ provide: CalibrationService, useValue: api }, { provide: AuthService, useValue: { isAdmin: admin, isLoggedIn: true } }],
    });
    fixture = TestBed.createComponent(MeasuredRecordComponent);
    fixture.detectChanges();
    return fixture.nativeElement as HTMLElement;
  }

  it('lists the measured groups with the older years and the last year apart, and the exits verdict', () => {
    const c = calibration([group({ lately: { trades: 64, target1First: 20, stopFirst: 40, target1Pct: 31, avgRAllAtTarget: -0.21, avgRHalfAndTrail: -0.1 } }), group({ bucket: '80+', all: { trades: 5, target1First: 1, stopFirst: 1, target1Pct: 20, avgRAllAtTarget: 0, avgRHalfAndTrail: 0 } })]);
    c.exits = [{ market: 'CRYPTO', timeframe: '1h', older: group().older, recent: group().recent,
      verdict: 'Neither way of selling did clearly better in both periods: keep selling all at Target 1.' }];
    const el = create({ running: false, result: c });
    const rows = el.querySelectorAll('.groups .mr-row:not(.mr-th)');
    expect(rows.length).toBe(1);   // the group of 5 calls is too small to show
    expect(rows[0].textContent).toContain('49% / 45%');
    expect(rows[0].querySelector('.lately')!.textContent).toContain('-0.21R');
    expect(rows[0].querySelector('.lately')!.textContent).toContain('64 calls · losing lately');
    expect(el.querySelector('.exits')!.textContent).toContain('keep selling all at Target 1');
    expect(el.querySelector('.mr-run')).toBeNull();
  });

  it('names every value, for phones, with the same words as the header row', () => {
    const c = calibration([group()]);
    c.exits = [{ market: 'CRYPTO', timeframe: '1h', older: group().older, recent: group().recent, verdict: 'Neither.' }];
    const el = create({ running: false, result: c });
    const words = (sel: string) => Array.from(el.querySelectorAll(sel), x => x.textContent!.trim());
    expect(words('.groups .mr-row:not(.mr-th) i')).toEqual(words('.groups .mr-th span').slice(1));
    expect(words('.exits .mr-row:not(.mr-th) i')).toEqual(words('.exits .mr-th span').slice(1, 3));
  });

  it('says when a failed run was tried and what could not be read', () => {
    const c = { ...calibration([]), status: 'FAILED' as const, message: 'No past candles could be read; the next run tries again.', notes: ['NSE stocks: Yahoo gave no past prices this run.'] };
    const el = create({ running: false, result: c });
    expect(el.textContent).toContain('No past candles could be read');
    expect(el.textContent).toMatch(/Last tried .*2026/);
    expect(el.textContent).toContain('Yahoo gave no past prices');
  });

  it('says when nothing has been measured yet, and lets an admin start a run', () => {
    const el = create({ running: true, result: null }, true);
    expect(el.textContent).toContain('The first measurement is running');
    (el.querySelector('.mr-run') as HTMLButtonElement).disabled = false;
    (el.querySelector('.mr-run') as HTMLButtonElement).click();
    fixture.detectChanges();
    expect(api.run).toHaveBeenCalled();
    expect(el.textContent).toContain('Measuring past calls in the background');
  });
});
