import { TestBed } from '@angular/core/testing';
import { ThemeService, cssColor, chartTheme } from './theme.service';
import { IndianMarketComponent } from '../components/indian-market/indian-market.component';

describe('ThemeService', () => {
  beforeEach(() => { localStorage.removeItem('tv_theme'); document.documentElement.removeAttribute('data-theme'); });
  afterEach(() => { localStorage.removeItem('tv_theme'); document.documentElement.removeAttribute('data-theme'); });

  it('starts dark, switches to light, and remembers the choice', () => {
    const svc = TestBed.inject(ThemeService);
    expect(svc.theme()).toBe('dark');
    expect(document.documentElement.getAttribute('data-theme')).toBe('dark');
    svc.toggle();
    expect(svc.theme()).toBe('light');
    expect(document.documentElement.getAttribute('data-theme')).toBe('light');
    expect(localStorage.getItem('tv_theme')).toBe('light');
    expect(ThemeService.stored()).toBe('light');
  });

  it('reads theme colours for the charts, with dark fallbacks when a variable is missing', () => {
    document.documentElement.style.setProperty('--tv-bg-0', '#123456');
    expect(cssColor('tv-bg-0')).toBe('#123456');
    expect(chartTheme().layout.background.color).toBe('#123456');
    document.documentElement.style.removeProperty('--tv-bg-0');
    expect(cssColor('tv-not-a-colour')).toBe('#000000');
  });
});

describe('IndianMarketComponent.inr', () => {
  it('shows the full rupee price with Indian digit grouping', () => {
    expect(IndianMarketComponent.inr(1262.4)).toBe('₹1,262.40');
    expect(IndianMarketComponent.inr(130450)).toBe('₹1,30,450.00');
    expect(IndianMarketComponent.inr(NaN)).toBe('—');
  });
});
