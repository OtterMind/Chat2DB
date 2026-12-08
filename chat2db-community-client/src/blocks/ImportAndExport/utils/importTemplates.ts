import { ImportExportFileType } from '@/constants/importExport';
import type { ICsvOptions, IExcelOptions, IJsonOptions } from '@/typings/importExport';

export const IMPORT_TEMPLATE_STORAGE_PREFIX = 'chat2db.importTemplate';

const LEGACY_STORAGE_KEY_PREFIX = `${IMPORT_TEMPLATE_STORAGE_PREFIX}.`;

export interface ImportTemplateFormatOptions {
  csvOptions?: ICsvOptions;
  excelOptions?: IExcelOptions;
  jsonOptions?: IJsonOptions;
}

export const IMPORT_TEMPLATE_FILE_TYPES: readonly ImportExportFileType[] = [
  ImportExportFileType.CSV,
  ImportExportFileType.XLSX,
  ImportExportFileType.XLS,
  ImportExportFileType.JSON,
];

export interface ImportTemplate {
  name: string;
  createdAt: number;
  fileType?: ImportExportFileType;
  formatOptions?: ImportTemplateFormatOptions;
}

export interface ImportTemplateStorage {
  getItem: (key: string) => string | null;
  setItem: (key: string, value: string) => void;
  removeItem: (key: string) => void;
  length?: number;
  key?: (index: number) => string | null;
}

export interface ImportTemplateStore {
  list: (fileType?: string) => Promise<unknown>;
  save: (template: ImportTemplate) => Promise<unknown>;
  remove: (name: string, fileType?: string) => Promise<unknown>;
}

export interface ImportTemplateAccessOptions {
  store?: ImportTemplateStore;
  storage?: ImportTemplateStorage | null;
  fileType?: string;
}

export type ImportTemplateSaveStatus = 'created' | 'overwritten' | 'nameExists' | 'invalidName' | 'storageUnavailable';

export interface ImportTemplateSaveResult {
  status: ImportTemplateSaveStatus;
  templates: ImportTemplate[];
}

export interface ImportTemplateDeleteResult {
  status: 'deleted' | 'missing' | 'storageUnavailable';
  templates: ImportTemplate[];
}

export interface ImportTemplateMigrationResult {
  migrated: number;
  keptKeys: string[];
}

const isNonEmptyString = (value: unknown): value is string => typeof value === 'string' && value.trim() !== '';

const asRecord = (value: unknown): Record<string, unknown> | undefined =>
  value !== null && typeof value === 'object' && !Array.isArray(value) ? (value as Record<string, unknown>) : undefined;

export const getImportTemplateStorage = (): ImportTemplateStorage | null => {
  try {
    if (typeof window === 'undefined') {
      return null;
    }
    return window.localStorage ?? null;
  } catch {
    return null;
  }
};

const normalizeFormatOptions = (value: unknown): ImportTemplateFormatOptions | undefined => {
  const record = asRecord(value);
  if (!record) {
    return undefined;
  }
  const formatOptions: ImportTemplateFormatOptions = {
    csvOptions: asRecord(record.csvOptions) as ICsvOptions | undefined,
    excelOptions: asRecord(record.excelOptions) as IExcelOptions | undefined,
    jsonOptions: asRecord(record.jsonOptions) as IJsonOptions | undefined,
  };
  if (!formatOptions.csvOptions && !formatOptions.excelOptions && !formatOptions.jsonOptions) {
    return undefined;
  }
  Object.keys(formatOptions).forEach((key) => {
    if (formatOptions[key as keyof ImportTemplateFormatOptions] === undefined) {
      delete formatOptions[key as keyof ImportTemplateFormatOptions];
    }
  });
  return formatOptions;
};

export const normalizeTemplateFileType = (value: unknown): ImportExportFileType | undefined => {
  if (typeof value !== 'string') {
    return undefined;
  }
  const candidate = value.trim().toUpperCase();
  return IMPORT_TEMPLATE_FILE_TYPES.find((fileType) => fileType === candidate);
};

