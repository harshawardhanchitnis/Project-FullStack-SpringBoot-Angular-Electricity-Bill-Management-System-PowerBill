import { HttpClient, provideHttpClient, withInterceptors } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { ActivatedRouteSnapshot, Router, RouterStateSnapshot, UrlTree, provideRouter } from '@angular/router';
import { firstValueFrom } from 'rxjs';
import { AuthStore, authGuard, authInterceptor, guestGuard, roleGuard } from './auth';
import { Role, TokenResponse } from './models';

function session(token: string, role: Role = 'CUSTOMER', expiresIn = 900): TokenResponse {
  return {
    accessToken: token, tokenType: 'Bearer', expiresIn,
    user: { id: 'u1', email: 'a@example.test', fullName: 'Ananya K', mobileNumber: '9876543210', role,
      emailVerified: true, themePreference: 'SYSTEM', budgetAlerts: true },
  };
}

describe('AuthStore and authInterceptor', () => {
  let http: HttpTestingController;
  let store: AuthStore;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [provideRouter([]), provideHttpClient(withInterceptors([authInterceptor])), provideHttpClientTesting()],
    });
    http = TestBed.inject(HttpTestingController);
    store = TestBed.inject(AuthStore);
  });

  afterEach(() => http.verify());

  it('restores the session from the refresh cookie on start-up', async () => {
    const refresh = http.expectOne('/api/v1/auth/refresh');
    expect(refresh.request.headers.get('X-GridIQ-Session')).toBe('1');
    expect(refresh.request.headers.has('Authorization')).toBe(false);
    refresh.flush(session('first'));
    await store.ready;
    expect(store.signedIn()).toBe(true);
    expect(store.role()).toBe('CUSTOMER');
  });

  it('refreshes once for concurrent 401 responses and retries with the new token', async () => {
    http.expectOne('/api/v1/auth/refresh').flush(session('expired'));
    await store.ready;
    const client = TestBed.inject(HttpClient);
    const first = firstValueFrom(client.get<{ ok: boolean }>('/api/v1/bills'));
    const second = firstValueFrom(client.get<{ ok: boolean }>('/api/v1/payments'));

    for (const url of ['/api/v1/bills', '/api/v1/payments']) {
      const request = http.expectOne(url);
      expect(request.request.headers.get('Authorization')).toBe('Bearer expired');
      expect(request.request.headers.get('X-Request-Id')).toBeTruthy();
      request.flush({}, { status: 401, statusText: 'Unauthorized' });
    }
    await Promise.resolve();
    http.expectOne('/api/v1/auth/refresh').flush(session('fresh'));
    await new Promise((resolve) => setTimeout(resolve));
    for (const url of ['/api/v1/bills', '/api/v1/payments']) {
      const retry = http.expectOne(url);
      expect(retry.request.headers.get('Authorization')).toBe('Bearer fresh');
      retry.flush({ ok: true });
    }
    expect(await first).toEqual({ ok: true });
    expect(await second).toEqual({ ok: true });
  });

  it('signs out when the refresh cookie is no longer valid', async () => {
    http.expectOne('/api/v1/auth/refresh').flush(null, { status: 401, statusText: 'Unauthorized' });
    await store.ready;
    expect(store.signedIn()).toBe(false);
    expect(store.homeFor('SUPPORT_AGENT')).toBe('/ops/dashboard');
    expect(store.homeFor('CUSTOMER')).toBe('/app/dashboard');
  });
});

