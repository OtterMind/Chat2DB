const DEFAULT_NAME_PREFIXES = [
  ['Import SQL file', 'workspace.task.name.importSql'],
  ['Import table data', 'workspace.task.name.importTable'],
  ['Export table data', 'workspace.task.name.exportTable'],
  ['Export database structure', 'workspace.task.name.exportDatabaseStructure'],
  ['Export database data', 'workspace.task.name.exportDatabaseData'],
  ['Export database structure and data', 'workspace.task.name.exportDatabaseStructureAndData'],
  ['Export database SQL', 'workspace.task.name.exportDatabaseSql'],
  ['Export all query results as CSV', 'workspace.task.name.exportAllQueryResultsCsv'],
  ['Export all query results as XLSX', 'workspace.task.name.exportAllQueryResultsXlsx'],
  ['Export all query results as INSERT SQL', 'workspace.task.name.exportAllQueryResultsInsertSql'],
  ['Export current page results as CSV', 'workspace.task.name.exportCurrentPageQueryResultsCsv'],
  ['Export current page results as XLSX', 'workspace.task.name.exportCurrentPageQueryResultsXlsx'],
  ['Export current page results as INSERT SQL', 'workspace.task.name.exportCurrentPageQueryResultsInsertSql'],
] as const;

const WIZARD_IMPORT_NAME = /^Import (.+)$/;

export type TaskNameMessageKey =
  | 'workspace.task.name.importSql'
  | 'workspace.task.name.importTable'
  | 'workspace.task.name.exportTable'
  | 'workspace.task.name.exportDatabaseStructure'
  | 'workspace.task.name.exportDatabaseData'
  | 'workspace.task.name.exportDatabaseStructureAndData'
  | 'workspace.task.name.exportDatabaseSql'
  | 'workspace.task.name.exportAllQueryResultsCsv'
  | 'workspace.task.name.exportAllQueryResultsXlsx'
  | 'workspace.task.name.exportAllQueryResultsInsertSql'
  | 'workspace.task.name.exportCurrentPageQueryResultsCsv'
  | 'workspace.task.name.exportCurrentPageQueryResultsXlsx'
  | 'workspace.task.name.exportCurrentPageQueryResultsInsertSql'
  | 'workspace.task.name.importTarget';

type Translate = (key: TaskNameMessageKey, ...args: Array<string | number>) => string;

export const formatTaskName = (name: string, translate: Translate) => {
  for (const [prefix, key] of DEFAULT_NAME_PREFIXES) {
    if (name === prefix) {
      return translate(key);
    }
    if (name.startsWith(`${prefix} - `)) {
      return `${translate(key)}${name.slice(prefix.length)}`;
    }
  }
  const wizardImport = WIZARD_IMPORT_NAME.exec(name);
  return wizardImport ? translate('workspace.task.name.importTarget', wizardImport[1]) : name;
};
