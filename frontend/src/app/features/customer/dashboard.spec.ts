import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { Component, input } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { AuthStore } from '../../core/auth';
import { CustomerStore } from '../../core/customer';
import { ConsumerDetails, ConsumerOverview, Forecast, PeerBenchmark } from '../../core/models';
import { CopilotState } from '../../layout/copilot';
import { ChartPalette, EChart } from '../../shared/echart';
import { CustomerDashboard } from './dashboard';

@Component({ selector: 'app-chart', template: '' })
class ChartStub {
  readonly options = input.required<(colors: ChartPalette) => Record<string, unknown>>();
  readonly height = input(260);
  readonly label = input.required<string>();
}

function overview(overrides: Partial<ConsumerOverview> = {}): ConsumerOverview {
  return {
    meter: { id: 'm1', serial: 'GIQ-M-1', connectionType: 'RESIDENTIAL', sanctionedLoadKw: 5, solarNetMetering: false,
      solarCapacityKw: null, premiseLabel: 'Home', tariffName: 'LT Residential' },
    cycle: { month: '2026-11', daysElapsed: 20, daysInCycle: 30, importKwhToDate: 180, exportKwhToDate: 0,
      previousCycleSameDaysKwh: 160, changePct: 12.5 },
    slab: { index: 2, fromKwh: 100, untilKwh: 300, ratePerKwh: 6, nextRatePerKwh: 9, kwhToNextSlab: 120, currentKwh: 180,
      slabs: [{ fromKwh: 0, untilKwh: 100, ratePerKwh: 3.5 }, { fromKwh: 100, untilKwh: 300, ratePerKwh: 6 },
        { fromKwh: 300, untilKwh: null, ratePerKwh: 9 }] },
    receivables: { openBills: 2, overdueBills: 1, principalDue: 2400, lateFeesDue: 36.5, nextDueDate: '2026-12-10' },
    openComplaints: 1, outages: [], monthly: [], daily: [], hourlyProfile: [], todShareKwh: {}, monthlyBudgetInr: 1500,
    openAnomalies: 0, peers: null,
    ...overrides,
  };
}

function forecast(p50Bill: number, p50Kwh = 250, p90Kwh = 320): Forecast {
  return {
    meterId: 'm1', meterSerial: 'GIQ-M-1', cycle: '2026-11', asOf: '2026-11-20', daysElapsed: 20, daysInCycle: 30,
    importKwhToDate: 180, exportKwhToDate: 0, projectedKwh: { p10: 230, p50: p50Kwh, p90: p90Kwh },
    projectedBillInr: { p10: 1400, p50: p50Bill, p90: 2300 }, lastCycleKwh: 240, nextSlabAtKwh: 300, daysToNextSlab: 12,
    trajectory: [], model: 'Gradient boosting', source: 'ml', trendPct: 4,
  };
}

function details(...meters: string[]): ConsumerDetails {
  return { account: { id: 'a1' }, premises: [], meters: meters.map((id) => ({ id, premiseId: 'p1', meterSerial: `S-${id}` })) } as
    unknown as ConsumerDetails;
}

interface DashboardView {
  overview(): ConsumerOverview | null;
  forecastState(): 'loading' | 'ready' | 'unavailable';
  forecastError(): string;
  greeting(): string;
  due(): number | null;
  dueHint(): string;
  overBudget(): boolean;
  forecastHint(): string;
  usageHint(): string;
  gaugeMax(): number;
  segments(): { width: number; used: boolean; tone: string }[];
  forecastMarker(): number | null;
  slabMessage(): string;
  peerScale(peer: PeerBenchmark, value: number): number;
  absPct(value: number): string;
  plural(count: number, noun: string): string;
  copilotHint(): void;
  forecastChart(): (colors: ChartPalette) => { series?: { name: string; data: number[] }[] };
}

