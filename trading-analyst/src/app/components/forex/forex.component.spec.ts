import { ForexComponent } from './forex.component';

describe('ForexComponent.formatRate', () => {
  const fmt = (symbol: string, price: number, currency: 'USD' | 'INR') =>
    ForexComponent.prototype.formatRate.call(
      { currency: { currency: () => currency, usdToInr: () => 83 } } as any,
      { symbol, price } as any);

  it('shows a rupee pair as its real rupee rate, even with $ chosen', () => {
    // It used to show USD/INR as "$1.0000" and EUR/INR as a dollar figure.
    expect(fmt('USD/INR', 83.1234, 'USD')).toBe('₹83.1234');
    expect(fmt('EUR/INR', 90.5, 'USD')).toBe('₹90.5000');
    expect(fmt('USD/INR', 83.1234, 'INR')).toBe('₹83.1234');
  });

  it('shows other pairs as their plain rate in $ mode', () => {
    expect(fmt('EUR/USD', 1.08295, 'USD')).toBe('1.08295');
  });
});