describe('AuthStore session lifecycle', () => {
  let http: HttpTestingController;
  let store: AuthStore;
  let router: Router;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [provideRouter([{ path: 'auth/login', children: [] }]), provideHttpClient(withInterceptors([authInterceptor])),
        provideHttpClientTesting()],
    });
    http = TestBed.inject(HttpTestingController);
    router = TestBed.inject(Router);
  });

  afterEach(() => {
    http.verify();
    vi.restoreAllMocks();
    vi.useRealTimers();
  });

  async function start(response: TokenResponse | null): Promise<void> {
    store = TestBed.inject(AuthStore);
    const refresh = http.expectOne('/api/v1/auth/refresh');
    if (response) refresh.flush(response);
    else refresh.flush(null, { status: 401, statusText: 'Unauthorized' });
    await store.ready;
  }

  it('signs in with credentials and exposes the role', async () => {
    await start(null);
    expect(store.signedIn()).toBe(false);
    expect(store.isStaff()).toBe(false);

    const login = store.login('agent@example.test', 'correct-horse-battery');
    const request = http.expectOne({ method: 'POST', url: '/api/v1/auth/login' });
    expect(request.request.body).toEqual({ email: 'agent@example.test', password: 'correct-horse-battery' });
    expect(request.request.headers.has('Authorization')).toBe(false);
    request.flush(session('agent-token', 'SUPPORT_AGENT'));

    expect((await login).role).toBe('SUPPORT_AGENT');
    expect(store.token()).toBe('agent-token');
    expect(store.isStaff()).toBe(true);
    expect(store.homeFor(store.role())).toBe('/ops/dashboard');
    expect(store.homeFor(null)).toBe('/auth/login');
  });

  it('shares one refresh request between concurrent callers', async () => {
    await start(null);
    const first = store.refresh();
    const second = store.refresh();
    http.expectOne('/api/v1/auth/refresh').flush(session('shared'));
    expect(await first).toBe(true);
    expect(await second).toBe(true);
    expect(store.token()).toBe('shared');
  });

  it('treats an empty refresh response as signed out', async () => {
    await start(session('old'));
    const refreshed = store.refresh();
    http.expectOne('/api/v1/auth/refresh').flush(null);
    expect(await refreshed).toBe(false);
    expect(store.token()).toBeNull();
    expect(store.user()).toBeNull();
  });

  it('refreshes the access token at 80% of its lifetime, but never sooner than 30 seconds', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    await start(session('first', 'CUSTOMER', 900));
    vi.advanceTimersByTime(719_000);
    http.expectNone('/api/v1/auth/refresh');
    vi.advanceTimersByTime(1000);
    const inFlight = store.refresh(); // joins the timer's request instead of sending another
    http.expectOne('/api/v1/auth/refresh').flush(session('second', 'CUSTOMER', 10));
    expect(await inFlight).toBe(true);
    expect(store.token()).toBe('second');

    vi.advanceTimersByTime(29_000);
    http.expectNone('/api/v1/auth/refresh');
    vi.advanceTimersByTime(1000);
    http.expectOne('/api/v1/auth/refresh').flush(null, { status: 401, statusText: 'Unauthorized' });
  });

  it('clears the session and returns to sign-in even when the logout call fails', async () => {
    await start(session('live'));
    const navigate = vi.spyOn(router, 'navigateByUrl').mockResolvedValue(true);
    const logout = store.logout();
    const request = http.expectOne({ method: 'POST', url: '/api/v1/auth/logout' });
    expect(request.request.headers.get('X-GridIQ-Session')).toBe('1');
    request.flush(null, { status: 503, statusText: 'Unavailable' });

    // The Sign out button calls this without a catch, so a failed server call must not reject.
    await expect(logout).resolves.toBeUndefined();
    expect(store.signedIn()).toBe(false);
    expect(navigate).toHaveBeenCalledWith('/auth/login');
  });

  it('keeps the return URL on expiry unless it points into the sign-in pages', async () => {
    await start(session('live'));
    const navigate = vi.spyOn(router, 'navigate').mockResolvedValue(true);
    store.expire('/app/bills?bill=b1');
    expect(store.signedIn()).toBe(false);
    expect(navigate).toHaveBeenLastCalledWith(['/auth/login'], { queryParams: { returnUrl: '/app/bills?bill=b1', expired: 1 } });

    store.expire('/auth/reset-password?token=x');
    expect(navigate).toHaveBeenLastCalledWith(['/auth/login'], { queryParams: { expired: 1 } });
    store.expire();
    expect(navigate).toHaveBeenLastCalledWith(['/auth/login'], { queryParams: { expired: 1 } });
  });
});

