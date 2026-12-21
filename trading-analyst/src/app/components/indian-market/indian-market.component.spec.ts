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

describe('IndianMarketComponent index pills', () => {
  const page = () => {
    const p: any = Object.create(IndianMarketComponent.prototype);
    Object.assign(p, {
      chartSymbol: '', showChart: false,
      nifty:  { value: '25,100', change: '+120.50', pct: '+0.48', up: true, stale: false, price: 25100, high: 25150, low: 24980 },
      sensex: { value: '82,000', change: '-50', pct: '-0.06', up: false, stale: false, price: 82000, high: 82200, low: 81900 },
    });
    p.analyze = jasmine.createSpy('analyze');
    return p;
  };

  it('a tap on NIFTY 50 opens its chart and runs its swing call; a second tap closes it', () => {
    const p = page();
    p.openIndex('^NSEI');
    expect(p.openIndexSymbol()).toBe('^NSEI');
    expect(p.analyze).toHaveBeenCalledOnceWith(jasmine.objectContaining(
      { symbol: '^NSEI', name: 'NIFTY 50', price: 25100, high: 25150, low: 24980, changePct: 0.48, volume: 0 }));
    p.openIndex('^NSEI');
    expect(p.openIndexSymbol()).toBe('');
    expect(p.analyze).toHaveBeenCalledTimes(1);
  });

  it('SENSEX uses its own quote, and a stock chart is never taken for an index panel', () => {
    const p = page();
    p.openIndex('^BSESN');
    expect(p.analyze.calls.mostRecent().args[0]).toEqual(jasmine.objectContaining({ symbol: '^BSESN', name: 'SENSEX', price: 82000 }));
    p.chartSymbol = 'TCS';
    expect(p.openIndexSymbol()).toBe('');
  });
});
