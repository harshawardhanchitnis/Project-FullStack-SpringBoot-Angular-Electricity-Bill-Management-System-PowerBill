import { HttpErrorResponse, provideHttpClient, withInterceptors } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { AuthStore, authInterceptor } from './auth';
import { Notification, Profile, Theme, TokenResponse } from './models';
import { NotificationStore, ThemeStore, Toasts, problemMessage } from './ui-state';

function profile(themePreference: Theme = 'SYSTEM'): Profile {
  return { id: 'u1', email: 'a@example.test', fullName: 'Ananya K', mobileNumber: '9876543210', role: 'CUSTOMER',
    emailVerified: true, themePreference, budgetAlerts: true };
}

function session(themePreference: Theme = 'SYSTEM'): TokenResponse {
  return { accessToken: 'token-1', tokenType: 'Bearer', expiresIn: 900, user: profile(themePreference) };
}

function notification(id: string, title = `Title ${id}`): Notification {
  return { id, category: 'BILL', title, message: `Message ${id}`, link: null, isRead: false, createdAt: '2026-11-20T10:00:00Z' };
}

function configure(): HttpTestingController {
  TestBed.configureTestingModule({
    providers: [provideRouter([{ path: 'auth/login', children: [] }]), provideHttpClient(withInterceptors([authInterceptor])),
      provideHttpClientTesting()],
  });
  return TestBed.inject(HttpTestingController);
}

describe('problemMessage', () => {
  const failure = (status: number, error: unknown = null) => new HttpErrorResponse({ status, error, url: '/api/v1/x' });

  it('explains a network failure separately from server errors', () => {
    expect(problemMessage(failure(0))).toBe('The service is unreachable. Check your connection and try again.');
  });

  it('prefers the first field error, then the RFC 9457 detail', () => {
    expect(problemMessage(failure(400, { detail: 'Validation failed', fieldErrors: { email: 'must be valid', name: 'required' } })))
      .toBe('email: must be valid');
    expect(problemMessage(failure(409, { detail: 'The bill was already paid.', fieldErrors: {} }))).toBe('The bill was already paid.');
  });

  it('falls back when the body carries no usable message', () => {
    expect(problemMessage(failure(429, { detail: '' }))).toBe('Too many requests. Wait a moment and try again.');
    expect(problemMessage(failure(500, '<html>Bad gateway</html>'), 'Bills could not be loaded.')).toBe('Bills could not be loaded.');
    expect(problemMessage(new Error('boom'))).toBe('Something went wrong. Try again.');
    expect(problemMessage(undefined, 'Custom')).toBe('Custom');
  });
});

describe('Toasts', () => {
  let toasts: Toasts;

  beforeEach(() => {
    vi.useFakeTimers({ toFake: ['setTimeout'] });
    toasts = TestBed.inject(Toasts);
  });

  afterEach(() => vi.useRealTimers());

  it('shows at most four toasts, newest last', () => {
    for (const message of ['one', 'two', 'three', 'four', 'five']) toasts.show(message);
    expect(toasts.items().map((toast) => toast.message)).toEqual(['two', 'three', 'four', 'five']);
    expect(new Set(toasts.items().map((toast) => toast.id)).size).toBe(4);
  });

  it('dismisses each toast after its own timeout or on request', () => {
    toasts.success('Saved');
    toasts.error(new HttpErrorResponse({ status: 400, error: { detail: 'Amount is too high' } }));
    toasts.show('Heads up', 'info', 1000);
    expect(toasts.items().map((toast) => [toast.kind, toast.message])).toEqual([
      ['success', 'Saved'], ['error', 'Amount is too high'], ['info', 'Heads up'],
    ]);

    vi.advanceTimersByTime(1000);
    expect(toasts.items().map((toast) => toast.message)).toEqual(['Saved', 'Amount is too high']);
    vi.advanceTimersByTime(4000);
    expect(toasts.items().map((toast) => toast.message)).toEqual(['Amount is too high']);

    toasts.dismiss(toasts.items()[0].id);
    expect(toasts.items()).toEqual([]);
  });

  it('keeps an error toast on screen longer than a success toast', () => {
    toasts.error(new Error('hidden detail'), 'Payment failed.');
    expect(toasts.items()[0]).toMatchObject({ kind: 'error', message: 'Payment failed.' });
    vi.advanceTimersByTime(6999);
    expect(toasts.items()).toHaveLength(1);
    vi.advanceTimersByTime(1);
    expect(toasts.items()).toEqual([]);
  });
});

