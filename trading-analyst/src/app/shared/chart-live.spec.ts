import { createChart, LineSeries } from 'lightweight-charts';
import { fitPrices, isAwayFromLive, scrollToLive } from './chart-live';

function fakeChart(pos: number) {
  const ts = { scrollPosition: () => pos, scrollToRealTime: jasmine.createSpy('scrollToRealTime') };
  const prices = { applyOptions: jasmine.createSpy('applyOptions') };
  return { chart: { timeScale: () => ts, priceScale: () => prices } as any, ts, prices };
}

describe('chart-live', () => {
  it('counts the chart as away from live only once the newest candle is more than a bar off screen', () => {
    expect(isAwayFromLive(fakeChart(0).chart)).toBeFalse();
    expect(isAwayFromLive(fakeChart(3).chart)).toBeFalse();     // space to the right of the newest candle
    expect(isAwayFromLive(fakeChart(-0.6).chart)).toBeFalse();  // a tiny drag
    expect(isAwayFromLive(fakeChart(-25).chart)).toBeTrue();
    expect(isAwayFromLive(null)).toBeFalse();
  });

  it('scrolls every given chart to its newest candle and skips missing ones', () => {
    const a = fakeChart(-25), b = fakeChart(-25);
    scrollToLive(a.chart, null, b.chart, undefined);
    expect(a.ts.scrollToRealTime).toHaveBeenCalled();
    expect(b.ts.scrollToRealTime).toHaveBeenCalled();
    expect(a.prices.applyOptions).withContext('newer candles may be outside a range set by hand').toHaveBeenCalledWith({ autoScale: true });
  });

  it('fits the axis to new prices after the user had fixed its range (a coin in dollars, then in rupees)', async () => {
    const drawn = () => new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r)));   // the chart scales as it paints
    const el = document.body.appendChild(document.createElement('div'));
    const chart = createChart(el, { width: 300, height: 200 }), line = chart.addSeries(LineSeries);
    const draw = (rate: number) => line.setData([1, 2, 3].map(i => ({ time: i * 60 as any, value: (0.15 + i / 1000) * rate })));
    draw(1);
    await drawn();
    chart.priceScale('right').setVisibleRange({ from: 0.14, to: 0.18 });   // what dragging the axis does
    draw(92.89);
    await drawn();
    expect(line.priceToCoordinate(0.152 * 92.89)!).withContext('above the top of the chart').toBeLessThan(0);
    fitPrices(chart, null);
    await drawn();
    const y = line.priceToCoordinate(0.152 * 92.89)!;
    expect(y).toBeGreaterThan(0);
    expect(y).toBeLessThan(200);
    chart.remove(); el.remove();
    expect(() => fitPrices(chart)).not.toThrow();
  });

  it('ignores a chart that was already removed', () => {
    const gone = { timeScale: () => { throw new Error('Object is disposed'); } } as any;
    expect(isAwayFromLive(gone)).toBeFalse();
    expect(() => scrollToLive(gone)).not.toThrow();
  });
});
