/**
 * Tickers that changed after a rebrand, token swap or demerger. Old names still work everywhere a
 * user can type a symbol: they are mapped to the ticker the exchange uses today.
 */

/** Binance base assets renamed on the exchange (old → current). */
export const CRYPTO_RENAMED: Readonly<Record<string, string>> = {
  FTM: 'S',        // Fantom → Sonic (token swap, Jan 2025): pair S/USDT
  MATIC: 'POL',    // Polygon MATIC → POL (Sep 2024)
  RNDR: 'RENDER',  // Render RNDR → RENDER (Jul 2024)
};

/** Binance USDT pair for a coin symbol, following renames: 'S' → 'SUSDT', 'MATIC' → 'POLUSDT'. */
export function binancePair(symbol: string): string {
  const s = (symbol || '').trim().toUpperCase().replace(/\/?USDT$/, '');
  return (CRYPTO_RENAMED[s] ?? s) + 'USDT';
}

/** NSE symbols that no longer trade under the old name (old → current). */
export const NSE_RENAMED: Readonly<Record<string, string>> = {
  TATAMOTORS: 'TMPV',       // demerged Oct 2025: passenger vehicles kept the listing as TMPV; trucks list as TMCV
  ZOMATO: 'ETERNAL',        // renamed Eternal Ltd, Mar 2025
  GMRINFRA: 'GMRAIRPORT',   // GMR Airports, Sep 2024
  INTERGLOBE: 'INDIGO',     // InterGlobe Aviation trades as INDIGO
  POLICYBAZAAR: 'POLICYBZR',
  LTIM: 'LTM',              // LTIMindtree now trades as LTM
};

/** Current NSE symbol for a typed one, without the .NS suffix: 'TATAMOTORS' → 'TMPV'. */
export function currentNseSymbol(symbol: string): string {
  const s = (symbol || '').trim().toUpperCase().replace(/\.NS$/, '');
  return NSE_RENAMED[s] ?? s;
}

/** The two Indian indices shown on the stocks screen, by Yahoo ticker. */
export const NSE_INDICES: Readonly<Record<string, string>> = {
  '^NSEI': 'NIFTY 50',
  '^BSESN': 'SENSEX',
};

/** True for a Yahoo index ticker such as ^NSEI, which has no ".NS" listing. */
export function isIndexSymbol(symbol: string): boolean {
  return (symbol || '').startsWith('^');
}

/**
 * Yahoo chart ticker for a stock or index, ready for a URL path: 'TCS' → 'TCS.NS', '^NSEI' → '%5ENSEI',
 * and a BSE-only stock found by search keeps its own ticker ('SMALLCO.BO').
 */
export function yahooStockTicker(symbol: string): string {
  if (isIndexSymbol(symbol)) return encodeURIComponent(symbol);
  return /\.(BO|NS)$/.test(symbol) ? symbol : symbol + '.NS';
}

/** Name to show for a symbol: 'NIFTY 50' for ^NSEI, the symbol itself otherwise. */
export function displaySymbol(symbol: string): string {
  return NSE_INDICES[symbol] ?? symbol;
}
