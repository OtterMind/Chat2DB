import { StateCreator } from 'zustand';
import { DashboardStore } from '../../store';
import { CommonState } from './initialState';
import { DashboardDetailRequestOwner } from './dashboardDetailRequest';
import type { IChartItem } from '@/typings';
import { runDashboardRefresh } from './refreshCurrentDashboard';
import {
  createChart,
  createDashboard,
  deleteDashboard,
  getDashboardList,
  updateDashboard,
  deleteChart,
  getDashboardById,
} from '@/service/dashboard';
import i18n from '@/i18n';
import { staticMessage } from '@chat2db/ui';
import { appendLayoutItems, filterSchemaByChartIds } from '@/utils/dashboard';

export interface CommonAction {
  /** Set up Dashboard list */
  setDashboardList: (dashboardList: CommonState['dashboardList']) => void;
  /** Request Dashboard list */
  queryDashboardList: (dashboardId?: number) => Promise<void>;
  /** Set the current Dashboard */
  setCurrentDashboard: (dashboard: CommonState['currentDashboard']) => void;
  /** Update current Dashboard */
  updateDashboard: (dashboard: CommonState['currentDashboard']) => void;
  /** Create Dashboard */
  createDashboard: (dashboard: CommonState['currentDashboard']) => void;
  /** Delete Dashboard */
  deleteDashboard: (id: number) => Promise<void>;
  // Delete DashboardItem
  deleteChart: (id: number) => Promise<void>;
  // Change the layout of the dashboard
  updateDashboardLayout: (layout: any) => void;
  getDashboardById: (id: number) => Promise<void>;
  createDashboardChart: (chart: IChartItem) => Promise<number | undefined>;
  // Refresh the current report details page
  refreshCurrentDashboard: () => Promise<boolean>;
}

const dashboardDetailRequestOwner = new DashboardDetailRequestOwner();
const chartSaves = new Map<number, Promise<void>>();

export const createCommonAction: StateCreator<DashboardStore, [['zustand/devtools', never]], [], CommonAction> = (
  set,
  get,
) => ({
  /** Set up Dashboard list */
  setDashboardList: (dashboardList) => {
    set({ dashboardList });
  },
  createDashboard: async (dashboard) => {
    if (!dashboard) return;
    try {
      const id = await createDashboard(dashboard);
      get().setSettingDashboard(undefined);
      const newDashboard = { ...dashboard, id };
      dashboardDetailRequestOwner.invalidate();
      set({
        dashboardList: [newDashboard, ...get().dashboardList],
        currentDashboard: newDashboard,
      });
      staticMessage.success(i18n('common.tips.createSuccess'));
    } catch (_error) {
      staticMessage.error('创建失败');
    }
  },
  queryDashboardList: async (dashboardId) => {
    const { dashboardListParams: pageParams, dashboardListStatus } = get();
    if (dashboardListStatus === 'loading' || !pageParams.hasNextPage) return;
    set({ dashboardListStatus: 'loading' });
    try {
      const res = await getDashboardList(pageParams);
      set({
        dashboardList: [...get().dashboardList, ...res.data],
        dashboardListParams: { ...pageParams, pageNo: pageParams.pageNo + 1, hasNextPage: !!res.hasNextPage },
        dashboardListStatus: 'success',
      });

      const { currentDashboard } = get();
      if (!currentDashboard && !dashboardId && dashboardDetailRequestOwner.pendingId == null && res.data?.[0]?.id) {
        get()
          .getDashboardById(res.data[0].id)
          .catch(() => undefined);
      }
    } catch {
      set({ dashboardListStatus: 'error' });
    }
  },
  setCurrentDashboard: async (dashboard) => {
    dashboardDetailRequestOwner.invalidate();
    set({ currentDashboard: dashboard });
  },
  updateDashboard: (dashboard) => {
    if (!dashboard) return;
    updateDashboard(dashboard).then(() => {
      set({
        currentDashboard: {
          ...(get().currentDashboard || {}),
          ...dashboard,
        },
        dashboardList: get().dashboardList.map((item) => (item.id === dashboard.id ? dashboard : item)),
      });
      get().setSettingDashboard(undefined);
    });
  },
  deleteDashboard: async (id) => {
    return deleteDashboard({ id }).then(() => {
      const dashboardList = get().dashboardList.filter((item) => item.id !== id);
      if (dashboardDetailRequestOwner.pendingId === id) dashboardDetailRequestOwner.invalidate();
      // Falling back after deletion must not cancel a switch to another dashboard.
      const { currentDashboard } = get();
      set({
        dashboardList,
        currentDashboard: currentDashboard?.id === id ? dashboardList[0] : currentDashboard,
      });
      staticMessage.success(i18n('common.text.successfullyDelete'));
    });
  },
  updateDashboardLayout: (layout) => {
    const currentDashboard: any = get().currentDashboard || {};
    // set({ currentDashboard: { ...currentDashboard, schema: JSON.stringify(layout) } });
    get().updateDashboard({ ...currentDashboard, schema: JSON.stringify(layout) });
  },
  deleteChart: (id) => {
    return deleteChart({ id }).then(() => {
      if (!get().currentDashboard?.id) return;
      const newChartIds = get().currentDashboard?.chartIds?.filter((t) => t !== id);
      const newDashboardDetail: any = {
        ...get().currentDashboard,
        chartIds: newChartIds,
        schema: filterSchemaByChartIds(newChartIds, get().currentDashboard?.schema),
      };
      set({ currentDashboard: newDashboardDetail });
      get().updateDashboard(newDashboardDetail);
    });
  },
  getDashboardById: (id) => {
    // This is not possible on the desktop
    // if (!checkIsSharePage()) {
    //   history.pushState(null, '', `/dashboard/${id}`);
    // }
    // set({ currentDashboard: null });
    return dashboardDetailRequestOwner.run(
      id,
      () => getDashboardById({ id }),
      (dashboard) => set({ currentDashboard: dashboard }),
    );
  },
  createDashboardChart: async (chart) => {
    const id = get().currentDashboard?.id;
    if (id == null) return;
    const chartId = await createChart(chart);
    // Saving replaces the whole layout. Read it only after the prior save for this dashboard settles.
    const save = async () => {
      const current = get().currentDashboard;
      const owner = current?.id === id ? current : await getDashboardById({ id });
      const chartIds = owner.chartIds || [];
      const patch = {
        id,
        chartIds: [...chartIds, chartId],
        schema: appendLayoutItems([chartId], { chartIds, schema: owner.schema || '' }),
      };
      await updateDashboard(patch);
      set(({ currentDashboard, dashboardList }) => ({
        currentDashboard: currentDashboard?.id === id ? { ...currentDashboard, ...patch } : currentDashboard,
        dashboardList: dashboardList.map((item) => (item.id === id ? { ...item, ...patch } : item)),
      }));
    };
    const previous = chartSaves.get(id);
    const saving = previous ? previous.then(save, save) : save();
    chartSaves.set(id, saving);
    try {
      await saving;
      return chartId;
    } finally {
      if (chartSaves.get(id) === saving) chartSaves.delete(id);
    }
  },
  refreshCurrentDashboard: async () => {
    const currentDashboardId = get().currentDashboard?.id;
    // The previous dashboard remains visible while the selected dashboard is loading.
    const pendingId = dashboardDetailRequestOwner.pendingId;
    if (pendingId != null && pendingId !== currentDashboardId) return false;
    return runDashboardRefresh(currentDashboardId, (dashboardId) => get().getDashboardById(dashboardId));
  },
});
