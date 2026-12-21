import { CryptoTerminalComponent } from './crypto-terminal.component';

/**
 * The risk calculator's money figures (risk, position size, rewards, per-level P&L)
 * and its account input used to stay in $ when ₹ INR was selected.
 */
describe('CryptoTerminalComponent risk calculator currency', () => {
  const proto = CryptoTerminalComponent.prototype as any;
  function fake(currency: 'USD' | 'INR', accountSize = 10000) {
    const params = { accountSize, riskPerTrade: 1 };
    const self: any = {
      currency: { currency: () => currency, usdToInr: () => 83 },
      risk: { getParams: () => params, updateParams: (p: any) => Object.assign(params, p) },
      recomputeTradeRisk: () => {},
      cdr: { markForCheck: () => {} },
    };
    self.displayRate = proto.displayRate.bind(self);
    return { self, params };
  }

  it('formats money in $ with the requested decimals in USD mode', () => {
    const { self } = fake('USD');
    expect(proto.money.call(self, 94.444, 2)).toBe('$94.44');
    expect(proto.money.call(self, 5812.4)).toBe('$5,812');
  });

  it('converts money to whole rupees with Indian grouping in INR mode', () => {
    const { self } = fake('INR');
    expect(proto.money.call(self, 94.44, 2)).toBe('₹7,839');
    expect(proto.money.call(self, 5812)).toBe('₹4,82,396');
  });

  it('drops the sign so the template can add − / +', () => {
    expect(proto.money.call(fake('USD').self, -94)).toBe('$94');
  });

  it('shows the account in the selected currency and stores it back in USD', () => {
    const { self, params } = fake('INR', 10000);
    expect(proto.accountDisplay.call(self)).toBe(830000);
    proto.onAccountSizeChange.call(self, 415000);
    expect(params.accountSize).toBeCloseTo(5000, 6);
  });

  it('ignores empty or non-positive account input', () => {
    const { self, params } = fake('USD', 10000);
    proto.onAccountSizeChange.call(self, NaN);
    proto.onAccountSizeChange.call(self, 0);
    expect(params.accountSize).toBe(10000);
  });
});

/** Coin logos in the search list used an inline onerror="...", which the CSP blocks (script-src 'self'). */
describe('CryptoTerminalComponent coin logo fallback', () => {
  it('hides a logo that fails to load', () => {
    const img = document.createElement('img');
    (CryptoTerminalComponent.prototype as any).hideImage({ target: img } as unknown as Event);
    expect(img.style.display).toBe('none');
  });
});

/** In ₹ INR the chart's Entry / SL / target lines stayed at the USD price (₹0.19 on a ₹17.96 chart). */
describe('CryptoTerminalComponent trade level lines', () => {
  const proto = CryptoTerminalComponent.prototype as any;
  function draw(currency: 'USD' | 'INR') {
    const lines: any[] = [];
    const self: any = {
      currency: { currency: () => currency, usdToInr: () => 92 },
      candleSer: { createPriceLine: (o: any) => { lines.push(o); return o; }, removePriceLine: () => {} },
      tradeLevelPriceLines: [],
      _tradeCall: { direction: 'SHORT', entry: 0.1946, stopLoss: 0.1965, target1: 0.1917 },
    };
    self.displayRate = proto.displayRate.bind(self);
    proto.drawTradeLevelsOnChart.call(self);
    return Object.fromEntries(lines.map(l => [l.title, l.price]));
  }

  it('draws the levels in rupees when INR is selected', () => {
    const p = draw('INR');
    expect(p['Entry']).toBeCloseTo(0.1946 * 92, 6);
    expect(p['SL']).toBeCloseTo(0.1965 * 92, 6);
    expect(p['T1']).toBeCloseTo(0.1917 * 92, 6);
  });

  it('keeps the USD prices in USD mode', () => {
    expect(draw('USD')['Entry']).toBe(0.1946);
  });
});
