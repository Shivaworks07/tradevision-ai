import { binancePair, currentNseSymbol, displaySymbol, isIndexSymbol, yahooStockTicker } from './symbols';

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
    expect(currentNseSymbol('LTIM')).toBe('LTM');
    expect(currentNseSymbol('ZOMATO')).toBe('ETERNAL');
    expect(currentNseSymbol('GMRINFRA')).toBe('GMRAIRPORT');
    expect(currentNseSymbol('RELIANCE.NS')).toBe('RELIANCE');
  });
});

import { serverTime } from './format';
describe('serverTime', () => {
  it('reads server times with or without a zone as the right instant', () => {
    expect(serverTime('2026-12-18T10:47:30.164Z')).toBe(Date.UTC(2026, 11, 18, 10, 47, 30, 164));
    expect(serverTime('2026-12-18T10:47:30.164')).toBe(Date.UTC(2026, 11, 18, 10, 47, 30, 164));
    expect(serverTime('2026-12-18T16:17:30+05:30')).toBe(Date.UTC(2026, 11, 18, 10, 47, 30));
    expect(serverTime('')).toBe(0);
  });
});

describe('index tickers', () => {
  it('sends an index to Yahoo as itself and a stock with .NS', () => {
    expect(yahooStockTicker('^NSEI')).toBe('%5ENSEI');
    expect(yahooStockTicker('^BSESN')).toBe('%5EBSESN');
    expect(yahooStockTicker('TCS')).toBe('TCS.NS');
    expect(yahooStockTicker('SMALLCO.BO')).toBe('SMALLCO.BO');
    expect(isIndexSymbol('^NSEI')).toBeTrue();
    expect(isIndexSymbol('TCS')).toBeFalse();
    expect(displaySymbol('^NSEI')).toBe('NIFTY 50');
    expect(displaySymbol('TCS')).toBe('TCS');
  });
});
