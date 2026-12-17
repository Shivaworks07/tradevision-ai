import { IndianMarketComponent } from './indian-market.component';

describe('IndianMarketComponent freshness badge', () => {
  const anyStale = (nifty: boolean, sensex: boolean, stocks: boolean[]) =>
    IndianMarketComponent.prototype.anyStale.call({
      nifty: { stale: nifty }, sensex: { stale: sensex }, stocks: stocks.map(stale => ({ stale }))
    });

  it('does not claim LIVE while an index or a price is a placeholder, or before any price arrives', () => {
    expect(anyStale(false, true, [false])).toBeTrue();
    expect(anyStale(false, false, [true])).toBeTrue();
    expect(anyStale(false, false, [])).toBeTrue();
    expect(anyStale(false, false, [false])).toBeFalse();
  });
});
