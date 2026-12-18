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
};

/** Current NSE symbol for a typed one, without the .NS suffix: 'TATAMOTORS' → 'TMPV'. */
export function currentNseSymbol(symbol: string): string {
  const s = (symbol || '').trim().toUpperCase().replace(/\.NS$/, '');
  return NSE_RENAMED[s] ?? s;
}
