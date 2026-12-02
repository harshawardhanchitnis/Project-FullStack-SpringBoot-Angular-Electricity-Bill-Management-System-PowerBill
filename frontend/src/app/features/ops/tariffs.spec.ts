import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { SlabEdge, TariffPlan } from '../../core/models';
import { Toasts } from '../../core/ui-state';
import { ConfirmService } from '../../shared/confirm';
import { Tariffs } from './tariffs';

function plan(id: string, overrides: Partial<TariffPlan> = {}): TariffPlan {
  return {
    id, code: 'LT-RES', version: 3, name: 'Residential', connectionType: 'RESIDENTIAL', effectiveFrom: '2026-04-01', effectiveTo: null,
    fixedChargePerKw: 50, facPerKwh: 0.2, electricityDutyPct: 16, gstPct: 0, solarExportRatePerKwh: 3, solarPolicy: 'CARRY_FORWARD',
    lateFeeDailyPct: 0.05, lateFeeCapPct: 2, graceDays: 15, active: true,
    slabs: [
      { fromKwh: 0, untilKwh: 100, ratePerKwh: 3.5 },
      { fromKwh: 100, untilKwh: 300, ratePerKwh: 6 },
      { fromKwh: 300, untilKwh: null, ratePerKwh: 9 },
    ],
    windows: [
      { name: 'SOLAR_OFF_PEAK', startHour: 9, endHour: 17, rateMultiplier: 0.8 },
      { name: 'EVENING_PEAK', startHour: 18, endHour: 22, rateMultiplier: 1.2 },
    ],
    ...overrides,
  };
}

/** Each slab starts where the previous one ends, from zero, and only the last one is open-ended. */
function expectContiguous(slabs: SlabEdge[]): void {
  expect(slabs[0].fromKwh).toBe(0);
  slabs.forEach((slab, index) => {
    if (index > 0) expect(slab.fromKwh).toBe(slabs[index - 1].untilKwh);
    expect(slab.untilKwh === null).toBe(index === slabs.length - 1);
  });
}

/** The component's protected API, reached the way its template does. */
interface TariffsView {
  plans(): TariffPlan[];
  groups(): { type: string; plans: TariffPlan[] }[];
  error(): string | null;
  draft(): TariffPlan | null;
  editingId(): string | null;
  formError(): string | null;
  busy(): boolean;
  minDate: string;
  draftFrom(plan: TariffPlan): void;
  editDraft(plan: TariffPlan): void;
  setUntil(plan: TariffPlan, index: number, value: number | null): void;
  addSlab(plan: TariffPlan): void;
  removeSlab(plan: TariffPlan, index: number): void;
  save(): Promise<void>;
  activate(plan: TariffPlan): Promise<void>;
}

