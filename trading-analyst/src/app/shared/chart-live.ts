import { IChartApi } from 'lightweight-charts';

/**
 * True when the newest candle is off the right edge of the chart, i.e. the user has scrolled
 * back into older candles. The time scale's scroll position is how many bars the newest candle
 * sits from the right edge: 0 at the live edge, negative once scrolled back. One bar of slack
 * keeps a tiny drag from counting.
 */
export function isAwayFromLive(chart: IChartApi | null | undefined): boolean {
  if (!chart) return false;
  try { return chart.timeScale().scrollPosition() < -1; } catch { return false; }
}

/** Scrolls charts back to their newest candle, keeping how many candles the user zoomed to. */
export function scrollToLive(...charts: (IChartApi | null | undefined)[]): void {
  for (const c of charts) { try { c?.timeScale().scrollToRealTime(); } catch { /* chart removed */ } }
  fitPrices(...charts);
}

/**
 * Fits the price axis to the candles again. Dragging the axis, or brushing it while scrolling a phone, fixes its
 * range for good, so once other prices are drawn (another coin or timeframe, rupees for dollars) they would all be
 * outside it and the chart looks empty.
 */
export function fitPrices(...charts: (IChartApi | null | undefined)[]): void {
  for (const c of charts) { try { c?.priceScale('right').applyOptions({ autoScale: true }); } catch { /* chart removed */ } }
}
