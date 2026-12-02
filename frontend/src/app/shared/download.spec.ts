import { HttpClient, provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { download, idempotencyKey } from './download';

describe('idempotencyKey', () => {
  it('returns a fresh RFC 4122 version 4 UUID on every call', () => {
    const keys = Array.from({ length: 20 }, () => idempotencyKey());
    for (const key of keys) expect(key).toMatch(/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/);
    expect(new Set(keys).size).toBe(keys.length);
  });
});

describe('download', () => {
  const originalCreate = URL.createObjectURL;
  const originalRevoke = URL.revokeObjectURL;
  let http: HttpTestingController;
  let clicks: { href: string; download: string; attached: boolean }[];

  beforeEach(() => {
    vi.useFakeTimers({ toFake: ['setTimeout'] });
    URL.createObjectURL = vi.fn(() => 'blob:gridiq/statement');
    URL.revokeObjectURL = vi.fn();
    clicks = [];
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      clicks.push({ href: this.href, download: this.download, attached: this.isConnected });
    });
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting()] });
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => {
    http.verify();
    URL.createObjectURL = originalCreate;
    URL.revokeObjectURL = originalRevoke;
    vi.restoreAllMocks();
    vi.useRealTimers();
  });

  it('fetches the file as a blob, clicks a temporary link and revokes the object URL later', async () => {
    const saved = download(TestBed.inject(HttpClient), '/api/v1/bills/b1/pdf', 'GIQ-1.pdf');
    const request = http.expectOne('/api/v1/bills/b1/pdf');
    expect(request.request.responseType).toBe('blob');
    const pdf = new Blob(['%PDF-1.7'], { type: 'application/pdf' });
    request.flush(pdf);
    await saved;

    expect(URL.createObjectURL).toHaveBeenCalledWith(pdf);
    expect(clicks).toEqual([{ href: 'blob:gridiq/statement', download: 'GIQ-1.pdf', attached: true }]);
    expect(document.querySelector('a[download]')).toBeNull();

    expect(URL.revokeObjectURL).not.toHaveBeenCalled();
    vi.advanceTimersByTime(1000);
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:gridiq/statement');
  });

  it('rejects without creating a link when the request fails', async () => {
    const saved = download(TestBed.inject(HttpClient), '/api/v1/bills/missing/pdf', 'missing.pdf');
    http.expectOne('/api/v1/bills/missing/pdf').flush(new Blob(['gone']), { status: 404, statusText: 'Not Found' });
    await expect(saved).rejects.toMatchObject({ status: 404 });
    expect(URL.createObjectURL).not.toHaveBeenCalled();
    expect(clicks).toEqual([]);
  });
});