describe('Tariffs', () => {
  let http: HttpTestingController;
  let fixture: ComponentFixture<Tariffs>;
  let view: TariffsView;

  beforeEach(async () => {
    TestBed.configureTestingModule({ providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting()] });
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => {
    http.verify();
    vi.useRealTimers();
  });

  /** Lets promise continuations land, then waits for the change detection they schedule. */
  async function settle(): Promise<void> {
    await new Promise((resolve) => setTimeout(resolve));
    await fixture.whenStable();
  }

  async function render(plans: TariffPlan[]): Promise<void> {
    fixture = TestBed.createComponent(Tariffs);
    view = fixture.componentInstance as unknown as TariffsView;
    http.expectOne('/api/v1/ops/tariffs').flush(plans);
    await settle();
  }

  it('groups the versions by connection type', async () => {
    await render([plan('r1'), plan('c1', { connectionType: 'COMMERCIAL', code: 'LT-COM' }), plan('r2', { version: 4, active: false })]);
    expect(view.groups().map((group) => [group.type, group.plans.map((item) => item.id)])).toEqual([
      ['RESIDENTIAL', ['r1', 'r2']], ['COMMERCIAL', ['c1']],
    ]);
    const headings = Array.from((fixture.nativeElement as HTMLElement).querySelectorAll('h2')).map((h) => h.textContent?.trim());
    expect(headings).toEqual(['Residential', 'Commercial']);
  });

  it('explains a failed load', async () => {
    fixture = TestBed.createComponent(Tariffs);
    view = fixture.componentInstance as unknown as TariffsView;
    http.expectOne('/api/v1/ops/tariffs').flush(null, { status: 500, statusText: 'Server Error' });
    await settle();
    expect(view.error()).toBe('Tariffs could not be loaded.');
  });

  it('drafts a new version from a copy that starts tomorrow in IST', async () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    vi.setSystemTime(new Date('2026-11-30T20:00:00Z')); // already 1 December in India
    const source = plan('r1');
    await render([source]);
    expect(view.minDate).toBe('2026-12-02');

    view.draftFrom(source);
    const draft = view.draft()!;
    expect(draft).toMatchObject({ code: 'LT-RES', effectiveFrom: '2026-12-02', effectiveTo: null });
    expect(view.editingId()).toBeNull();
    draft.slabs[0].ratePerKwh = 99;
    expect(source.slabs[0].ratePerKwh).toBe(3.5);
  });

  it('moves a slab boundary and starts the next slab there', async () => {
    await render([]);
    const draft = plan('d1');
    view.setUntil(draft, 0, 150);
    expect(draft.slabs.map((slab) => [slab.fromKwh, slab.untilKwh])).toEqual([[0, 150], [150, 300], [300, null]]);
    expectContiguous(draft.slabs);

    view.setUntil(draft, 1, '400' as unknown as number);
    expect(draft.slabs[1].untilKwh).toBe(400);
    expect(draft.slabs[2].fromKwh).toBe(400);

    view.setUntil(draft, 1, null);
    expect(draft.slabs[1].untilKwh).toBeNull();
    expect(draft.slabs[2].fromKwh).toBe(400);
  });

  it('adds a 100 kWh tier before the open-ended top slab', async () => {
    await render([]);
    const draft = plan('d1');
    view.addSlab(draft);
    expect(draft.slabs.map((slab) => [slab.fromKwh, slab.untilKwh, slab.ratePerKwh])).toEqual([
      [0, 100, 3.5], [100, 300, 6], [300, 400, 9], [400, null, 9],
    ]);
    expectContiguous(draft.slabs);

    const single = plan('d2', { slabs: [{ fromKwh: 0, untilKwh: null, ratePerKwh: 5 }] });
    view.addSlab(single);
    expect(single.slabs).toEqual([{ fromKwh: 0, untilKwh: 100, ratePerKwh: 5 }, { fromKwh: 100, untilKwh: null, ratePerKwh: 5 }]);
  });

  it('removes a slab and joins its neighbours', async () => {
    await render([]);
    const middle = plan('d1');
    view.removeSlab(middle, 1);
    expect(middle.slabs.map((slab) => [slab.fromKwh, slab.untilKwh])).toEqual([[0, 100], [100, null]]);
    expectContiguous(middle.slabs);

    const first = plan('d2');
    view.removeSlab(first, 0);
    expect(first.slabs.map((slab) => [slab.fromKwh, slab.untilKwh])).toEqual([[0, 300], [300, null]]);
    expectContiguous(first.slabs);

    const last = plan('d3');
    view.removeSlab(last, 2);
    expect(last.slabs.map((slab) => [slab.fromKwh, slab.untilKwh])).toEqual([[0, 100], [100, null]]);
    expectContiguous(last.slabs);

    const only = plan('d4', { slabs: [{ fromKwh: 0, untilKwh: null, ratePerKwh: 5 }] });
    view.removeSlab(only, 0);
    expect(only.slabs).toHaveLength(1);
  });

  it('posts a new version and reloads the list', async () => {
    const source = plan('r1');
    await render([source]);
    view.draftFrom(source);
    view.draft()!.name = 'Residential 2027';
    const saving = view.save();
    expect(view.busy()).toBe(true);
    const post = http.expectOne({ method: 'POST', url: '/api/v1/ops/tariffs' });
    expect(post.request.body).toMatchObject({
      code: 'LT-RES', name: 'Residential 2027', connectionType: 'RESIDENTIAL', effectiveFrom: view.minDate, effectiveTo: null,
      graceDays: 15, slabs: source.slabs, windows: source.windows,
    });
    expect(post.request.body).not.toHaveProperty('id');
    expect(post.request.body).not.toHaveProperty('active');
    post.flush(plan('r2', { version: 4, active: false }));
    (await vi.waitFor(() => http.expectOne('/api/v1/ops/tariffs'))).flush([source, plan('r2', { version: 4, active: false })]);
    await saving;

    expect(view.draft()).toBeNull();
    expect(view.busy()).toBe(false);
    expect(view.plans()).toHaveLength(2);
    expect(TestBed.inject(Toasts).items().map((toast) => toast.message)).toEqual(['Draft saved. Activate it to publish.']);
  });

  it('updates an unpublished draft in place and keeps the form open on a validation error', async () => {
    const draft = plan('r2', { version: 4, active: false });
    await render([draft]);
    view.editDraft(draft);
    expect(view.editingId()).toBe('r2');

    const failing = view.save();
    http.expectOne({ method: 'PUT', url: '/api/v1/ops/tariffs/r2' })
      .flush({ fieldErrors: { slabs: 'must be contiguous' } }, { status: 400, statusText: 'Bad Request' });
    await failing;
    expect(view.formError()).toBe('slabs: must be contiguous');
    expect(view.draft()).not.toBeNull();
    expect(view.busy()).toBe(false);

    const saving = view.save();
    http.expectOne({ method: 'PUT', url: '/api/v1/ops/tariffs/r2' }).flush(draft);
    (await vi.waitFor(() => http.expectOne('/api/v1/ops/tariffs'))).flush([draft]);
    await saving;
    expect(view.draft()).toBeNull();
    expect(TestBed.inject(Toasts).items().map((toast) => toast.message)).toEqual(['Draft updated.']);
  });

  it('activates a version only after confirmation', async () => {
    const draft = plan('r2', { version: 4, active: false, effectiveFrom: '2026-12-15' });
    await render([draft]);
    const confirm = TestBed.inject(ConfirmService);

    const declined = view.activate(draft);
    expect(confirm.pending()).toMatchObject({ title: 'Activate LT-RES version 4?', confirmLabel: 'Activate version' });
    expect(confirm.pending()?.message).toContain('2026-12-15');
    confirm.settle(false);
    await declined;
    http.expectNone('/api/v1/ops/tariffs/r2/activate');

    const accepted = view.activate(draft);
    confirm.settle(true);
    (await vi.waitFor(() => http.expectOne({ method: 'PATCH', url: '/api/v1/ops/tariffs/r2/activate' }))).flush(null);
    (await vi.waitFor(() => http.expectOne('/api/v1/ops/tariffs'))).flush([{ ...draft, active: true }]);
    await accepted;
    expect(view.plans()[0].active).toBe(true);
    expect(view.busy()).toBe(false);
  });
});
