import type { IDashboardItem } from '@/typings';
import { filterSchemaByChartIds } from '@/utils/dashboard';

export function isDashboardMutationCurrent(
  currentDashboard: IDashboardItem | null | undefined,
  updatedDashboard: IDashboardItem,
) {
  return updatedDashboard.id != null && currentDashboard?.id === updatedDashboard.id;
}

export function resolveDashboardMutationState(
  currentDashboard: IDashboardItem | null | undefined,
  dashboardList: IDashboardItem[],
  updatedDashboard: IDashboardItem,
) {
  const ownsCurrentDashboard = isDashboardMutationCurrent(currentDashboard, updatedDashboard);
  const updatedDashboardId = updatedDashboard.id;

  return {
    currentDashboard: ownsCurrentDashboard
      ? { ...currentDashboard, ...updatedDashboard }
      : currentDashboard,
    dashboardList:
      updatedDashboardId == null
        ? dashboardList
        : dashboardList.map((item) =>
            item.id === updatedDashboardId ? { ...item, ...updatedDashboard } : item,
          ),
  };
}

interface ChartDeletionActions {
  current: () => IDashboardItem | null | undefined;
  lookup?: (id: number) => IDashboardItem | undefined;
  remove: (chartId: number) => Promise<unknown>;
  publish: (patch: IDashboardItem) => void;
  save: (patch: IDashboardItem) => Promise<unknown>;
}

interface PendingDeletions {
  count: number;
  removed: Set<number>;
  saved: Promise<unknown>;
}

export function createDashboardChartDeleter({ current, lookup, remove, publish, save }: ChartDeletionActions) {
  const pending = new Map<number, PendingDeletions>();
  return async (chartId: number) => {
    const owner = current();
    if (owner?.id == null) return;
    const { id } = owner;
    const cached = lookup?.(id);
    const batch = pending.get(id) ?? { count: 0, removed: new Set<number>(), saved: Promise.resolve() };
    batch.count += 1;
    pending.set(id, batch);
    try {
      await remove(chartId);
      batch.removed.add(chartId);
      const selected = current();
      // A refresh after pinning updates the detail, not the list. Only use fields
      // changed in the list since deletion started, never its older snapshot.
      let { chartIds: ids, schema } = selected?.id === id ? selected : owner;
      if (selected?.id !== id && cached) {
        const latest = lookup?.(id);
        if (latest?.chartIds && latest.chartIds !== cached.chartIds) ids = latest.chartIds;
        if (latest?.schema != null && latest.schema !== cached.schema) schema = latest.schema;
      }
      const chartIds = ids?.filter((item) => !batch.removed.has(item));
      const patch = { id, chartIds, schema: filterSchemaByChartIds(chartIds, schema) };
      publish(patch);
      // Each save replaces the chart list, so persist successful deletions in completion order.
      const saving = batch.saved.then(() => save(patch));
      batch.saved = saving.catch(() => undefined);
      await saving;
    } finally {
      batch.count -= 1;
      if (!batch.count) pending.delete(id);
    }
  };
}