describe('authInterceptor', () => {
  let http: HttpTestingController;
  let client: HttpClient;
  let store: AuthStore;

  beforeEach(async () => {
    TestBed.configureTestingModule({
      providers: [provideRouter([{ path: 'auth/login', children: [] }]), provideHttpClient(withInterceptors([authInterceptor])),
        provideHttpClientTesting()],
    });
    http = TestBed.inject(HttpTestingController);
    client = TestBed.inject(HttpClient);
    store = TestBed.inject(AuthStore);
    http.expectOne('/api/v1/auth/refresh').flush(session('live'));
    await store.ready;
  });

  afterEach(() => {
    http.verify();
    vi.restoreAllMocks();
  });

  it('leaves requests outside the API untouched', () => {
    void firstValueFrom(client.get('/assets/i18n/en.json'));
    const request = http.expectOne('/assets/i18n/en.json');
    expect(request.request.headers.keys()).toEqual([]);
    request.flush({});
  });

  it('never sends the bearer token to the anonymous auth endpoints', () => {
    void firstValueFrom(client.post('/api/v1/auth/forgot-password', { email: 'a@example.test' }));
    const request = http.expectOne('/api/v1/auth/forgot-password');
    expect(request.request.headers.has('Authorization')).toBe(false);
    expect(request.request.headers.get('X-Request-Id')).toBeTruthy();
    request.flush(null);
  });

  it('passes other errors through without refreshing', async () => {
    const call = firstValueFrom(client.get('/api/v1/bills'));
    http.expectOne('/api/v1/bills').flush({ detail: 'Down' }, { status: 500, statusText: 'Server Error' });
    await expect(call).rejects.toMatchObject({ status: 500 });
    http.expectNone('/api/v1/auth/refresh');
  });

  it('does not refresh for a request that was sent without a token', async () => {
    vi.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true);
    store.expire();
    const call = firstValueFrom(client.get('/api/v1/bills'));
    const request = http.expectOne('/api/v1/bills');
    expect(request.request.headers.has('Authorization')).toBe(false);
    request.flush(null, { status: 401, statusText: 'Unauthorized' });
    await expect(call).rejects.toMatchObject({ status: 401 });
    http.expectNone('/api/v1/auth/refresh');
  });

  it('expires the session when the refresh after a 401 fails', async () => {
    const navigate = vi.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true);
    const call = firstValueFrom(client.get('/api/v1/bills'));
    http.expectOne('/api/v1/bills').flush(null, { status: 401, statusText: 'Unauthorized' });
    http.expectOne('/api/v1/auth/refresh').flush(null, { status: 401, statusText: 'Unauthorized' });
    await expect(call).rejects.toMatchObject({ status: 401 });
    expect(store.signedIn()).toBe(false);
    expect(navigate).toHaveBeenCalledWith(['/auth/login'], { queryParams: { returnUrl: '/', expired: 1 } });
  });
});

describe('route guards', () => {
  let http: HttpTestingController;
  let router: Router;
  const route = {} as ActivatedRouteSnapshot;
  const state = { url: '/app/bills?bill=b1' } as RouterStateSnapshot;

  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting()] });
    http = TestBed.inject(HttpTestingController);
    router = TestBed.inject(Router);
  });

  afterEach(() => http.verify());

  async function signIn(role: Role | null): Promise<void> {
    const auth = TestBed.inject(AuthStore);
    const refresh = http.expectOne('/api/v1/auth/refresh');
    if (role) refresh.flush(session('t', role));
    else refresh.flush(null, { status: 401, statusText: 'Unauthorized' });
    await auth.ready;
  }

  const url = (result: unknown) => (result instanceof UrlTree ? router.serializeUrl(result) : result);

  it('sends signed-out visitors to sign-in with a return URL', async () => {
    const pending = TestBed.runInInjectionContext(() => authGuard(route, state));
    await signIn(null);
    expect(url(await pending)).toBe('/auth/login?returnUrl=%2Fapp%2Fbills%3Fbill%3Db1');
    expect(await TestBed.runInInjectionContext(() => guestGuard(route, state))).toBe(true);
    expect(url(await TestBed.runInInjectionContext(() => roleGuard('CUSTOMER')(route, state)))).toBe('/auth/login');
  });

  it('lets a signed-in user through and keeps them out of the sign-in pages', async () => {
    await signIn('CUSTOMER');
    expect(await TestBed.runInInjectionContext(() => authGuard(route, state))).toBe(true);
    expect(url(await TestBed.runInInjectionContext(() => guestGuard(route, state)))).toBe('/app/dashboard');
  });

  it('sends a user without the required role to their own home page', async () => {
    await signIn('BILLING_OFFICER');
    expect(await TestBed.runInInjectionContext(() => roleGuard('BILLING_OFFICER', 'SUPER_ADMIN')(route, state))).toBe(true);
    expect(url(await TestBed.runInInjectionContext(() => roleGuard('CUSTOMER')(route, state)))).toBe('/ops/dashboard');
  });
});
