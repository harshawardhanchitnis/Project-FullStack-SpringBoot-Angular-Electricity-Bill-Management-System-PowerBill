import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, TestRequest, provideHttpClientTesting } from '@angular/common/http/testing';
import { Component, WritableSignal, input } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { AuthStore } from '../../core/auth';
import { CustomerStore } from '../../core/customer';
import { ConsumerDetails, Quote, Simulation } from '../../core/models';
import { Toasts } from '../../core/ui-state';
import { ChartPalette, EChart } from '../../shared/echart';
import { Energy, istMonth, rangeBounds } from './energy';

type Range = 'week' | 'month' | 'year';

@Component({ selector: 'app-chart', template: '' })
class ChartStub {
  readonly options = input.required<(colors: ChartPalette) => Record<string, unknown>>();
  readonly height = input(260);
  readonly label = input.required<string>();
}

const COLORS = {
  ink: 'ink', muted: 'muted', line: 'line', surface: 'surface', brand: 'brand', ok: 'ok', warn: 'warn', bad: 'bad', cyan: 'cyan',
  violet: 'violet', sunken: 'sunken',
} satisfies ChartPalette;

/** 01:30 on 16 March in India, while it is still 15 March in UTC. */
const NOW = new Date('2026-03-15T20:00:00Z');

function days(range: Range): [string, string] {
  const { from, to } = rangeBounds(range);
  return [from.toISOString().slice(0, 10), to.toISOString().slice(0, 10)];
}

describe('istMonth', () => {
  it('reads a monthly bucket in IST, where the 1st starts the previous evening in UTC', () => {
    expect(istMonth('2026-03-01T00:00:00+05:30')).toBe('2026-03');
    expect(istMonth('2026-02-28T18:30:00Z')).toBe('2026-03');
    expect(istMonth('2026-01-01T00:00:00+05:30')).toBe('2026-01');
  });
});

describe('rangeBounds', () => {
  beforeEach(() => vi.useFakeTimers({ toFake: ['Date'] }));
  afterEach(() => vi.useRealTimers());

  it('counts whole IST days up to and including today', () => {
    vi.setSystemTime(NOW);
    expect(days('week')).toEqual(['2026-03-10', '2026-03-17']);
    expect(days('month')).toEqual(['2026-02-15', '2026-03-17']);
    expect(days('year')).toEqual(['2025-04-01', '2026-03-17']);
  });

  it('crosses month and year boundaries on New Year’s Day', () => {
    vi.setSystemTime(new Date('2026-01-01T03:00:00Z'));
    expect(days('week')).toEqual(['2025-12-26', '2026-01-02']);
    expect(days('month')).toEqual(['2025-12-03', '2026-01-02']);
    expect(days('year')).toEqual(['2025-02-01', '2026-01-02']);
  });
});

function quote(totalInr: number, lines: [string, number][]): Quote {
  return { importedKwh: 300, exportedKwh: 0, netBillableKwh: 300, carryForwardKwh: 0, balancedCreditInr: 0, totalInr,
    lineItems: lines.map(([category, amountInr]) => ({ category, description: category, units: null, rate: null, amountInr })) };
}

interface EnergyView {
  range: WritableSignal<Range>;
  points(): { label: string; importKwh: number; exportKwh: number }[];
  heat(): [number, number, number][];
  heatDays(): string[];
  error(): string | null;
  months: string[];
  shift: number;
  solarKw: number;
  simulation(): Simulation | null;
  simulating(): boolean;
  totalImport(): number;
  totalExport(): number;
  comparisonChart(): (colors: ChartPalette) => { yAxis?: { data: string[] }; series?: { data: number[] }[] };
  simulate(): Promise<void>;
  export(kind: 'csv' | 'green-button'): Promise<void>;
}