export const inferTemplateFileType = (
  formatOptions?: ImportTemplateFormatOptions,
): ImportExportFileType | undefined => {
  if (!formatOptions) {
    return undefined;
  }
  if (formatOptions.csvOptions) {
    return ImportExportFileType.CSV;
  }
  if (formatOptions.excelOptions) {
    return ImportExportFileType.XLSX;
  }
  if (formatOptions.jsonOptions) {
    return ImportExportFileType.JSON;
  }
  return undefined;
};

export const templateOptionKey = (fileType?: string | null): keyof ImportTemplateFormatOptions | undefined => {
  switch (normalizeTemplateFileType(fileType)) {
    case ImportExportFileType.CSV:
      return 'csvOptions';
    case ImportExportFileType.JSON:
      return 'jsonOptions';
    case ImportExportFileType.XLS:
    case ImportExportFileType.XLSX:
      return 'excelOptions';
    default:
      return undefined;
  }
};

export const normalizeImportTemplate = (value: unknown): ImportTemplate | null => {
  const record = asRecord(value);
  if (!record || !isNonEmptyString(record.name)) {
    return null;
  }
  const formatOptions = normalizeFormatOptions(record.formatOptions);
  if (!formatOptions) {
    return null;
  }
  const fileType = normalizeTemplateFileType(record.fileType) ?? inferTemplateFileType(formatOptions);
  return {
    name: record.name.trim(),
    createdAt: typeof record.createdAt === 'number' && Number.isFinite(record.createdAt) ? record.createdAt : 0,
    ...(fileType ? { fileType } : {}),
    formatOptions,
  };
};

export const filterImportTemplatesByFileType = (
  templates: ImportTemplate[],
  fileType?: string | null,
): ImportTemplate[] => {
  if (fileType === undefined || fileType === null || fileType === '') {
    return templates;
  }
  const wanted = normalizeTemplateFileType(fileType);
  if (!wanted) {
    return [];
  }
  return templates.filter((template) => !template.fileType || template.fileType === wanted);
};

export const normalizeImportTemplates = (value: unknown): ImportTemplate[] => {
  const list = Array.isArray(value) ? value : asRecord(value)?.templates;
  if (!Array.isArray(list)) {
    return [];
  }
  const seen = new Set<string>();
  const templates: ImportTemplate[] = [];
  list.forEach((item) => {
    const template = normalizeImportTemplate(item);
    if (template && !seen.has(template.name)) {
      seen.add(template.name);
      templates.push(template);
    }
  });
  return templates;
};

export const parseImportTemplates = (raw: string | null): ImportTemplate[] => {
  if (!isNonEmptyString(raw)) {
    return [];
  }
  try {
    return normalizeImportTemplates(JSON.parse(raw as string));
  } catch {
    return [];
  }
};

let defaultStore: ImportTemplateStore | undefined;

const resolveStore = async (store?: ImportTemplateStore): Promise<ImportTemplateStore> => {
  if (store) {
    return store;
  }
  if (!defaultStore) {
    const { default: importExportServices } = await import('@/service/importExport');
    defaultStore = {
      list: (fileType) => importExportServices.listImportTemplates(fileType ? { fileType } : undefined),
      save: (template) => importExportServices.saveImportTemplate(template),
      remove: (name, fileType) => importExportServices.deleteImportTemplate(fileType ? { name, fileType } : { name }),
    };
  }
  return defaultStore;
};

export const listImportTemplates = async (
  options: ImportTemplateAccessOptions = {},
): Promise<ImportTemplate[]> => {
  try {
    const store = await resolveStore(options.store);
    return normalizeImportTemplates(await store.list(options.fileType));
  } catch {
    return [];
  }
};

