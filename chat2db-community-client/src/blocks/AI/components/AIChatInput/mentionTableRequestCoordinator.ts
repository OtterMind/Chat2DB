import { ErrorCode } from '@/constants/request';
import type { IGetTableListParams } from '@/service/sql';
import type { PageType } from '@/store/ai/slices/cascader/initialState';
import type { IDBContextInfo, ITable } from '@/typings';

type LoadObjects = (params: IGetTableListParams) => Promise<{ data: { name: string }[] }>;

export function createMentionTableRequests(
  page: PageType,
  context: IDBContextInfo | null,
  services: { getTableList: LoadObjects; getViewList: LoadObjects },
  setTables: (tables: ITable[]) => void,
  clearContext: (page: PageType) => void,
) {
  let generation = 0;
  let cached: ITable[] = [];

  // Invalidate in-flight work now, before the debounced callback starts.
  function begin(searchKey: string) {
    const request = ++generation;
    return async () => {
      if (request !== generation || !context?.dataSourceId) return;
      if (!searchKey && cached.length) {
        setTables(cached);
        return;
      }
      const params = {
        dataSourceId: context.dataSourceId,
        databaseName: context.databaseName,
        schemaName: context.schemaName,
        pageNo: 1,
        pageSize: 1000,
        searchKey,
      };
      let tables;
      let views;
      try {
        tables = await services.getTableList(params);
        if (request !== generation) return;
        views = await services.getViewList(params);
      } catch (error) {
        if (request !== generation) return;
        const code = (error as { errorCode?: string } | null)?.errorCode;
        if (code === 'QUERY_DATASOURCE_ERROR' || code === ErrorCode.NeedLoggedIn) {
          cached = [];
          setTables([]);
          clearContext(page);
        }
        return;
      }
      if (request !== generation) return;

      const list = [
        ...(tables.data || []).map((item) => ({ ...item, tableType: 'TABLE' as const })),
        ...(views.data || []).map((item) => ({ ...item, tableType: 'VIEW' as const })),
      ];
      if (!searchKey) cached = list;
      setTables(list);
    };
  }

  return {
    begin,
    invalidate() {
      generation += 1;
    },
  };
}
