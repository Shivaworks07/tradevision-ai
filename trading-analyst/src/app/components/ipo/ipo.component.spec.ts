import { IpoComponent } from './ipo.component';
import { IPOItem } from '../../services/live-data.service';

describe('IpoComponent details', () => {
  const c: any = Object.create(IpoComponent.prototype);
  const ipo = (over: Partial<IPOItem> = {}): IPOItem => ({
    company: 'Carlsberg India', symbol: 'CARLSBERGI', openDate: '2026-12-17', closeDate: '2026-12-21', listingDate: '2026-12-24',
    priceMin: 425, priceMax: 425, lotSize: 35, gmp: 60, gmpPct: 14.1, status: 'OPEN', category: 'IPO',
    issueSize: '₹3672.80', exchange: 'Mainboard', source: 'InvestorGain', ...over });

  it('estimates the listing price and the gain per lot from GMP, and nothing without it', () => {
    expect(c.estListing(ipo())).toBe(485);
    expect(c.lotGain(ipo())).toBe(2100);
    expect(c.estListing(ipo({ gmp: null }))).toBeNull();
    expect(c.lotGain(ipo({ gmp: null }))).toBeNull();
  });

  it('writes prices in rupees', () => {
    expect(c.formatPrice(83)).toBe('₹83');
    expect(c.formatPrice(14875)).toBe('₹14,875');
    expect(c.formatPrice(132800)).toBe('₹1.33L');
  });

  it('writes dates as 17 Dec 2026 and says why there is no subscription yet', () => {
    expect(c.date('2026-12-17')).toBe('17 Dec 2026');
    expect(c.date(null)).toBe('TBA');
    expect(c.subLabel(ipo({ subscription: 12.34 }))).toBe('12.34× subscribed');
    expect(c.subLabel(ipo({ status: 'UPCOMING', subscription: null }))).toBe('Bidding not started');
  });

  it('shows the source rating as fire and lets a high one count for the issue', () => {
    expect(c.fires(3)).toBe('🔥🔥🔥');
    const base = c.analyzeIPO(ipo({ gmp: null, gmpPct: null })).score;
    expect(c.analyzeIPO(ipo({ gmp: null, gmpPct: null, rating: 5 })).score).toBe(base + 6);
  });

  it('scores real subscription: a heavily oversubscribed issue rates higher', () => {
    const base = c.analyzeIPO(ipo({ gmp: null, gmpPct: null })).score;
    expect(c.analyzeIPO(ipo({ gmp: null, gmpPct: null, subscription: 60 })).score).toBe(base + 15);
  });
});
