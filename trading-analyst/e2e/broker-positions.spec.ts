import { test, expect, Page, Request } from '@playwright/test';

/**
 * Broker connection, resume and positions screens in a real browser. The API is answered
 * here, because these flows otherwise need real exchange keys: what is tested is that the
 * screens render and send the right requests.
 */
const user = {
  id: 'u1', firstName: 'Test', lastName: 'User', mobile: '', tradingPlatform: '',
  favoriteStocks: [], favoriteCryptos: [], favoriteForex: []
};
const credential = { id: 'c1', broker: 'BINANCE', mode: 'TESTNET', keyHint: 'ab12', status: 'ACTIVE' };

async function mockApi(page: Page, overrides: Record<string, unknown> = {}): Promise<Request[]> {
  const posts: Request[] = [];
  const data: Record<string, unknown> = {
    '/user/profile': user,
    '/broker/list': [credential],
    '/broker/c1/balance': [],
    '/broker/orders/history': { items: [], total: 0 },
    '/broker/risk-profile/c1': { autoTradeEnabled: true, enabledSymbols: ['BTCUSDT'], tradingHalted: true, haltReason: 'Max drawdown reached' },
    '/positions/c1': { items: [], total: 0 },
    '/positions/credential/c1/incidents': [],
    ...overrides
  };
  await page.route(url => url.pathname.startsWith('/api/'), async route => {
    const request = route.request();
    const headers = {
      'access-control-allow-origin': request.headers()['origin'] || '*',
      'access-control-allow-credentials': 'true',
      'access-control-allow-headers': '*',
      'access-control-allow-methods': 'GET,POST,PUT,DELETE,OPTIONS'
    };
    if (request.method() === 'OPTIONS') return route.fulfill({ status: 204, headers });
    if (request.method() !== 'GET') posts.push(request);
    const path = new URL(request.url()).pathname.replace(/^\/api(\/v1)?/, '');
    return route.fulfill({ headers, json: { success: true, message: 'Done.', data: data[path] ?? null } });
  });
  return posts;
}

const sent = (posts: Request[], path: string) => posts.find(r => new URL(r.url()).pathname.endsWith(path));

test('a paper connection can be added', async ({ page }) => {
  const posts = await mockApi(page, { '/broker/list': [] });
  await page.goto('/app/broker');
  await page.getByLabel('Connection mode').selectOption('PAPER');
  await page.getByPlaceholder('API Key', { exact: true }).fill('key');
  await page.getByPlaceholder('API Secret', { exact: true }).fill('secret');
  await page.getByRole('button', { name: 'Connect', exact: true }).click();

  await expect.poll(() => sent(posts, '/broker/connect')?.postDataJSON()).toMatchObject({ mode: 'PAPER', apiKey: 'key' });
});

test('resume can restart drawdown after a withdrawal', async ({ page }) => {
  const posts = await mockApi(page);
  await page.goto('/app/broker');
  await expect(page.getByText('Halted: Max drawdown reached')).toBeVisible();
  await page.getByLabel(/I withdrew funds/).check();
  await page.getByRole('button', { name: 'Resume' }).click();

  await expect.poll(() => sent(posts, '/risk-profile/c1/resume')?.postDataJSON()).toEqual({ restartDrawdown: 'true' });
});

test('close all sells only after the user confirms', async ({ page }) => {
  const posts = await mockApi(page);
  await page.goto('/app/positions');

  page.once('dialog', dialog => dialog.dismiss());
  await page.getByRole('button', { name: 'Close all positions' }).click();
  expect(sent(posts, '/close-all')).toBeUndefined();

  page.once('dialog', dialog => dialog.accept());
  await page.getByRole('button', { name: 'Close all positions' }).click();
  await expect.poll(() => sent(posts, '/positions/credential/c1/close-all')?.method()).toBe('POST');
});

test('a critical incident can be resolved with a note', async ({ page }) => {
  const posts = await mockApi(page, {
    '/positions/credential/c1/incidents': [
      { id: 'i1', severity: 'CRITICAL', type: 'PROTECTION_FAILED', symbol: 'BTCUSDT', message: 'No stop-loss', createdAt: '2026-01-01T00:00:00' }
    ]
  });
  await page.goto('/app/positions');
  await page.getByPlaceholder('What did you check or fix?').fill('Sold by hand');
  await page.getByRole('button', { name: 'Mark resolved' }).click();

  await expect.poll(() => sent(posts, '/incidents/i1/resolve')?.postDataJSON()).toEqual({ note: 'Sold by hand' });
});
