import { StockChartComponent } from './stock-chart.component';

describe('StockChartComponent live updates', () => {
  const c = (t: number, close: number) => ({ time: t, open: close, high: close, low: close, close });

  it('moves the forming candle, starts the next one, and leaves older history alone', () => {
    const chart: any = Object.create(StockChartComponent.prototype);
    const update = jasmine.createSpy('update');
    chart.candleSer = { update };
    chart.ema9S = chart.ema20S = chart.ema50S = null;
    chart.candles = [c(60, 100), c(120, 101)];

    // Today's read: an old candle (ignored), the forming one moved, and a new one.
    chart.merge([c(0, 90), c(120, 102.5), c(180, 103)]);

    expect(chart.candles.map((x: any) => [x.time, x.close])).toEqual([[60, 100], [120, 102.5], [180, 103]]);
    expect(update.calls.allArgs().map((a: any[]) => a[0].time)).toEqual([120, 180]);
  });

  it('does nothing before the chart has loaded', () => {
    const chart: any = Object.create(StockChartComponent.prototype);
    chart.candleSer = null; chart.candles = [];
    expect(() => chart.merge([c(60, 1)])).not.toThrow();
  });
});