describe('ThemeStore', () => {
  let http: HttpTestingController;
  const root = document.documentElement;

  beforeEach(() => {
    localStorage.clear();
    root.removeAttribute('data-theme');
    http = configure();
  });

  afterEach(() => {
    http.verify();
    vi.restoreAllMocks();
    localStorage.clear();
    root.removeAttribute('data-theme');
    Reflect.deleteProperty(window, 'matchMedia');
  });

  async function signedOut(): Promise<ThemeStore> {
    const theme = TestBed.inject(ThemeStore);
    http.expectOne('/api/v1/auth/refresh').flush(null, { status: 401, statusText: 'Unauthorized' });
    await TestBed.inject(AuthStore).ready;
    TestBed.tick();
    return theme;
  }

  it('restores a stored choice and ignores unknown values', async () => {
    localStorage.setItem('gridiq-theme', 'DARK');
    const theme = await signedOut();
    expect(theme.theme()).toBe('DARK');
    expect(root.getAttribute('data-theme')).toBe('dark');
    expect(theme.dark()).toBe(true);

    TestBed.resetTestingModule();
    localStorage.setItem('gridiq-theme', 'PURPLE');
    http = configure();
    expect((await signedOut()).theme()).toBe('SYSTEM');
  });

  it('applies and remembers a choice locally while signed out', async () => {
    const theme = await signedOut();
    await theme.choose('LIGHT');
    TestBed.tick();
    expect(localStorage.getItem('gridiq-theme')).toBe('LIGHT');
    expect(root.getAttribute('data-theme')).toBe('light');
    expect(theme.dark()).toBe(false);

    await theme.choose('SYSTEM');
    TestBed.tick();
    expect(root.hasAttribute('data-theme')).toBe(false);
  });

  it('follows the operating system setting in SYSTEM mode, including later changes', async () => {
    let listener: (() => void) | undefined;
    const media = { matches: true, addEventListener: (_type: string, callback: () => void) => (listener = callback) };
    Object.defineProperty(window, 'matchMedia', { configurable: true, value: () => media });
    const theme = await signedOut();
    expect(theme.dark()).toBe(true);

    media.matches = false;
    listener!();
    expect(theme.dark()).toBe(false);
  });

  it('still works when storage is blocked', async () => {
    vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => { throw new DOMException('Blocked', 'SecurityError'); });
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => { throw new DOMException('Blocked', 'SecurityError'); });
    const theme = await signedOut();
    expect(theme.theme()).toBe('SYSTEM');
    await theme.choose('DARK');
    TestBed.tick();
    expect(root.getAttribute('data-theme')).toBe('dark');
  });

  it('adopts the signed-in profile preference and saves a new choice to the profile', async () => {
    const theme = TestBed.inject(ThemeStore);
    const auth = TestBed.inject(AuthStore);
    http.expectOne('/api/v1/auth/refresh').flush(session('DARK'));
    await auth.ready;
    TestBed.tick();
    expect(theme.theme()).toBe('DARK');

    const saved = theme.choose('LIGHT');
    // While the save is in flight, the profile still says DARK; the new choice must not be reverted.
    TestBed.tick();
    expect(theme.theme()).toBe('LIGHT');
    const patch = http.expectOne({ method: 'PATCH', url: '/api/v1/auth/me/preferences' });
    expect(patch.request.body).toEqual({ theme: 'LIGHT' });
    expect(patch.request.headers.get('Authorization')).toBe('Bearer token-1');
    patch.flush(profile('LIGHT'));
    await saved;
    TestBed.tick();
    expect(auth.user()?.themePreference).toBe('LIGHT');
    expect(theme.theme()).toBe('LIGHT');
    expect(root.getAttribute('data-theme')).toBe('light');
    expect(localStorage.getItem('gridiq-theme')).toBe('LIGHT');
  });
});

