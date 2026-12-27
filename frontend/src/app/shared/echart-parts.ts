import { BarChart, GaugeChart, HeatmapChart, LineChart, PieChart } from 'echarts/charts';
import {
  DatasetComponent, GridComponent, LegendComponent, MarkAreaComponent, MarkLineComponent, TooltipComponent,
  VisualMapComponent,
} from 'echarts/components';
import * as core from 'echarts/core';
import { CanvasRenderer } from 'echarts/renderers';

/**
 * The ECharts parts GridIQ uses. Static named imports let the build drop the rest of the library; importing the ECharts
 * modules dynamically keeps all of it. Only echart.ts imports this file, and only dynamically.
 */
core.use([
  BarChart, LineChart, PieChart, GaugeChart, HeatmapChart,
  GridComponent, TooltipComponent, LegendComponent, VisualMapComponent, MarkLineComponent, MarkAreaComponent,
  DatasetComponent, CanvasRenderer,
]);

export { core };
