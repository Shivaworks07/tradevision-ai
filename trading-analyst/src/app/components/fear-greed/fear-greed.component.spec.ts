import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { FearGreedComponent } from './fear-greed.component';

describe('FearGreedComponent', () => {
  const show = async (value: number) => {
    TestBed.resetTestingModule();
    await TestBed.configureTestingModule({ imports: [FearGreedComponent], providers: [provideHttpClient(), provideHttpClientTesting()] }).compileComponents();
    const fixture = TestBed.createComponent(FearGreedComponent);
    fixture.detectChanges();
    TestBed.inject(HttpTestingController).expectOne(r => r.url.includes('/fng/')).flush({ data: [{ value: String(value), value_classification: '', timestamp: '1798243200' }] });
    fixture.changeDetectorRef.markForCheck();
    fixture.detectChanges();
    return (fixture.nativeElement.querySelector('.fg-signal-box') as HTMLElement).textContent!;
  };

  it('describes the mood and never tells anyone to buy or sell', async () => {
    for (const value of [0, 15, 20, 21, 40, 50, 65, 80, 81, 100]) {
      const text = await show(value);
      expect(text).withContext(`${value}`).toContain('It is not a signal to buy or sell.');
      expect(text).withContext(`${value}`).not.toMatch(/strong (buy|sell)|accumulate|opportunity|consider|take .*profit/i);
    }
    expect(await show(15)).toContain('Extreme Fear');
    expect(await show(15)).toContain('Prices can keep falling');
  });
});