describe('Energy', () => {
  let http: HttpTestingController;
  let fixture: ComponentFixture<Energy>;
  let view: EnergyView;

  beforeEach(async () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    vi.setSystemTime(NOW);
    TestBed.configureTestingModule({ providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting()] });
    TestBed.overrideComponent(Energy, { remove: { imports: [EChart] }, add: { imports: [ChartStub] } });
    http = TestBed.inject(HttpTestingController);
    const auth = TestBed.inject(AuthStore);
    http.expectOne('/api/v1/auth/refresh').flush(null, { status: 401, statusText: 'Unauthorized' });
    await auth.ready;
    TestBed.inject(CustomerStore).details.set({
      account: { id: 'a1' }, premises: [], meters: [{ id: 'm1', premiseId: 'p1', meterSerial: 'GIQ-M-1' }],
    } as unknown as ConsumerDetails);
    fixture = TestBed.createComponent(Energy);
    view = fixture.componentInstance as unknown as EnergyView;
    await settle();
  });

  afterEach(() => {
    http.verify();
    vi.restoreAllMocks();
    vi.useRealTimers();
  });

  /** Lets promise continuations land, then waits for the change detection they schedule. */
  async function settle(): Promise<void> {
    await new Promise((resolve) => setTimeout(resolve));
    await fixture.whenStable();
  }

  function readings(granularity: string): TestRequest {
    return http.expectOne((request) => request.url.startsWith('/api/v1/meters/m1/readings?')
      && request.url.endsWith(`granularity=${granularity}`));
  }

  function bounds(request: TestRequest): [string | null, string | null] {
    const params = new URL(request.request.url, 'http://localhost').searchParams;
    return [params.get('from'), params.get('to')];
  }

  it('loads 30 daily totals and labels them by IST date', async () => {
    readings('hourly').flush([]);
    const usage = readings('daily');
    expect(bounds(usage)).toEqual(['2026-02-15T00:00:00+05:30', '2026-03-17T00:00:00+05:30']);
    usage.flush([
      { bucket: '2026-03-14T18:30:00Z', importKwh: '12.5', exportKwh: '0' },
      { bucket: '2026-03-15T18:30:00Z', importKwh: 10, exportKwh: 1.5 },
    ]);
    await settle();
    expect(view.points()).toEqual([
      { label: '15 Mar', importKwh: 12.5, exportKwh: 0 },
      { label: '16 Mar', importKwh: 10, exportKwh: 1.5 },
    ]);
    expect(view.totalImport()).toBe(22.5);
    expect(view.totalExport()).toBe(1.5);
    expect((fixture.nativeElement as HTMLElement).textContent).toContain('Total imported 22.5 kWh · exported 1.5 kWh');
  });

  it('reloads for the selected range, using monthly buckets for the year', async () => {
    readings('hourly').flush([]);
    readings('daily').flush([]);

    view.range.set('week');
    await settle();
    const week = readings('daily');
    expect(bounds(week)).toEqual(['2026-03-10T00:00:00+05:30', '2026-03-17T00:00:00+05:30']);
    week.flush([]);

    view.range.set('year');
    await settle();
    const year = readings('monthly');
    expect(bounds(year)).toEqual(['2025-04-01T00:00:00+05:30', '2026-03-17T00:00:00+05:30']);
    year.flush([]);
    await settle();
  });

  it('shows an error when usage cannot be loaded', async () => {
    readings('hourly').flush([]);
    readings('daily').flush(null, { status: 500, statusText: 'Server Error' });
    await settle();
    expect(view.error()).toBe('Usage could not be loaded.');
  });

  it('places hourly readings on an IST hour-by-day grid for the last 14 days', async () => {
    readings('daily').flush([]);
    const hourly = readings('hourly');
    expect(bounds(hourly)).toEqual(['2026-03-03T00:00:00+05:30', '2026-03-17T00:00:00+05:30']);
    hourly.flush([
      { start: '2026-03-14T18:30:00Z', importKwh: 0.4 },
      { start: '2026-03-15T13:30:00Z', importKwh: '1.2' },
      { start: '2026-03-15T18:30:00Z', importKwh: 0.3 },
    ]);
    await settle();
    expect(view.heatDays()).toEqual(['03-15', '03-16']);
    expect(view.heat()).toEqual([[0, 0, 0.4], [19, 0, 1.2], [0, 1, 0.3]]);
  });

  it('offers the six completed months and simulates the first one with the solar cost', async () => {
    readings('hourly').flush([]);
    readings('daily').flush([]);
    expect(view.months).toEqual(['2026-02', '2026-01', '2025-12', '2025-11', '2025-10', '2025-09']);

    const running = view.simulate();
    expect(view.simulating()).toBe(true);
    const post = http.expectOne({ method: 'POST', url: '/api/v1/tariffs/simulate' });
    expect(post.request.body).toEqual({ meterId: 'm1', month: '2026-02', loadShiftPct: 25, rooftopSolarKw: 2, installedCostInr: 100_000 });
    post.flush({
      month: '2026-02', tariffPlanId: 't1', intervalCount: 2688, annualizedSavingsInr: 3600, solarPaybackYears: 7.5,
      baseline: quote(1000, [['SLAB', 900], ['FIXED', 100], ['SOLAR_CREDIT', 0], ['TOD', 0]]),
      projected: quote(650, [['SLAB', 700], ['FIXED', 100], ['SOLAR_CREDIT', -150]]),
    } satisfies Simulation);
    await running;
    expect(view.simulating()).toBe(false);

    const chart = view.comparisonChart()(COLORS);
    expect(chart.yAxis?.data).toEqual(['Energy', 'Fixed', 'Solar credit']);
    expect(chart.series?.map((series) => series.data)).toEqual([[900, 100, 0], [700, 100, -150]]);
  });

  it('sends no installation cost without solar and reports a failed simulation', async () => {
    readings('hourly').flush([]);
    readings('daily').flush([]);
    view.solarKw = 0;
    view.shift = 40;
    const running = view.simulate();
    const post = http.expectOne('/api/v1/tariffs/simulate');
    expect(post.request.body).toMatchObject({ loadShiftPct: 40, rooftopSolarKw: 0, installedCostInr: null });
    post.flush(null, { status: 500, statusText: 'Server Error' });
    await running;
    expect(view.simulation()).toBeNull();
    expect(view.simulating()).toBe(false);
    expect(TestBed.inject(Toasts).items().map((toast) => toast.message)).toEqual(['The simulation could not run for this month.']);
  });

  it('exports the period the chart shows under a descriptive file name', async () => {
    readings('hourly').flush([]);
    readings('daily').flush([]);
    const originalCreate = URL.createObjectURL;
    const originalRevoke = URL.revokeObjectURL;
    URL.createObjectURL = vi.fn(() => 'blob:gridiq/usage');
    URL.revokeObjectURL = vi.fn();
    const names: string[] = [];
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      names.push(this.download);
    });
    /** Runs one export with fake timeouts, so the delayed revoke runs before the URL stubs are restored. */
    async function exported(kind: 'csv' | 'green-button'): Promise<[string | null, string | null]> {
      vi.useFakeTimers({ toFake: ['Date', 'setTimeout'], now: NOW });
      try {
        const saving = view.export(kind);
        const request = http.expectOne((candidate) => candidate.url.startsWith(`/api/v1/meters/m1/export/${kind}?`));
        expect(request.request.responseType).toBe('blob');
        request.flush(new Blob(['data']));
        await saving;
        vi.advanceTimersByTime(1000);
        return bounds(request);
      } finally {
        vi.useFakeTimers({ toFake: ['Date'], now: NOW });
      }
    }

    try {
      expect(await exported('green-button')).toEqual(['2026-02-15T00:00:00+05:30', '2026-03-17T00:00:00+05:30']);

      view.range.set('year');
      await settle();
      readings('monthly').flush([]);
      expect(await exported('csv')).toEqual(['2025-04-01T00:00:00+05:30', '2026-03-17T00:00:00+05:30']);

      view.range.set('week');
      await settle();
      readings('daily').flush([]);
      expect(await exported('csv')).toEqual(['2026-03-10T00:00:00+05:30', '2026-03-17T00:00:00+05:30']);

      expect(names).toEqual(['GIQ-M-1-usage-30-days.xml', 'GIQ-M-1-usage-12-months.csv', 'GIQ-M-1-usage-7-days.csv']);
      expect(URL.revokeObjectURL).toHaveBeenCalledTimes(3);
    } finally {
      URL.createObjectURL = originalCreate;
      URL.revokeObjectURL = originalRevoke;
    }
  });

  it('reports a failed export', async () => {
    readings('hourly').flush([]);
    readings('daily').flush([]);
    const saving = view.export('csv');
    http.expectOne((candidate) => candidate.url.startsWith('/api/v1/meters/m1/export/csv?'))
      .flush(new Blob(['{}']), { status: 503, statusText: 'Unavailable' });
    await saving;
    expect(TestBed.inject(Toasts).items().map((toast) => toast.kind)).toEqual(['error']);
  });
});
