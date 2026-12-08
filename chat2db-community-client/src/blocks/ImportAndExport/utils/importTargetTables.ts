import type { ITable } from '@/typings';

export const IMPORT_TARGET_TABLE_PAGE_SIZE = 200;

export interface ImportTargetTableOption {
  value: string;
  label: string;
}

export interface ImportTargetTableSwitchPlan {
  tableName: string;
  mappingCleared: boolean;
  previewReloadRequired: boolean;
  notifyMappingCleared: boolean;
}

const asTableName = (value?: string | null): string => (typeof value === 'string' ? value.trim() : '');

export const toImportTargetTableOptions = (tables?: ITable[] | null): ImportTargetTableOption[] => {
  const seen = new Set<string>();
  const options: ImportTargetTableOption[] = [];
  (tables ?? []).forEach((table) => {
    const value = asTableName(table?.name);
    if (!value || seen.has(value)) {
      return;
    }
    seen.add(value);
    options.push({ value, label: value });
  });
  return options;
};

export const appendImportTargetTableOptions = (
  current: ImportTargetTableOption[],
  incoming: ImportTargetTableOption[],
): ImportTargetTableOption[] => {
  const seen = new Set(current.map((option) => option.value));
  const appended = incoming.filter((option) => !seen.has(option.value));
  return appended.length ? [...current, ...appended] : current;
};

export const planImportTargetTableSwitch = (input: {
  previousTableName?: string | null;
  nextTableName?: string | null;
  fileSelected: boolean;
}): ImportTargetTableSwitchPlan => {
  const previousTableName = asTableName(input.previousTableName);
  const nextTableName = asTableName(input.nextTableName);
  if (!nextTableName || nextTableName === previousTableName) {
    return {
      tableName: previousTableName,
      mappingCleared: false,
      previewReloadRequired: false,
      notifyMappingCleared: false,
    };
  }
  return {
    tableName: nextTableName,
    mappingCleared: true,
    previewReloadRequired: true,
    notifyMappingCleared: input.fileSelected,
  };
};

export const shouldLoadMoreImportTargetTables = (state: { hasNextPage: boolean; loading: boolean }): boolean =>
  state.hasNextPage && !state.loading;
