import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { Component, input } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { ChartPalette, EChart } from '../../shared/echart';
import { Executive } from './executive';

/** Stands in for the ECharts host, which needs a real canvas. */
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

function overview(compliancePct = 92) {
  return {
    revenue: [{ month: '2026-10', bills: 40, billedInr: 120000, collectedInr: 110000, billedKwh: 15000 }],
    billedLast12Inr: 1_440_000, collectedLast12Inr: 1_300_000, collectionEfficiencyPct: 90.3, outstandingInr: 52_000,
    aging: [
      { bucket: 'Not yet due', bills: 10, outstandingInr: 30_000 },
      { bucket: '1-30 days', bills: 5, outstandingInr: 15_000 },
      { bucket: '31-60 days', bills: 2, outstandingInr: 7_000 },
    ],
    slabDistribution: [{ band: '0-100 kWh', bills: 12 }],
    anomalies: { open: 3, investigating: 1, confirmedTamper: 1, confirmedFault: 2, falsePositive: 0,
      openByType: [{ key: 'ZERO_CONSUMPTION', count: 4 }, { key: 'REVERSE_FLOW', count: 1 }], openBySeverity: [] },
    sla: { openTickets: 7, breachedOpen: 2, resolvedLast90Days: 40, compliancePct, averageResolutionHours: 20, averageCsat: 4.4,
      openByPriority: [{ priority: 'HIGH', count: 3 }] },
    consumers: 30, meters: 34,
    regions: [
      { regionZone: 'Pune West', city: 'Pune', meters: 10, meteredKwh: 5000, billedKwh: 4000, lossProxyPct: 20,
        billedInr: 40000, collectedInr: 28000, collectionEfficiencyPct: 70, overdueInr: 9000, openAnomalies: 2 },
      { regionZone: 'Nashik', city: 'Nashik', meters: 5, meteredKwh: 2000, billedKwh: 1960, lossProxyPct: null,
        billedInr: 15000, collectedInr: 15000, collectionEfficiencyPct: null, overdueInr: 0, openAnomalies: 0 },
    ],
  };
}

interface ExecutiveView {
  error(): string | null;
  overdueAmount(): number;
  overdueHint(): string;
  share(count: number): number;
  lossTone(pct: number | null): string;
  collectionTone(pct: number | null): string;
  slaGauge(): (colors: ChartPalette) => { series: { progress: { itemStyle: { color: string } } }[] };
  agingChart(): (colors: ChartPalette) => { yAxis: { data: string[] } };
}

describe('Executive', () => {
  let http: HttpTestingController;
  let fixture: ComponentFixture<Executive>;
  let view: ExecutiveView;

  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting()] });
    TestBed.overrideComponent(Executive, { remove: { imports: [EChart] }, add: { imports: [ChartStub] } });
    http = TestBed.inject(HttpTestingController);
    fixture = TestBed.createComponent(Executive);
    view = fixture.componentInstance as unknown as ExecutiveView;
  });

  afterEach(() => http.verify());

  /** Lets promise continuations land, then waits for the change detection they schedule. */
  async function settle(): Promise<void> {
    await new Promise((resolve) => setTimeout(resolve));
    await fixture.whenStable();
  }

  async function respond(body: object, status = 200): Promise<void> {
    const request = http.expectOne('/api/v1/ops/analytics/executive');
    if (status === 200) request.flush(body);
    else request.flush(body, { status, statusText: 'Error' });
    await settle();
  }

  it('colours the loss proxy: up to 8% is fine, above 15% is bad', async () => {
    await respond(overview());
    expect(view.lossTone(null)).toBe('text-faint');
    expect(view.lossTone(0)).toBe('text-ok');
    expect(view.lossTone(8)).toBe('text-ok');
    expect(view.lossTone(8.1)).toBe('text-warn');
    expect(view.lossTone(15)).toBe('text-warn');
    expect(view.lossTone(15.1)).toBe('text-bad');
  });

  it('colours collection efficiency: 90% and above is fine, below 75% is bad', async () => {
    await respond(overview());
    expect(view.collectionTone(null)).toBe('text-faint');
    expect(view.collectionTone(100)).toBe('text-ok');
    expect(view.collectionTone(90)).toBe('text-ok');
    expect(view.collectionTone(89.9)).toBe('text-warn');
    expect(view.collectionTone(75)).toBe('text-warn');
    expect(view.collectionTone(74.9)).toBe('text-bad');
  });

  it('counts only past-due receivables as overdue and scales anomaly bars to the largest type', async () => {
    await respond(overview());
    expect(view.overdueAmount()).toBe(22_000);
    expect(view.overdueHint()).toBe('₹22,000 past due');
    expect(view.share(4)).toBe(100);
    expect(view.share(1)).toBe(25);
    expect(view.agingChart()(COLORS).yAxis.data).toEqual(['Not yet due', '1-30 days', '31-60 days']);
  });

  it('renders the regional table with tones and dashes for missing ratios', async () => {
    await respond(overview());
    const rows = Array.from((fixture.nativeElement as HTMLElement).querySelectorAll('tbody tr'));
    const cells = (row: Element) => Array.from(row.querySelectorAll('td'));
    expect(cells(rows[0])[4].textContent?.trim()).toBe('20%');
    expect(cells(rows[0])[4].className).toContain('text-bad');
    expect(cells(rows[0])[6].className).toContain('text-bad');
    expect(cells(rows[1])[4].textContent?.trim()).toBe('—');
    expect(cells(rows[1])[6].className).toContain('text-faint');
    expect(cells(rows[1])[0].textContent?.trim()).toBe('Nashik');
    expect(cells(rows[0])[0].textContent).toContain('Pune');
  });

  it('colours the SLA gauge by compliance band', async () => {
    await respond(overview(90));
    expect(view.slaGauge()(COLORS).series[0].progress.itemStyle.color).toBe('ok');
    for (const [compliance, tone] of [[75, 'warn'], [74.9, 'bad']] as const) {
      const reload = fixture.componentInstance.load();
      await respond(overview(compliance));
      await reload;
      expect(view.slaGauge()(COLORS).series[0].progress.itemStyle.color).toBe(tone);
    }
  });

  it('shows an error that can be retried', async () => {
    await respond({ detail: 'Analytics are warming up.' }, 503);
    expect(view.error()).toBe('Analytics are warming up.');
    expect((fixture.nativeElement as HTMLElement).textContent).toContain('Analytics are warming up.');

    const retry = fixture.componentInstance.load();
    await respond(overview());
    await retry;
    expect(view.error()).toBeNull();
    expect(view.overdueAmount()).toBe(22_000);
  });
});
