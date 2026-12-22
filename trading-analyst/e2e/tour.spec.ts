import { test, expect } from '@playwright/test';

/** The first-time tour: shown once to a new visitor, then never again on that browser. */
test.use({ storageState: { cookies: [], origins: [] } });

test('a first-time visitor gets the tour once', async ({ page }) => {
  const user = { id: 'u1', firstName: 'Test', lastName: 'User', mobile: '', tradingPlatform: '', favoriteStocks: [], favoriteCryptos: [], favoriteForex: [] };
  await page.route(url => url.pathname.startsWith('/api/'), route => {
    const path = new URL(route.request().url()).pathname.replace(/^\/api(\/v1)?/, '');
    return route.fulfill({ json: { success: true, message: 'Done.', data: path === '/user/profile' ? user : null } });
  });
  await page.goto('/app/broker');

  // The dialog is named after its current step, so it is found by name only at the start.
  await expect(page.getByRole('dialog', { name: 'Welcome to TradeVision 360' })).toBeVisible();
  const tour = page.getByRole('dialog');
  for (let i = 0; i < 4; i++) await tour.getByRole('button', { name: 'Next' }).click();
  await tour.getByRole('button', { name: 'Start' }).click();
  await expect(tour).toBeHidden();
  expect(await page.evaluate(() => localStorage.getItem('tv_tour_done'))).toBe('1');

  await page.reload();
  await expect(page.getByLabel('Connection mode')).toBeVisible();
  await expect(page.getByRole('dialog', { name: 'Welcome to TradeVision 360' })).toHaveCount(0);
});
