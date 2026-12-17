import { test, expect, Page } from '@playwright/test';
import { existsSync, readFileSync } from 'node:fs';

/**
 * Sign-up against a running backend (local profile, which prints OTPs to its console).
 * BACKEND_LOG is that console output; without it the sign-up test is skipped.
 */
const backendLog = process.env['BACKEND_LOG'];

async function openAuth(page: Page) {
  await page.goto('/');
  await page.getByRole('button', { name: 'Login / Register' }).click();
}

function latestOtp(): string | undefined {
  if (!backendLog || !existsSync(backendLog)) return undefined;
  return [...readFileSync(backendLog, 'utf8').matchAll(/OTP for \S+: (\d{6})/g)].at(-1)?.[1];
}

test('landing page opens the sign-in dialog', async ({ page }) => {
  await openAuth(page);
  await expect(page.getByPlaceholder('Enter your email address')).toBeVisible();
});

test('a new user can register with an emailed code and reach the app', async ({ page }) => {
  test.skip(!backendLog, 'needs a running backend and BACKEND_LOG');
  await openAuth(page);
  await page.getByRole('button', { name: 'Create Account' }).click();
  await page.getByPlaceholder('First name').fill('Test');
  await page.getByPlaceholder('Enter your email address').fill(`e2e-${Date.now()}@example.com`);
  await page.getByRole('button', { name: /Send OTP/ }).click();
  await expect(page.getByRole('heading', { name: 'Check your email' })).toBeVisible();

  await expect.poll(latestOtp).toBeDefined();
  const digits = latestOtp()!.split('');
  for (let i = 0; i < digits.length; i++) await page.locator(`#otp${i}`).pressSequentially(digits[i]);

  await expect(page).toHaveURL(/\/app\/stocks/);
  // The session must survive a reload (cookie-based refresh).
  await page.reload();
  await expect(page).toHaveURL(/\/app\/stocks/);
});
