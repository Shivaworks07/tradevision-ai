import { test, expect } from '@playwright/test';

/** A stock backtest in a real browser, with Yahoo and the API answered here. */
const user = {
  id: 'u1', firstName: 'Test', lastName: 'User', mobile: '', tradingPlatform: '',
  favoriteStocks: [], favoriteCryptos: [], favoriteForex: []
};

test('a stock backtest asks for the chosen years and shows its result', async ({ page }) => {
  const asked: URL[] = [];
  await page.route(url => url.pathname.startsWith('/api/'), route => {
    const headers = {
      'access-control-allow-origin': route.request().headers()['origin'] || '*',
      'access-control-allow-credentials': 'true',
      'access-control-allow-headers': '*',
      'access-control-allow-methods': 'GET,POST,OPTIONS'
    };
    if (route.request().method() === 'OPTIONS') return route.fulfill({ status: 204, headers });
    return route.fulfill({ headers, json: { success: true, data: route.request().url().endsWith('/user/profile') ? user : null } });
  });
  await page.route('**/yf-api/**', route => {
    const url = new URL(route.request().url());
    asked.push(url);
    const from = +url.searchParams.get('period1')!, to = +url.searchParams.get('period2')!;
    const times: number[] = [];
    for (let t = from; t < to; t += 86400) times.push(t);
    const price = times.map((_, i) => 100 + 10 * Math.sin(i / 9) + i * 0.05);
    return route.fulfill({ json: { chart: { result: [{ timestamp: times, indicators: { quote: [{
      open: price, high: price.map(p => p + 2), low: price.map(p => p - 2), close: price, volume: price.map(() => 1000)
    }] } }] } } });
  });

  await page.goto('/app/backtest');
  await page.getByRole('button', { name: '🇮🇳 Indian' }).click();
  await page.locator('select').nth(0).selectOption({ label: '2023' });
  await page.locator('select').nth(1).selectOption({ label: '2023' });
  await page.locator('.run-btn:not(.sweep-run)').click();

  await expect(page.locator('.results-tip')).toContainText('RELIANCE', { timeout: 30_000 });
  await expect(page.locator('.results-tip')).not.toContainText('candles present');
  expect(asked[0].searchParams.get('period2')).toBe(String(Date.UTC(2024, 0, 1) / 1000 - 1));
});