describe('NotificationStore', () => {
  let http: HttpTestingController;
  let store: NotificationStore;
  let toasts: Toasts;

  beforeEach(() => {
    http = configure();
    store = TestBed.inject(NotificationStore);
    toasts = TestBed.inject(Toasts);
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    vi.useRealTimers();
  });

  describe('event parsing', () => {
    beforeEach(async () => {
      vi.useFakeTimers({ toFake: ['setTimeout'] });
      http.expectOne('/api/v1/auth/refresh').flush(null, { status: 401, statusText: 'Unauthorized' });
      await TestBed.inject(AuthStore).ready;
    });

    it('joins multi-line data, accepts data without a space and shows a toast', () => {
      store.handle('event: notification\ndata: {"notification":\ndata:{"id":"n1","title":"Bill ready","message":"₹1,200 due"},"unread":2}');
      expect(store.items().map((item) => item.id)).toEqual(['n1']);
      expect(store.unread()).toBe(2);
      expect(toasts.items().map((toast) => toast.message)).toEqual(['Bill ready: ₹1,200 due']);
    });

    it('moves a repeated notification to the top instead of duplicating it', () => {
      for (const id of ['n1', 'n2', 'n1']) {
        store.handle(`event: notification\ndata: ${JSON.stringify({ notification: notification(id) })}`);
      }
      expect(store.items().map((item) => item.id)).toEqual(['n1', 'n2']);
    });

    it('keeps the newest fifty notifications', () => {
      for (let index = 1; index <= 55; index++) {
        store.handle(`event: notification\ndata: ${JSON.stringify({ notification: notification(`n${index}`) })}`);
      }
      expect(store.items()).toHaveLength(50);
      expect(store.items()[0].id).toBe('n55');
      expect(store.items().at(-1)?.id).toBe('n6');
    });

    it('only updates the count for other events and ignores frames without an object payload', () => {
      store.handle(`data: ${JSON.stringify({ notification: notification('n1'), unread: 4 })}`);
      expect(store.items()).toEqual([]);
      expect(store.unread()).toBe(4);

      store.handle('event: notification\ndata: 7');
      store.handle('event: notification\ndata: null');
      store.handle('event: notification');
      store.handle(': keep-alive comment');
      store.handle('event: notification\ndata: {"notification":{"id":42,"title":"Bad"}}');
      expect(store.items()).toEqual([]);
      expect(store.unread()).toBe(4);
      expect(toasts.items()).toEqual([]);
    });
  });

  describe('while signed in', () => {
    let pushes: ((text: string) => void)[];
    let signals: AbortSignal[];

    beforeEach(async () => {
      pushes = [];
      signals = [];
      vi.stubGlobal('fetch', vi.fn((_url: string, init: RequestInit) => {
        signals.push(init.signal!);
        const body = new ReadableStream<Uint8Array>({
          start(controller) {
            const encoder = new TextEncoder();
            pushes.push((text) => controller.enqueue(encoder.encode(text)));
            init.signal!.addEventListener('abort', () => controller.error(new DOMException('Aborted', 'AbortError')));
          },
        });
        return Promise.resolve({ ok: true, status: 200, body } as unknown as Response);
      }));
      http.expectOne('/api/v1/auth/refresh').flush(session());
      await TestBed.inject(AuthStore).ready;
      TestBed.tick();
      http.expectOne('/api/v1/notifications?limit=30').flush({ items: [notification('n1'), { ...notification('n0'), isRead: true }], unread: 1 });
      await vi.waitFor(() => expect(store.live()).toBe(true));
    });

    afterEach(() => http.verify());

    it('loads the inbox and opens an authenticated event stream', () => {
      expect(store.items().map((item) => item.id)).toEqual(['n1', 'n0']);
      expect(store.unread()).toBe(1);
      expect(fetch).toHaveBeenCalledWith('/api/v1/notifications/stream', expect.objectContaining({
        headers: { Authorization: 'Bearer token-1', Accept: 'text/event-stream' },
      }));
    });

    it('parses events split across chunks with CRLF line endings', async () => {
      const frame = `event: notification\r\ndata: ${JSON.stringify({ notification: notification('n2'), unread: 2 })}\r\n\r\n`;
      pushes[0](frame.slice(0, 25));
      pushes[0](frame.slice(25) + 'event: unread\r\ndata: {"unread":5}\r\n\r\n');
      await vi.waitFor(() => expect(store.unread()).toBe(5));
      expect(store.items().map((item) => item.id)).toEqual(['n2', 'n1', 'n0']);
    });

    it('keeps an event whole when a chunk ends between CR and LF', async () => {
      const frame = `event: notification\r\ndata: ${JSON.stringify({ notification: notification('n3'), unread: 3 })}\r\n\r\n`;
      const split = frame.indexOf('\r\n') + 1;
      pushes[0](frame.slice(0, split));
      pushes[0](frame.slice(split));
      await vi.waitFor(() => expect(store.unread()).toBe(3));
      expect(store.items()[0].id).toBe('n3');
    });

    it('marks one notification read, skipping ones already read', async () => {
      await store.markRead(store.items()[1]);
      const read = store.markRead(store.items()[0]);
      http.expectOne({ method: 'PATCH', url: '/api/v1/notifications/n1/read' }).flush({ unread: 0 });
      await read;
      expect(store.items().every((item) => item.isRead)).toBe(true);
      expect(store.unread()).toBe(0);
    });

    it('marks everything read', async () => {
      const done = store.markAllRead();
      http.expectOne({ method: 'PATCH', url: '/api/v1/notifications/read-all' }).flush(null);
      await done;
      expect(store.items().every((item) => item.isRead)).toBe(true);
      expect(store.unread()).toBe(0);
    });

    it('closes the stream and forgets the inbox on sign-out', async () => {
      TestBed.inject(AuthStore).expire();
      TestBed.tick();
      expect(signals[0].aborted).toBe(true);
      expect(store.items()).toEqual([]);
      expect(store.unread()).toBe(0);
      expect(store.live()).toBe(false);
    });
  });

  describe('reconnecting', () => {
    const REPLACED = 'event:ready\ndata:{"unread":0}\n\nevent:replaced\ndata:{}\n\n';
    const realTimeout = setTimeout;
    let streams: ReadableStreamDefaultController<Uint8Array>[];
    let hidden: boolean;

    beforeEach(async () => {
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] });
      vi.spyOn(Math, 'random').mockReturnValue(0.5);
      hidden = false;
      vi.spyOn(document, 'hidden', 'get').mockImplementation(() => hidden);
      streams = [];
      vi.stubGlobal('fetch', vi.fn((_url: string, init: RequestInit) => {
        const body = new ReadableStream<Uint8Array>({
          start(controller) {
            streams.push(controller);
            init.signal!.addEventListener('abort', () => {
              try {
                controller.error(new DOMException('Aborted', 'AbortError'));
              } catch {
                /* already closed */
              }
            });
          },
        });
        return Promise.resolve({ ok: true, status: 200, body } as unknown as Response);
      }));
      http.expectOne('/api/v1/auth/refresh').flush(session());
      await TestBed.inject(AuthStore).ready;
      TestBed.tick();
      await opened(1);
    });

    afterEach(() => {
      TestBed.inject(AuthStore).expire();
      TestBed.tick();
      http.verify();
      vi.restoreAllMocks();
    });

    /** Lets the stream's promises settle; only setTimeout, clearTimeout and Date are faked. */
    async function settle(): Promise<void> {
      for (let turn = 0; turn < 5; turn++) await new Promise((resolve) => realTimeout(resolve));
    }

    /** Checks that the given number of streams were opened in all, and that the latest one also loaded the inbox. */
    async function opened(count: number): Promise<void> {
      await settle();
      expect(streams).toHaveLength(count);
      http.expectOne('/api/v1/notifications?limit=30').flush({ items: [], unread: 0 });
      expect(store.live()).toBe(true);
    }

    async function end(text = ''): Promise<void> {
      const stream = streams.at(-1)!;
      if (text) stream.enqueue(new TextEncoder().encode(text));
      stream.close();
      await settle();
      expect(store.live()).toBe(false);
    }

    async function pass(ms: number): Promise<void> {
      vi.advanceTimersByTime(ms);
      await settle();
    }

    it('leaves a replaced stream closed while its tab is hidden, and reopens it once when shown', async () => {
      hidden = true;
      await end(REPLACED);
      await pass(600_000);
      document.dispatchEvent(new Event('visibilitychange'));
      await settle();
      expect(streams).toHaveLength(1);

      hidden = false;
      document.dispatchEvent(new Event('visibilitychange'));
      window.dispatchEvent(new Event('focus'));
      await opened(2);
    });

    it('reopens a replaced stream when its window gets the focus', async () => {
      await end(REPLACED);
      window.dispatchEvent(new Event('focus'));
      await opened(2);
    });

    it('retries a replaced stream after minutes when its tab stays visible', async () => {
      await end(REPLACED);
      await pass(179_999);
      expect(streams).toHaveLength(1);
      await pass(1);
      await opened(2);
    });

    it('backs off to the ceiling while streams keep closing quickly', async () => {
      for (const [index, delay] of [750, 1500, 3000, 6000, 12_000, 22_500, 22_500].entries()) {
        await end();
        await pass(delay - 1);
        expect(streams).toHaveLength(index + 1);
        await pass(1);
        await opened(index + 2);
      }
    });

    it('reconnects within a second when a stream drops after staying up', async () => {
      for (const delay of [750, 1500, 3000]) {
        await end();
        await pass(delay);
        await opened(streams.length);
      }
      await pass(30_000);
      await end();
      await pass(750);
      await opened(5);
    });

    it('replaces a waiting retry when the token is refreshed', async () => {
      await end(REPLACED);
      const refreshed = TestBed.inject(AuthStore).refresh();
      http.expectOne('/api/v1/auth/refresh').flush({ ...session(), accessToken: 'token-2' });
      await refreshed;
      TestBed.tick();
      await opened(2);
      window.dispatchEvent(new Event('focus'));
      await pass(240_000);
      expect(streams).toHaveLength(2);
    });

    it.each([['replaced', REPLACED], ['dropped', '']])('leaves no timer or listener after sign-out from a %s stream',
      async (_case, text) => {
        await end(text);
        // The access token refresh is the only other timer, and sign-out clears it too.
        expect(vi.getTimerCount()).toBe(2);
        TestBed.inject(AuthStore).expire();
        TestBed.tick();
        expect(vi.getTimerCount()).toBe(0);
        const token = vi.spyOn(TestBed.inject(AuthStore), 'token');
        document.dispatchEvent(new Event('visibilitychange'));
        window.dispatchEvent(new Event('focus'));
        expect(token).not.toHaveBeenCalled();
        await settle();
        expect(streams).toHaveLength(1);
      });
  });
});
