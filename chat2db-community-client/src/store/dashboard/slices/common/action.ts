import { createDashboardChartDeleter, resolveDashboardMutationState } from './dashboardMutation';
import { StateCreator } from 'zustand';
import { DashboardStore } from '../../store';
import { CommonState } from './initialState';
import { createDashboardChartSaver } from './dashboardChartSave';
import { DashboardDetailRequestOwner } from './dashboardDetailRequest';
import type { IChartItem } from '@/typings';
import { runDashboardRefresh } from './refreshCurrentDashboard';
import {
  createDashboard,
  deleteDashboard,
  getDashboardList,
  updateDashboard,
  deleteChart,
  getDashboardById,
} from '@/service/dashboard';
import i18n from '@/i18n';
import { staticMessage } from '@chat2db/ui';

export interface CommonAction {
  /** Set up Dashboard list */
  setDashboardList: (dashboardList: CommonState['dashboardList']) => void;
  /** Request Dashboard list */
  queryDashboardList: (dashboardId?: number) => Promise<void>;
  /** Set the current Dashboard */
  setCurrentDashboard: (dashboard: CommonState['currentDashboard']) => void;
  /** Update current Dashboard */
  updateDashboard: (dashboard: CommonState['currentDashboard']) => Promise<void>;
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
      if (!currentDashboard && !dashboardId && res.data?.[0]?.id) {
        get().getDashboardById(res.data?.[0]?.id);
      }
    } catch {
      set({ dashboardListStatus: 'error' });
    }
  },
  setCurrentDashboard: async (dashboard) => {
    dashboardDetailRequestOwner.invalidate();
    set({ currentDashboard: dashboard });
  },
  updateDashboard: async (dashboard) => {
    if (!dashboard) return;
    await updateDashboard(dashboard);
    set(resolveDashboardMutationState(get().currentDashboard, get().dashboardList, dashboard));
  },
  deleteDashboard: async (id) => {
    return deleteDashboard({ id }).then(() => {
      const dashboardList = get().dashboardList.filter((item) => item.id !== id);
      set({
        dashboardList: dashboardList,
      });
      // If you delete the currently selected dashboard
      const { currentDashboard } = get();
      if (currentDashboard?.id === id) {
        get().setCurrentDashboard(dashboardList[0]);
      }
      staticMessage.success(i18n('common.text.successfullyDelete'));
    });
  },
  updateDashboardLayout: (layout) => {
    const id = get().currentDashboard?.id;
    if (id == null) return;
    get()
      .updateDashboard({ id, schema: JSON.stringify(layout) })
      .catch(() => undefined);
  },
  deleteChart: createDashboardChartDeleter({
    current: () => get().currentDashboard,
    lookup: (id) => get().dashboardList.find((item) => item.id === id),
    remove: (id) => deleteChart({ id }),
    publish: (patch) => {
      dashboardDetailRequestOwner.recordSavedLayout(patch);
      set(resolveDashboardMutationState(get().currentDashboard, get().dashboardList, patch));
    },
    save: updateDashboard,
  }),
  getDashboardById: (id) => {
    // This is not possible on the desktop
    // if (!checkIsSharePage()) {
    //   history.pushState(null, '', `/dashboard/${id}`);
    // }
    // set({ currentDashboard: null });
    return dashboardDetailRequestOwner.run(
      id,
      () => getDashboardById({ id }),
      (dashboard, layout) => {
        const detail = layout ? { ...dashboard, ...layout } : dashboard;
        set(({ dashboardList }) => ({
          currentDashboard: detail,
          dashboardList: dashboardList.map((item) => (item.id === id ? detail : item)),
        }));
      },
    );
  },
  createDashboardChart: createDashboardChartSaver(
    () => get().currentDashboard,
    (patch) => {
      const { id } = patch;
      // Keep a pending selection, but do not let its older layout undo a successful save.
      dashboardDetailRequestOwner.recordSavedLayout(patch);
      set(({ currentDashboard, dashboardList }) => ({
        currentDashboard: currentDashboard?.id === id ? { ...currentDashboard, ...patch } : currentDashboard,
        dashboardList: dashboardList.map((item) => (item.id === id ? { ...item, ...patch } : item)),
      }));
    },
  ),
  refreshCurrentDashboard: async () => {
    const currentDashboardId = get().currentDashboard?.id;
    // The previous dashboard remains visible while the selected dashboard is loading.
    const pendingId = dashboardDetailRequestOwner.pendingId;
    if (pendingId != null && pendingId !== currentDashboardId) return false;
    return runDashboardRefresh(currentDashboardId, (dashboardId) => get().getDashboardById(dashboardId));
  },
});
