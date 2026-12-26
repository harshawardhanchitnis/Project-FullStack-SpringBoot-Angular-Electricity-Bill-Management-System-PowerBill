import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { Account } from '../../core/models';
import { Consumers } from './consumers';

function account(id: string, overrides: Partial<Account> = {}): Account {
  return {
    id, userId: `u-${id}`, consumerNumber: `C-${id}`, fullName: `Consumer ${id}`, accountType: 'RESIDENTIAL',
    billingEmail: `${id}@example.test`, mobileNumber: '9000000001', status: 'ACTIVE', autoPayEnabled: false,
    monthlyBudgetInr: null, createdAt: '2026-04-01T00:00:00Z', version: 1, ...overrides,
  };
}

/** The component's protected API, reached the way its template does. */
interface ConsumersView {
  contactDraft(): { billingEmail: string } | null;
  open(id: string): Promise<void>;
}

describe('Consumers', () => {
  let http: HttpTestingController;
  let fixture: ComponentFixture<Consumers>;
  let view: ConsumersView;

  beforeEach(async () => {
    TestBed.configureTestingModule({ providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting()] });
    http = TestBed.inject(HttpTestingController);
    fixture = TestBed.createComponent(Consumers);
    view = fixture.componentInstance as unknown as ConsumersView;
    http.expectOne('/api/v1/auth/refresh').flush(null, { status: 401, statusText: 'Unauthorized' });
    http.expectOne((r) => r.url.startsWith('/api/v1/ops/consumers?')).flush({ content: [account('a'), account('b')], totalElements: 2 });
    await settle();
  });

  afterEach(() => http.verify());

  async function settle(): Promise<void> {
    await new Promise((resolve) => setTimeout(resolve));
    await fixture.whenStable();
  }

  async function open(id: string): Promise<void> {
    void view.open(id);
    http.expectOne(`/api/v1/ops/consumers/${id}`).flush({ account: account(id), premises: [], meters: [] });
    http.expectOne((r) => r.url.startsWith(`/api/v1/ops/consumers/${id}/ledger`)).flush([]);
    http.expectOne((r) => r.url.startsWith('/api/v1/ops/complaints')).flush({ content: [] });
    await settle();
    http.expectOne((r) => r.url.startsWith('/api/v1/ops/bills')).flush({ content: [] });
    await settle();
  }

  const element = () => fixture.nativeElement as HTMLElement;

  async function startEdit(): Promise<void> {
    const section = element().querySelector('[aria-labelledby="contact-edit-heading"]')!;
    Array.from(section.querySelectorAll('button')).find((b) => b.textContent?.trim() === 'Edit')!.click();
    await settle();
  }

  it('does not carry an unfinished contact edit over to the next consumer', async () => {
    await open('a');
    await startEdit();
    expect(element().querySelector<HTMLInputElement>('#c-email')!.value).toBe('a@example.test');

    await open('b');
    expect(view.contactDraft()).toBeNull();
    expect(element().querySelector('#c-email')).toBeNull();

    await startEdit();
    expect(element().querySelector<HTMLInputElement>('#c-email')!.value).toBe('b@example.test');
  });

  it('drops the unfinished edit when the drawer closes', async () => {
    await open('a');
    await startEdit();
    element().querySelector<HTMLButtonElement>('app-dialog button[aria-label="Close"]')!.click();
    await settle();
    expect(view.contactDraft()).toBeNull();
  });

  it('keeps the edit when the same consumer is refreshed', async () => {
    await open('a');
    await startEdit();
    await open('a');
    expect(view.contactDraft()).not.toBeNull();
  });
});
