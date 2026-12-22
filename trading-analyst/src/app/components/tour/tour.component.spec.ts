import { TestBed } from '@angular/core/testing';
import { TourComponent, TOUR_DONE_KEY, TOUR_STEPS } from './tour.component';

describe('TourComponent', () => {
  afterEach(() => localStorage.removeItem(TOUR_DONE_KEY));

  it('shows the first time only, and steps through to the end', () => {
    localStorage.removeItem(TOUR_DONE_KEY);
    expect(TourComponent.shouldShow()).toBeTrue();
    const f = TestBed.createComponent(TourComponent);
    f.detectChanges();
    let closed = 0;
    f.componentInstance.closed.subscribe(() => closed++);
    for (let i = 0; i < TOUR_STEPS.length; i++) f.componentInstance.next();
    expect(closed).toBe(1);
    expect(TourComponent.shouldShow()).toBeFalse();
  });

  it('Escape skips it', () => {
    const f = TestBed.createComponent(TourComponent);
    f.detectChanges();
    f.componentInstance.onKey(new KeyboardEvent('keydown', { key: 'Escape' }));
    expect(TourComponent.shouldShow()).toBeFalse();
  });
});
