import { priceText } from './format';

describe('priceText', () => {
  it('uses enough decimals for the size of the price', () => {
    expect(priceText(64210.5)).toBe('64,210.50');
    expect(priceText(0.0791)).toBe('0.0791');
    expect(priceText(0.00001234)).toBe('0.00001234');
    expect(priceText(0)).toBe('0.00');
  });
});
