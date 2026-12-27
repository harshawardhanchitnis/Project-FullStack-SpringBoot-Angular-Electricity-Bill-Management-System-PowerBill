import { expect, test } from '@playwright/test';
import { signIn, watchConsole } from './support';

test('serves the SPA with strict security headers and a clean console', async ({ page }) => {
  const errors = await watchConsole(page);
  const response = await page.goto('/auth/login');
  const headers = response!.headers();
  expect(headers['content-security-policy']).toContain("default-src 'self'");
  expect(headers['content-security-policy']).toContain("frame-ancestors 'none'");
  expect(headers['x-frame-options']).toBe('DENY');
  expect(headers['x-content-type-options']).toBe('nosniff');
  expect(headers['referrer-policy']).toBe('strict-origin-when-cross-origin');
  await expect(page.getByRole('heading', { name: 'Sign in' })).toBeVisible();
  expect(errors).toEqual([]);
});

test('compresses static files and keeps only content-hashed ones cached', async ({ request }) => {
  // Playwright decodes the body but leaves the Content-Encoding header as Nginx sent it.
  const index = await request.get('/');
  const script = /src="(main-[\w-]{8}\.js)"/.exec(await index.text())?.[1];
  expect(script, 'hashed main script in index.html').toBeTruthy();
  const files = [
    { path: '/', type: 'text/html', cache: 'no-cache' },
    { path: '/index.html', type: 'text/html', cache: 'no-cache' },
    { path: '/main-MISSING0.js', type: 'text/html', cache: 'no-cache' },
    { path: `/${script}`, type: 'javascript', cache: 'max-age=31536000' },
  ];
  for (const { path, type, cache } of files) {
    const response = await request.get(path, { headers: { 'Accept-Encoding': 'gzip' } });
    const headers = response.headers();
    expect(response.status(), path).toBe(200);
    expect(headers['content-type'], path).toContain(type);
    expect(headers['cache-control'], path).toBe(cache);
    expect(headers['content-security-policy'], path).toContain("default-src 'self'");
    expect(headers['x-frame-options'], path).toBe('DENY');
    expect(headers['x-content-type-options'], path).toBe('nosniff');
    expect(headers['referrer-policy'], path).toBe('strict-origin-when-cross-origin');
    // index.html is shorter than gzip_min_length.
    if (type !== 'javascript') continue;
    expect(headers['content-encoding'], path).toBe('gzip');
    expect(headers['vary'], path).toContain('Accept-Encoding');
  }
});

test('leaves API answers uncompressed with their own cache header', async ({ page }) => {
  const answer = page.waitForResponse((response) => response.url().includes('/api/v1/analytics/consumer/overview'));
  await signIn(page, 'customer07', /\/app\/dashboard$/);
  const response = await answer;
  const headers = await response.allHeaders();
  expect((await response.request().allHeaders())['accept-encoding']).toContain('gzip');
  expect(headers['content-type']).toContain('application/json');
  // Longer than gzip_min_length, so its size is not the reason it stays uncompressed.
  expect((await response.body()).length).toBeGreaterThan(1024);
  expect(headers['content-encoding']).toBeUndefined();
  expect(headers['cache-control']).toContain('no-store');
});

test('keeps management endpoints and the ML service off the public edge', async ({ request }) => {
  for (const path of ['/actuator/prometheus', '/ml/health', '/v3/api-docs', '/swagger-ui.html']) {
    expect((await request.get(path)).status(), path).toBe(404);
  }
  expect((await request.get('/actuator/health/readiness')).ok()).toBe(true);
});

test('returns correlated problem details and rejects foreign origins', async ({ request, baseURL }) => {
  const denied = await request.get('/api/v1/bills', { headers: { 'X-Request-Id': 'e2e-problem' } });
  expect(denied.status()).toBe(401);
  expect(denied.headers()['content-type']).toContain('application/problem+json');
  expect(await denied.json()).toMatchObject({ status: 401, correlationId: 'e2e-problem' });

  const body = { email: 'nobody@example.test', password: 'not-the-password' };
  const sameOrigin = await request.post('/api/v1/auth/login', { data: body, headers: { Origin: baseURL! } });
  expect(sameOrigin.status()).toBe(401);
  expect(await sameOrigin.json()).toMatchObject({ detail: 'Invalid email or password.' });
  const foreign = await request.post('/api/v1/auth/login', { data: body, headers: { Origin: 'https://attacker.example' } });
  expect(foreign.status()).toBe(403);
});

test('deep links fall back to the SPA and unknown pages show a 404 view', async ({ page }) => {
  await page.goto('/no-such-page');
  await expect(page.getByRole('heading', { name: 'Page not found' })).toBeVisible();
  await page.goto('/app/bills');
  await expect(page).toHaveURL(/\/auth\/login\?returnUrl=%2Fapp%2Fbills/);
});