export const saveImportTemplate = async (
  template: ImportTemplate,
  options: ImportTemplateAccessOptions & { overwrite?: boolean } = {},
): Promise<ImportTemplateSaveResult> => {
  const name = typeof template.name === 'string' ? template.name.trim() : '';
  const existing = await listImportTemplates({ ...options, fileType: undefined });
  if (!name || !template.formatOptions) {
    return { status: 'invalidName', templates: existing };
  }
  const normalized: ImportTemplate = { ...template, name };
  const index = existing.findIndex((item) => item.name === name);
  if (index >= 0 && !options.overwrite) {
    return { status: 'nameExists', templates: existing };
  }
  try {
    const store = await resolveStore(options.store);
    const stored = normalizeImportTemplates(await store.save(normalized));
    return {
      status: index >= 0 ? 'overwritten' : 'created',
      templates: stored.length ? stored : replaceTemplate(existing, normalized),
    };
  } catch {
    return { status: 'storageUnavailable', templates: existing };
  }
};

export const deleteImportTemplate = async (
  name: string,
  options: ImportTemplateAccessOptions = {},
): Promise<ImportTemplateDeleteResult> => {
  const existing = await listImportTemplates(options);
  const known = existing.some((template) => template.name === name);
  try {
    const store = await resolveStore(options.store);
    const stored = normalizeImportTemplates(await store.remove(name, options.fileType));
    return {
      status: known ? 'deleted' : 'missing',
      templates: stored.length ? stored : existing.filter((template) => template.name !== name),
    };
  } catch {
    return { status: 'storageUnavailable', templates: existing };
  }
};

export const migrateLegacyImportTemplates = async (
  options: ImportTemplateAccessOptions = {},
): Promise<ImportTemplateMigrationResult> => {
  const storage = options.storage === undefined ? getImportTemplateStorage() : options.storage;
  const legacyKeys = listLegacyStorageKeys(storage);
  if (!legacyKeys.length) {
    return { migrated: 0, keptKeys: [] };
  }
  const templates = collectLegacyTemplates(storage, legacyKeys);
  if (!templates.length) {
    legacyKeys.forEach((key) => removeStoredItem(storage, key));
    return { migrated: 0, keptKeys: [] };
  }
  const store = await resolveStore(options.store).catch(() => undefined);
  if (!store) {
    return { migrated: 0, keptKeys: legacyKeys };
  }
  let migrated = 0;
  try {
    for (const template of templates) {
      await store.save(template);
      migrated += 1;
    }
  } catch {
    return { migrated, keptKeys: legacyKeys };
  }
  legacyKeys.forEach((key) => removeStoredItem(storage, key));
  return { migrated, keptKeys: [] };
};

export const loadImportTemplates = async (
  options: ImportTemplateAccessOptions = {},
): Promise<ImportTemplate[]> => {
  await migrateLegacyImportTemplates(options);
  return listImportTemplates(options);
};

const replaceTemplate = (templates: ImportTemplate[], template: ImportTemplate): ImportTemplate[] => {
  const index = templates.findIndex((item) => item.name === template.name);
  if (index < 0) {
    return [...templates, template];
  }
  return templates.map((item, itemIndex) => (itemIndex === index ? template : item));
};

const listLegacyStorageKeys = (storage: ImportTemplateStorage | null): string[] => {
  if (!storage || typeof storage.length !== 'number' || typeof storage.key !== 'function') {
    return [];
  }
  const keys: string[] = [];
  for (let index = 0; index < storage.length; index += 1) {
    const key = storage.key(index);
    if (key && key.startsWith(LEGACY_STORAGE_KEY_PREFIX)) {
      keys.push(key);
    }
  }
  return keys;
};

const collectLegacyTemplates = (storage: ImportTemplateStorage | null, keys: string[]): ImportTemplate[] => {
  if (!storage) {
    return [];
  }
  const byName = new Map<string, ImportTemplate>();
  keys.forEach((key) => {
    let raw: string | null = null;
    try {
      raw = storage.getItem(key);
    } catch {
      raw = null;
    }
    parseImportTemplates(raw).forEach((template) => {
      const existing = byName.get(template.name);
      if (!existing || template.createdAt >= existing.createdAt) {
        byName.set(template.name, template);
      }
    });
  });
  return Array.from(byName.values());
};

const removeStoredItem = (storage: ImportTemplateStorage | null, key: string) => {
  try {
    storage?.removeItem(key);
  } catch {
    return;
  }
};
