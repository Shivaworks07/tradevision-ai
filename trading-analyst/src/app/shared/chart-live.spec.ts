import { isAwayFromLive, scrollToLive } from './chart-live';

function fakeChart(pos: number) {
  const ts = { scrollPosition: () => pos, scrollToRealTime: jasmine.createSpy('scrollToRealTime') };
  return { chart: { timeScale: () => ts } as any, ts };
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
  });

  it('ignores a chart that was already removed', () => {
    const gone = { timeScale: () => { throw new Error('Object is disposed'); } } as any;
    expect(isAwayFromLive(gone)).toBeFalse();
    expect(() => scrollToLive(gone)).not.toThrow();
  });
});
