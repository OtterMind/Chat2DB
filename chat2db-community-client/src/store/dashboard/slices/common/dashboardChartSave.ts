import { createChart, getDashboardById, updateDashboard } from '@/service/dashboard';
import type { IChartItem, IDashboardItem } from '@/typings';
import { appendLayoutItems } from '@/utils/dashboard';
import { enqueueDashboardChartSave } from './dashboardChartQueue';

export function createDashboardChartSaver(
  current: () => IDashboardItem | null | undefined,
  publish: (patch: IDashboardItem & { id: number }) => void,
) {
  return async (chart: IChartItem) => {
    const id = current()?.id;
    if (id == null) return;
    const chartId = await createChart(chart);
    await enqueueDashboardChartSave(id, async () => {
      const selected = current();
      const owner = selected?.id === id ? selected : await getDashboardById({ id });
      const chartIds = owner.chartIds || [];
      const patch = {
        id,
        chartIds: [...chartIds, chartId],
        schema: appendLayoutItems([chartId], { chartIds, schema: owner.schema || '' }),
      };
      await updateDashboard(patch);
      publish(patch);
    });
    return chartId;
  };
}
