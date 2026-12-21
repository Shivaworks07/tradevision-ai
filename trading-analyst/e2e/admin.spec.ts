import { test, expect, Page, Request } from '@playwright/test';

/** The admin screens in a real browser, with the API answered here. */
const admin = { id: 'a1', firstName: 'Admin', lastName: '', email: 'boss@example.com', role: 'ADMIN', favoriteStocks: [], favoriteCryptos: [], favoriteForex: [] };
const account = (n: number) => ({
  user: { id: `u${n}`, firstName: `User${n}`, lastName: '', email: `user${n}@example.com`, role: 'USER', verified: true, createdAt: '2026-01-01T00:00:00' },
  loggedIn: true, activeNow: false, blocked: false
});

async function mockApi(page: Page): Promise<Request[]> {
  const seen: Request[] = [];
  let signedIn = false;
  await page.route(url => url.pathname.startsWith('/api/'), async route => {
    const request = route.request();
    const headers = {
      'access-control-allow-origin': request.headers()['origin'] || '*',
      'access-control-allow-credentials': 'true',
      'access-control-allow-headers': '*',
      'access-control-allow-methods': 'GET,POST,PATCH,OPTIONS'
    };
    if (request.method() === 'OPTIONS') return route.fulfill({ status: 204, headers });
    seen.push(request);
    const url = new URL(request.url());
    const path = url.pathname.replace(/^\/api(\/v1)?/, '');
    const reply = (data: unknown, success = true, message = 'OK') => route.fulfill({ headers, json: { success, message, data } });
    if (path === '/auth/admin/login') {
      const body = request.postDataJSON();
      if (body.password !== 'right-password') return reply(null, false, 'Wrong email or password.');
      if (!body.code) return reply({ codeRequired: true }, true, 'We emailed a sign-in code to the admin address.');
      signedIn = body.code === '246810';
      return signedIn ? reply({ user: admin }) : reply(null, false, 'Invalid OTP. Please check and try again.');
    }
    if (path === '/user/profile') return signedIn ? reply(admin) : reply(null, false);
    const p = Number(url.searchParams.get('page') || 0);
    if (path === '/admin/console/users') {
      return reply({ items: Array.from({ length: p === 0 ? 20 : 5 }, (_, i) => account(p * 20 + i)), page: p, size: 20, total: 25 });
    }
    if (path === '/admin/console/user-stats') return reply({ registered: 25, verified: 25, loggedIn: 25, activeNow: 0, activeToday: 3, blocked: 0 });
    if (path === '/admin/console/users/u0') {
      return reply({ account: account(0), connections: [], openPositions: 2, closedPositions: 1, orders: 4, signals: 9, openIncidents: 0 });
    }
    return reply(null);
  });
  return seen;
}

test('admin signs in, pages through users and opens one', async ({ page }) => {
  const seen = await mockApi(page);
  await page.goto('/admin');
  await expect(page).toHaveURL(/admin-login/);

  await page.getByLabel('Email').fill('boss@example.com');
  await page.getByLabel('Password').fill('nope');
  await page.getByRole('button', { name: 'Continue' }).click();
  await expect(page.getByRole('alert')).toHaveText('Wrong email or password.');

  // The right password only sends a code; the session starts with the code.
  await page.getByLabel('Password').fill('right-password');
  await page.getByRole('button', { name: 'Continue' }).click();
  await expect(page.getByText(/emailed a 6-digit code/)).toBeVisible();
  await page.getByLabel('Code').fill('111111');
  await page.getByRole('button', { name: 'Sign in' }).click();
  await expect(page.getByRole('alert')).toContainText('Invalid OTP');
  await page.getByLabel('Code').fill('246810');
  await page.getByRole('button', { name: 'Sign in' }).click();
  await expect(page.getByText('TradeVision 360 Admin')).toBeVisible();

  await page.getByRole('button', { name: 'Users', exact: true }).click();
  await expect(page.getByText('Page 1 of 2 · 25 records')).toBeVisible();
  await expect(page.locator('tbody tr')).toHaveCount(20);
  await page.getByRole('button', { name: 'Next →' }).click();
  await expect(page.locator('tbody tr')).toHaveCount(5);
  expect(seen.some(r => r.url().includes('/admin/console/users?') && r.url().includes('page=1'))).toBe(true);

  await page.getByRole('button', { name: '← Prev' }).click();
  await page.getByRole('cell', { name: 'user0@example.com' }).click();
  await expect(page.getByText('2 open, 1 closed')).toBeVisible();

  page.once('dialog', dialog => dialog.accept());
  await page.getByRole('button', { name: 'Block user' }).click();
  await expect.poll(() => seen.some(r => r.method() === 'POST' && r.url().includes('/users/u0/blocked?value=true'))).toBe(true);
});
