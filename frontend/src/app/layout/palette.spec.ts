import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { Router, provideRouter } from '@angular/router';
import type { MockInstance } from 'vitest';
import { Account, BillSummary, Complaint, Page } from '../core/models';
import { CopilotState } from './copilot';
import { CommandPalette, PaletteRoute } from './palette';

const ROUTES: PaletteRoute[] = [
  { label: 'Dashboard', path: '/app/dashboard' },
  { label: 'Bills & payments', path: '/app/bills' },
  { label: 'Energy & simulator', path: '/app/energy' },
  { label: 'Support', path: '/app/support' },
];

const QUESTIONS = ['Why did my bill change?', 'What will this month cost?', 'How can I save at peak time?', 'Explain my slabs'];

function page<T>(...content: Partial<T>[]): Page<T> {
  return { content: content as T[], page: 0, size: content.length, totalElements: content.length };
}

describe('CommandPalette', () => {
  let http: HttpTestingController;
  let fixture: ComponentFixture<CommandPalette>;
  let view: HTMLElement;
  let emitted: boolean[];
  let navigate: MockInstance<Router['navigateByUrl']>;

  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting()] });
    http = TestBed.inject(HttpTestingController);
    navigate = vi.spyOn(TestBed.inject(Router), 'navigateByUrl').mockResolvedValue(true);
  });

  afterEach(() => {
    http.verify();
    vi.restoreAllMocks();
    vi.useRealTimers();
  });

  /** Opens the palette, then fakes timeouts so the 200 ms search debounce runs on demand. */
  async function open(portal: 'customer' | 'ops' = 'customer', routes = ROUTES): Promise<void> {
    fixture = TestBed.createComponent(CommandPalette);
    fixture.componentRef.setInput('routes', routes);
    fixture.componentRef.setInput('portal', portal);
    fixture.componentRef.setInput('open', true);
    emitted = [];
    fixture.componentInstance.openChange.subscribe((value) => emitted.push(value));
    await fixture.whenStable();
    view = fixture.nativeElement;
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
  }

  const input = () => view.querySelector<HTMLInputElement>('#palette-input')!;
  const options = () => Array.from(view.querySelectorAll<HTMLElement>('[role="option"]'));
  const labels = () => options().map((option) => option.querySelector('span')?.textContent?.trim());
  const groups = () => Array.from(view.querySelectorAll('li[role="presentation"]')).map((item) => item.textContent?.trim());
  const selected = () => options().findIndex((option) => option.getAttribute('aria-selected') === 'true');

  function type(text: string): void {
    input().value = text;
    input().dispatchEvent(new Event('input'));
    TestBed.tick();
  }

  function press(key: string): KeyboardEvent {
    const event = new KeyboardEvent('keydown', { key, cancelable: true });
    input().dispatchEvent(event);
    TestBed.tick();
    return event;
  }

  /** Lets the awaited search responses resolve, then renders. */
  async function settle(): Promise<void> {
    for (let turn = 0; turn < 10; turn++) await Promise.resolve();
    TestBed.tick();
  }

  it('lists every page and, for customers, the Energy Explainer questions', async () => {
    await open();
    expect(labels()).toEqual([...ROUTES.map((route) => route.label), ...QUESTIONS]);
    expect(groups()).toEqual(['Pages', 'Ask the Energy Explainer']);
    expect(selected()).toBe(0);
    expect(input().getAttribute('aria-activedescendant')).toBe('palette-option-0');
    expect(input().placeholder).toBe('Pages, bills, tickets, questions…');
  });

  it('caps the list at thirty entries', async () => {
    await open('ops', Array.from({ length: 40 }, (_, index) => ({ label: `Page ${index}`, path: `/ops/${index}` })));
    expect(options()).toHaveLength(30);
  });

  it('filters pages and questions without regard to case', async () => {
    await open();
    type('BILL');
    expect(labels()).toEqual(['Bills & payments', 'Why did my bill change?']);

    vi.advanceTimersByTime(200);
    http.expectOne('/api/v1/bills?size=50').flush(page<BillSummary>());
    http.expectOne('/api/v1/complaints?size=5&q=BILL').flush(page<Complaint>());
    await settle();
    expect(labels()).toEqual(['Bills & payments', 'Why did my bill change?']);
  });

  it('does not search for a single character', async () => {
    await open();
    type('u');
    vi.advanceTimersByTime(1000);
    http.expectNone(() => true);
    expect(labels()).toEqual(['Energy & simulator', 'Support']);
  });

  it('searches the customer’s bills and tickets after a pause and opens the chosen record', async () => {
    await open();
    type('giq');
    vi.advanceTimersByTime(199);
    http.expectNone(() => true);
    expect(view.textContent).toContain('No matches.');

    vi.advanceTimersByTime(1);
    TestBed.tick();
    expect(view.textContent).toContain('Searching…');
    http.expectOne('/api/v1/bills?size=50').flush(page<BillSummary>(
      { id: 'b1', billNumber: 'GIQ-2026-001', period: '2026-10' }, { id: 'b2', billNumber: 'XYZ-7', period: '2026-09' },
    ));
    http.expectOne('/api/v1/complaints?size=5&q=giq').flush(page<Complaint>({ id: 't1', subject: 'GIQ meter stopped', ticketNumber: 'CMP-1' }));
    await settle();

    expect(groups()).toEqual(['Bills', 'Tickets']);
    expect(labels()).toEqual(['GIQ-2026-001', 'GIQ meter stopped']);
    expect(options()[0].textContent).toContain('2026-10');

    press('ArrowDown');
    expect(press('Enter').defaultPrevented).toBe(true);
    expect(navigate).toHaveBeenCalledWith('/app/support?ticket=t1');
    expect(emitted).toEqual([false]);
  });

  it('keeps only the newest search when responses arrive out of order', async () => {
    await open();
    type('gi');
    vi.advanceTimersByTime(200);
    type('giq');
    vi.advanceTimersByTime(200);
    const [olderBills, newerBills] = http.match('/api/v1/bills?size=50');
    const olderTickets = http.expectOne('/api/v1/complaints?size=5&q=gi');
    const newerTickets = http.expectOne('/api/v1/complaints?size=5&q=giq');

    newerBills.flush(page<BillSummary>({ id: 'b1', billNumber: 'GIQ-1', period: '2026-10' }));
    newerTickets.flush(page<Complaint>());
    await settle();
    olderBills.flush(page<BillSummary>({ id: 'b9', billNumber: 'GI-OLD', period: '2026-01' }));
    olderTickets.flush(page<Complaint>({ id: 't9', subject: 'Old', ticketNumber: 'CMP-9' }));
    await settle();
    expect(labels()).toEqual(['GIQ-1']);
  });

  it('searches consumers, bills and tickets for staff and survives a failed source', async () => {
    await open('ops');
    expect(input().placeholder).toBe('Pages, consumers, bills, tickets…');
    type('pune west');
    vi.advanceTimersByTime(200);
    http.expectOne('/api/v1/ops/consumers?q=pune%20west&size=5').flush(page<Account>(
      { id: 'a1', fullName: 'Ananya Kulkarni', consumerNumber: 'PB-1001' },
    ));
    http.expectOne('/api/v1/ops/bills?q=pune%20west&size=5').flush(null, { status: 500, statusText: 'Server Error' });
    http.expectOne('/api/v1/ops/complaints?q=pune%20west&size=5').flush(page<Complaint>(
      { id: 't1', subject: 'Feeder outage', ticketNumber: 'CMP-7' },
    ));
    await settle();

    expect(groups()).toEqual(['Consumers', 'Tickets']);
    expect(labels()).toEqual(['Ananya Kulkarni', 'Feeder outage']);
    options()[0].click();
    expect(navigate).toHaveBeenCalledWith('/ops/consumers?account=a1');
  });

  it('moves the selection with the arrow keys, wrapping at both ends', async () => {
    await open();
    expect(press('ArrowUp').defaultPrevented).toBe(true);
    expect(selected()).toBe(7);
    expect(input().getAttribute('aria-activedescendant')).toBe('palette-option-7');
    press('ArrowDown');
    expect(selected()).toBe(0);
    press('ArrowDown');
    press('Enter');
    expect(navigate).toHaveBeenCalledWith('/app/bills');
    expect(emitted).toEqual([false]);
  });

  it('hands a chosen question to the Energy Explainer', async () => {
    await open();
    options()[ROUTES.length + 1].click();
    const copilot = TestBed.inject(CopilotState);
    expect(copilot.pending()).toBe('What will this month cost?');
    expect(copilot.open()).toBe(true);
    expect(emitted).toEqual([false]);
    expect(navigate).not.toHaveBeenCalled();
  });

  it('ignores Enter and arrows when nothing matches', async () => {
    await open();
    type('q');
    expect(options()).toEqual([]);
    expect(press('ArrowDown').defaultPrevented).toBe(false);
    expect(press('Enter').defaultPrevented).toBe(false);
    expect(emitted).toEqual([]);
  });

  it('toggles with Ctrl+K or Cmd+K', async () => {
    await open();
    const shortcut = (init: KeyboardEventInit) => {
      const event = new KeyboardEvent('keydown', { cancelable: true, ...init });
      document.dispatchEvent(event);
      return event;
    };
    expect(shortcut({ key: 'k', ctrlKey: true }).defaultPrevented).toBe(true);
    fixture.componentRef.setInput('open', false);
    TestBed.tick();
    shortcut({ key: 'K', metaKey: true });
    shortcut({ key: 'k' });
    expect(emitted).toEqual([false, true]);
  });

  it('starts from a clean slate each time it opens', async () => {
    await open();
    type('x');
    press('ArrowDown');
    fixture.componentRef.setInput('open', false);
    TestBed.tick();
    fixture.componentRef.setInput('open', true);
    await settle(); // ngModel writes the cleared value in a microtask
    expect(input().value).toBe('');
    expect(options()).toHaveLength(ROUTES.length + QUESTIONS.length);
    expect(selected()).toBe(0);
  });
});
