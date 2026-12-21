import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { CanonicalUrlService } from './canonical-url.service';

describe('CanonicalUrlService', () => {
  afterEach(() => document.head.querySelectorAll('link[rel="canonical"]').forEach(l => l.remove()));

  it('points the canonical link at the page itself, without query or trailing slash', () => {
    TestBed.configureTestingModule({ providers: [provideRouter([])] });
    const s = TestBed.inject(CanonicalUrlService);
    s.set('/terms?ref=x');
    const link = document.head.querySelector<HTMLLinkElement>('link[rel="canonical"]')!;
    expect(link.href).toBe('https://tradevision360.in/terms');
    s.set('/');
    expect(link.href).toBe('https://tradevision360.in/');
    s.set('/privacy/');
    expect(document.head.querySelectorAll('link[rel="canonical"]').length).toBe(1);
    expect(link.href).toBe('https://tradevision360.in/privacy');
  });
});
