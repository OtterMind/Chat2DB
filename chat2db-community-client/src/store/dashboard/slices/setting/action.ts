import { StateCreator } from 'zustand';
import { IDashboardItem } from '@/typings';
import { DashboardStore } from '../../store';

export interface SettingAction {
  /** Set the Dashboard in Setting */
  setSettingDashboard: (dashboard?: IDashboardItem) => void;
  /** Handle setting pop-up box confirmation */
  handleConfirmSettingModal: (dashboard: IDashboardItem) => Promise<void>;
}

export const createSettingAction: StateCreator<DashboardStore, [['zustand/devtools', never]], [], SettingAction> = (
  set,
  get,
) => ({
  setSettingDashboard: (dashboard) => {
    set({ settingDashboard: dashboard });
  },
  handleConfirmSettingModal: async (dashboard) => {
    if (dashboard.id === undefined) {
      await get().createDashboard(dashboard);
      return;
    }
    const editing = get().settingDashboard;
    try {
      await get().updateDashboard(dashboard);
    } catch {
      // The request layer reports the error. Keep this form available for retry.
      return;
    }
    if (get().settingDashboard === editing) set({ settingDashboard: undefined });
  },
});
