import { binancePair, currentNseSymbol } from './symbols';

describe('renamed symbols', () => {
  it('maps coins to the Binance pair that trades today', () => {
    expect(binancePair('S')).toBe('SUSDT');       // Sonic: was asked for as SONICUSDT, which does not exist
    expect(binancePair('FTM')).toBe('SUSDT');
    expect(binancePair('MATIC')).toBe('POLUSDT');
    expect(binancePair('RNDR')).toBe('RENDERUSDT');
    expect(binancePair('BTC')).toBe('BTCUSDT');
    expect(binancePair('ETHUSDT')).toBe('ETHUSDT');
  });

  it('maps old NSE symbols to the current ones', () => {
    expect(currentNseSymbol('TATAMOTORS')).toBe('TMPV');
    expect(currentNseSymbol('tatamotors.ns')).toBe('TMPV');
    expect(currentNseSymbol('ZOMATO')).toBe('ETERNAL');
    expect(currentNseSymbol('GMRINFRA')).toBe('GMRAIRPORT');
    expect(currentNseSymbol('RELIANCE.NS')).toBe('RELIANCE');
  });
});
