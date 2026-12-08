import { ACTIVE_TASK_STATUSES, ImportExportTaskStatus } from '@/constants/importExport';
import { ACTIVE_TASK_POLL_INTERVAL, FAILED_TASK_POLL_INTERVAL } from '@/store/importExport/taskCenterUtils';

export const getTaskEventPollDelay = (
  status: ImportExportTaskStatus,
  eventsLoaded: boolean,
  hasMoreEvents: boolean,
): number | null => {
  if (!eventsLoaded) return FAILED_TASK_POLL_INTERVAL;
  if (hasMoreEvents || ACTIVE_TASK_STATUSES.includes(status)) return ACTIVE_TASK_POLL_INTERVAL;
  return null;
};
