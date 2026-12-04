import { APIRequestContext, Page, expect } from '@playwright/test';

export const DEMO_PASSWORD = process.env['E2E_DEMO_PASSWORD'] ?? '';
/** Mailpit's HTTP API on the Compose stack; set E2E_MAILPIT_URL when MAILPIT_PORT is not 8025. */
export const MAILPIT_URL = process.env['E2E_MAILPIT_URL'] ?? 'http://127.0.0.1:8025';

export function demoEmail(name: string): string {
  return `${name}@demo.powerbill.invalid`;
}

/** Collects uncaught errors and console errors so each journey can assert a clean console. */
export async function watchConsole(page: Page): Promise<string[]> {
  const errors: string[] = [];
  page.on('pageerror', (error) => errors.push(error.message));
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push(message.text());
  });
  // Some browser errors, such as "ResizeObserver loop completed with undelivered notifications", reach window.onerror
  // without an Error object and without a console message, so forward every window error event to the console.
  await page.addInitScript(() =>
    window.addEventListener('error', (event) => console.error(`window error: ${event.message}`)),
  );
  return errors;
}

/** Waits for the page's charts to draw, then nudges the viewport so every chart's resize observer fires. */
export async function exerciseCharts(page: Page): Promise<void> {
  await expect(page.locator('canvas').first()).toBeVisible();
  const size = page.viewportSize();
  if (size) {
    await page.setViewportSize({ width: size.width - 17, height: size.height });
    await page.setViewportSize(size);
  }
  await page.evaluate(() => new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(resolve))));
}

export async function signIn(page: Page, name: string, landing: RegExp): Promise<void> {
  if (!DEMO_PASSWORD) throw new Error('Set E2E_DEMO_PASSWORD to the DEMO_PASSWORD used by the Compose stack.');
  await signInAs(page, demoEmail(name), DEMO_PASSWORD, landing);
}

export async function signInAs(page: Page, email: string, password: string, landing: RegExp): Promise<void> {
  await page.goto('/auth/login');
  await page.getByLabel('Email').fill(email);
  await page.getByLabel('Password', { exact: true }).fill(password);
  await page.getByRole('button', { name: 'Sign in', exact: true }).click();
  await expect(page).toHaveURL(landing);
}

/** Reads the token from the newest verification email sent to an address, polling Mailpit for up to 10 seconds. */
export async function mailToken(request: APIRequestContext, email: string): Promise<string> {
  for (let attempt = 0; attempt < 40; attempt++) {
    const search = await request.get(`${MAILPIT_URL}/api/v1/search`, { params: { query: `to:"${email}"` } });
    const messages: { ID: string; Subject: string }[] = (await search.json()).messages ?? [];
    const welcome = messages.find((message) => message.Subject === 'Welcome to PowerBill GridIQ');
    if (welcome) {
      const detail = await (await request.get(`${MAILPIT_URL}/api/v1/message/${welcome.ID}`)).json();
      const token = /#token=([A-Za-z0-9_-]{43})/.exec(detail.Text)?.[1];
      if (token) return token;
    }
    await new Promise((resolve) => setTimeout(resolve, 250));
  }
  throw new Error(`No verification email reached Mailpit for ${email}`);
}

export async function expectNoHorizontalScroll(page: Page): Promise<void> {
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
  expect(overflow).toBeLessThanOrEqual(1);
}
