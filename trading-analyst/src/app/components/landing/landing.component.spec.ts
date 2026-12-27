import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideRouter } from '@angular/router';
import { AuthService } from '../../services/auth.service';
import { LandingComponent } from './landing.component';

describe('LandingComponent gold card', () => {
  const today = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Kolkata' }).format(new Date());
  const rate = { date: today, k24: 127260, k22: 116650, k18: 95440, changePct: 0.22, source: 'Goodreturns', sourceUrl: 'https://www.goodreturns.in/gold-rates/' };

  /** The card's text once the server gave this rate; the world price is $3,651.50 an ounce at 92.89 rupees. */
  const card = (data: any) => {
    TestBed.resetTestingModule();
    TestBed.configureTestingModule({ imports: [LandingComponent], providers: [provideHttpClient(), provideHttpClientTesting(), provideRouter([]),
      { provide: AuthService, useValue: { sessionReady: new Promise(() => {}), isLoggedIn: false } }] });
    const fixture = TestBed.createComponent(LandingComponent), http = TestBed.inject(HttpTestingController);
    fixture.detectChanges();
    http.expectOne(r => r.url.includes('GC%3DF')).flush({ chart: { result: [{ meta: { regularMarketPrice: 3651.5, regularMarketChangePercent: 0.13 } }] } });
    http.expectOne(r => r.url.includes('from=USD&to=INR')).flush({ rates: { INR: 92.89 } });
    fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('.gold-prices')).withContext('no estimate while the published rate loads').toBeNull();
    http.expectOne('/api/gold-rate').flush({ success: true, data });
    fixture.detectChanges();
    const text = (fixture.nativeElement.querySelector('.gold-prices') as HTMLElement).textContent!.replace(/\s+/g, ' ');
    fixture.destroy();
    return text;
  };

  it("shows India's published rate with its source", () => {
    const text = card(rate);
    expect(text).toContain('Gold today +0.22%');
    expect(text).toContain('24K₹1,27,260/10g22K₹1,16,650/10g18K₹95,440/10g');
    expect(text).toContain('Before GST and making charges. Source: Goodreturns');
  });

  it('gives the date of an earlier rate instead of calling it today', () => {
    expect(card({ ...rate, date: '2026-12-24', changePct: -0.5 })).toContain('Gold, 24 Dec -0.50%');
  });

  it('falls back to an estimate and says so', () => {
    const text = card(null);
    expect(text).toContain('Gold, estimate +0.13%');
    expect(text).toContain('24K₹1,25,409/10g');
    expect(text).toContain('Worked out from the world price.');
  });
});
