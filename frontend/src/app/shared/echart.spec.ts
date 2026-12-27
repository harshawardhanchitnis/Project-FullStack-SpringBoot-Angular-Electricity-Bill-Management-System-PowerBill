import { signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { ThemeStore } from '../core/ui-state';
import { ChartPalette, EChart } from './echart';

const echarts = vi.hoisted(() => {
  const chart = { setOption: vi.fn(), resize: vi.fn(), dispose: vi.fn() };
  return { chart, use: vi.fn(), init: vi.fn(() => chart) };
});
// The real library needs a canvas. Failing "use" makes the import of echart-parts fail, as a dropped connection does.
vi.mock('echarts/core', () => ({ use: echarts.use, init: echarts.init }));

type Render = (build: (colors: ChartPalette) => Record<string, unknown>) => Promise<void>;

describe('EChart', () => {
  afterEach(() => vi.restoreAllMocks());

  it('loads ECharts again on the next render after a failed download', async () => {
    const host = EChart.prototype as unknown as { render: Render };
    const render = host.render;
    const attempts: Promise<void>[] = [];
    vi.spyOn(host, 'render').mockImplementation(function (this: EChart, build) {
      const attempt = render.call(this, build);
      attempts.push(attempt);
      return attempt.catch(() => undefined);
    });
    echarts.use.mockImplementationOnce(() => {
      throw new Error('connection lost');
    });
    TestBed.configureTestingModule({ providers: [{ provide: ThemeStore, useValue: { dark: signal(false) } }] });
    const fixture = TestBed.createComponent(EChart);
    fixture.componentRef.setInput('label', 'Usage');
    fixture.componentRef.setInput('options', () => ({ series: ['first'] }));
    fixture.detectChanges();
    await expect(attempts[0]).rejects.toThrow('connection lost');
    expect(echarts.init).not.toHaveBeenCalled();

    // A browser fetches a failed module again; the test runner remembers the failure until its modules are reset.
    vi.resetModules();
    fixture.componentRef.setInput('options', () => ({ series: ['second'] }));
    fixture.detectChanges();
    await attempts[1];
    fixture.detectChanges();
    expect(echarts.chart.setOption).toHaveBeenCalledWith(expect.objectContaining({ series: ['second'] }), { notMerge: true });
    expect((fixture.nativeElement as HTMLElement).querySelector('.skeleton')).toBeNull();
  });
});
