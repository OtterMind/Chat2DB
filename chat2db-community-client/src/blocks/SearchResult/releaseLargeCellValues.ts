import type { IManageResultData } from '@/typings/database';
import sqlService from '@/service/sql';

export function collectLargeCellValueIds(resultData?: IManageResultData | null): string[] {
  const ids = new Set<string>();
  (resultData?.dataList || []).forEach((row) => {
    (row || []).forEach((cell) => {
      const largeValueId = cell?.largeValueId;
      if (largeValueId) {
        ids.add(largeValueId);
      }
    });
  });
  return [...ids];
}

export function releaseLargeCellValues(largeValueIds?: string[]) {
  if (!largeValueIds?.length) {
    return;
  }
  void sqlService.releaseLargeCellValues({ largeValueIds }).catch(() => undefined);
}
