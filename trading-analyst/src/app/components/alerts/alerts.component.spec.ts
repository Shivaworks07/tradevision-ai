import { roundNice } from './alerts.component';

describe('Alerts roundNice', () => {
  it('keeps as many decimals as the price deserves', () => {
    expect(roundNice(1234.56)).toBe(1235);
    expect(roundNice(456.78)).toBe(456.8);
    expect(roundNice(12.3456)).toBe(12.35);
    expect(roundNice(0.512345)).toBe(0.5123);
    expect(roundNice(0.0000123456)).toBe(0.00001235);
  });
});