describe('CustomerDashboard', () => {
  let http: HttpTestingController;
  let customer: CustomerStore;
  let fixture: ComponentFixture<CustomerDashboard>;
  let view: DashboardView;

  beforeEach(async () => {
    TestBed.configureTestingModule({ providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting()] });
    TestBed.overrideComponent(CustomerDashboard, { remove: { imports: [EChart] }, add: { imports: [ChartStub] } });
    http = TestBed.inject(HttpTestingController);
    const auth = TestBed.inject(AuthStore);
    http.expectOne('/api/v1/auth/refresh').flush(null, { status: 401, statusText: 'Unauthorized' });
    await auth.ready;
    customer = TestBed.inject(CustomerStore);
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

  async function render(data: ConsumerOverview, prediction: Forecast | null = forecast(1200)): Promise<HTMLElement> {
    customer.details.set(details('m1'));
    fixture = TestBed.createComponent(CustomerDashboard);
    view = fixture.componentInstance as unknown as DashboardView;
    await settle();
    const predicted = http.expectOne('/api/v1/ai/forecast/m1');
    if (prediction) predicted.flush(prediction);
    else predicted.flush({ detail: 'Not enough readings yet.' }, { status: 422, statusText: 'Unprocessable' });
    http.expectOne('/api/v1/analytics/consumer/overview?meterId=m1').flush(data);
    await settle();
    return fixture.nativeElement;
  }

  it('ends the projection fan on the projected P10 and P90 band', async () => {
    const days = ['2026-11-21', '2026-11-22', '2026-11-23', '2026-11-24'];
    const trajectory = days.map((day) => ({ day, p10: 15, p50: 17.5, p90: 21 }));
    // 180 so far plus 70 expected; the forecaster's calibrated band is 230 to 280, wider than any daily rule gives.
    await render(overview(), { ...forecast(1200, 250, 280), trajectory });
    const series = view.forecastChart()({} as ChartPalette).series ?? [];
    const low = series.find((item) => item.name === 'Low')!.data;
    const range = series.find((item) => item.name === 'Range')!.data;
    const projected = series.find((item) => item.name === 'Projected')!.data;
    expect(low[0]).toBe(180);
    expect(projected.at(-1)).toBe(250);
    expect(low.at(-1)).toBe(230);
    expect(low.at(-1)! + range.at(-1)!).toBe(280);
    // The fan widens steadily rather than jumping at the end.
    expect(range.every((width, index) => index === 0 || width >= range[index - 1])).toBe(true);
  });

  it('summarises dues, usage change and the distance to the next slab', async () => {
    const page = await render(overview());
    expect(view.due()).toBe(2436.5);
    expect(view.dueHint()).toBe('2 open · 1 overdue');
    expect(view.usageHint()).toBe('+12.5% vs same days last month');
    expect(view.slabMessage()).toBe('120 kWh left in slab 2 before ₹9/kWh');
    expect(page.textContent).toContain('120 kWh left in slab 2 before ₹9/kWh');
    expect(view.plural(1, 'open ticket')).toBe('1 open ticket');
    expect(view.plural(0, 'outage')).toBe('0 outages');
  });

  it('describes the top slab, a first cycle and a fully paid account', async () => {
    await render(overview({
      cycle: { ...overview().cycle, changePct: null },
      slab: { ...overview().slab, index: 3, ratePerKwh: 9, nextRatePerKwh: null, kwhToNextSlab: null, currentKwh: 420 },
      receivables: { openBills: 0, overdueBills: 0, principalDue: 0, lateFeesDue: 0, nextDueDate: null },
    }));
    expect(view.slabMessage()).toBe('In the top slab at ₹9/kWh');
    expect(view.usageHint()).toBe('First cycle');
    expect(view.dueHint()).toBe('All bills paid');
    expect(view.usageHint()).not.toContain('+');
  });

  it('warns about bill shock only when the likely bill is above the budget', async () => {
    const page = await render(overview({ monthlyBudgetInr: 1500 }), forecast(1800));
    expect(view.overBudget()).toBe(true);
    expect(view.forecastHint()).toBe('Likely ₹1,400 – ₹2,300');
    expect(page.textContent).toContain('Bill-shock: above your ₹1,500 budget');

    fixture.destroy();
    await render(overview({ monthlyBudgetInr: null }), forecast(1800));
    expect(view.overBudget()).toBe(false);
  });

  it('splits the slab gauge into used segments that add up to the whole bar', async () => {
    await render(overview(), forecast(1200, 250, 320));
    expect(view.gaugeMax()).toBe(360); // 1.2 × the last bounded slab beats 1.05 × the P90 forecast
    const segments = view.segments();
    expect(segments.map((segment) => [+segment.width.toFixed(2), segment.used, segment.tone])).toEqual([
      [27.78, true, 'bg-ok'], [22.22, true, 'bg-cyan'], [0, false, 'bg-warn'], [50, false, ''],
    ]);
    expect(segments.reduce((sum, segment) => sum + segment.width, 0)).toBeCloseTo(100);
    expect(view.forecastMarker()).toBeCloseTo(69.444, 2);
  });

  it('widens the gauge for a high forecast and keeps the marker inside the bar', async () => {
    await render(overview(), forecast(5000, 2000, 2000));
    expect(view.gaugeMax()).toBe(2100);
    expect(view.forecastMarker()).toBeCloseTo(95.24, 2);
    expect(view.segments().reduce((sum, segment) => sum + segment.width, 0)).toBeCloseTo(100);
  });

  it('places peer quartiles and your usage on a padded, clamped scale', async () => {
    await render(overview());
    const peer: PeerBenchmark = { group: 'RESIDENTIAL', peers: 40, yourKwh: 250, medianKwh: 250, p25Kwh: 200, p75Kwh: 300,
      differencePct: 0, moreEfficientThanPct: 50 };
    expect(view.peerScale(peer, 200)).toBeCloseTo(20.59, 2);
    expect(view.peerScale(peer, 250)).toBeCloseTo(50, 5);
    expect(view.peerScale(peer, 300)).toBeCloseTo(79.41, 2);
    expect(view.peerScale(peer, 0)).toBe(0);
    expect(view.peerScale(peer, 10_000)).toBe(100);

    const heavy = { ...peer, yourKwh: 600 };
    expect(view.peerScale(heavy, heavy.yourKwh)).toBeGreaterThan(view.peerScale(heavy, heavy.p75Kwh));
    expect(view.peerScale(heavy, heavy.yourKwh)).toBeLessThan(100);

    expect(view.absPct(4.26)).toBe('4.3');
    expect(view.absPct(-12.6)).toBe('13');
    expect(view.absPct(10)).toBe('10');
  });

  it('words the peer comparison by direction and size', async () => {
    const peers: PeerBenchmark = { group: 'RESIDENTIAL', peers: 40, yourKwh: 220, medianKwh: 250, p25Kwh: 200, p75Kwh: 300,
      differencePct: -12.6, moreEfficientThanPct: 70 };
    let page = await render(overview({ peers }));
    expect(page.textContent?.replace(/\s+/g, ' ')).toContain('13% less than the median');
    expect(page.textContent).toContain('70% of similar homes used more energy than you.');

    fixture.destroy();
    page = await render(overview({ peers: { ...peers, differencePct: 0.4 } }));
    expect(page.textContent).toContain('About the same as the median');
  });

  it('explains an unavailable forecast and recovers on retry', async () => {
    await render(overview(), null);
    expect(view.forecastState()).toBe('unavailable');
    expect(view.forecastError()).toBe('Not enough readings yet.');

    const retry = fixture.componentInstance.loadForecast();
    expect(view.forecastState()).toBe('loading');
    http.expectOne('/api/v1/ai/forecast/m1').flush(forecast(1200));
    await retry;
    expect(view.forecastState()).toBe('ready');
  });

  it('ignores a slow response for a meter the user switched away from', async () => {
    customer.details.set(details('m1', 'm2'));
    fixture = TestBed.createComponent(CustomerDashboard);
    view = fixture.componentInstance as unknown as DashboardView;
    await settle();
    const staleForecast = http.expectOne('/api/v1/ai/forecast/m1');
    const staleOverview = http.expectOne('/api/v1/analytics/consumer/overview?meterId=m1');

    customer.select('m2');
    await settle();
    const freshForecast = http.expectOne('/api/v1/ai/forecast/m2');
    const freshOverview = http.expectOne('/api/v1/analytics/consumer/overview?meterId=m2');

    staleOverview.flush(overview());
    staleForecast.flush(forecast(9999));
    await settle();
    expect(view.overview()).toBeNull();
    expect(view.forecastState()).toBe('loading');

    freshOverview.flush(overview({ meter: { ...overview().meter, id: 'm2', serial: 'GIQ-M-2' } }));
    freshForecast.flush(forecast(1200));
    await settle();
    expect(view.overview()?.meter.serial).toBe('GIQ-M-2');
    expect(view.forecastState()).toBe('ready');
  });

  it('shows a retryable error when the overview fails', async () => {
    customer.details.set(details('m1'));
    fixture = TestBed.createComponent(CustomerDashboard);
    await settle();
    http.expectOne('/api/v1/ai/forecast/m1').flush(forecast(1200));
    http.expectOne('/api/v1/analytics/consumer/overview?meterId=m1').flush(null, { status: 500, statusText: 'Server Error' });
    await settle();
    expect((fixture.nativeElement as HTMLElement).textContent).toContain('Your dashboard could not be loaded.');
  });

  it('greets by the time of day and opens the Energy Explainer', async () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    vi.setSystemTime(new Date(2026, 10, 20, 15, 0));
    await render(overview());
    expect(view.greeting()).toBe('Good afternoon');
    view.copilotHint();
    expect(TestBed.inject(CopilotState).open()).toBe(true);
  });
});
