import { DatabaseTypeCode } from '@/constants/common';
import type { ImportDuplicatePolicy, ImportFailurePolicy } from '@/typings/importExport';

export interface ImportPolicies {
  duplicatePolicy: ImportDuplicatePolicy;
  failurePolicy: ImportFailurePolicy;
}

export const DEFAULT_IMPORT_POLICIES: ImportPolicies = {
  duplicatePolicy: 'INSERT',
  failurePolicy: 'ABORT',
};

const DUPLICATE_IGNORE_DATABASES = new Set<string>([
  DatabaseTypeCode.MYSQL,
  DatabaseTypeCode.MARIADB,
  DatabaseTypeCode.TIDB,
  DatabaseTypeCode.STARROCKS,
  DatabaseTypeCode.DORIS,
  DatabaseTypeCode.OCEANBASE,
  DatabaseTypeCode.POSTGRESQL,
]);

export const supportsDuplicateIgnore = (databaseType?: string | null): boolean =>
  !databaseType || DUPLICATE_IGNORE_DATABASES.has(databaseType.toUpperCase());

export const resolveImportPolicies = (restored?: Partial<ImportPolicies> | null): ImportPolicies => ({
  duplicatePolicy: restored?.duplicatePolicy ?? DEFAULT_IMPORT_POLICIES.duplicatePolicy,
  failurePolicy: restored?.failurePolicy ?? DEFAULT_IMPORT_POLICIES.failurePolicy,
});

export const resolveImportPoliciesForTarget = (
  restored: Partial<ImportPolicies> | null | undefined,
  databaseType?: string | null,
): ImportPolicies => {
  const resolved = resolveImportPolicies(restored);
  return resolved.duplicatePolicy === 'IGNORE' && !supportsDuplicateIgnore(databaseType)
    ? { ...resolved, duplicatePolicy: 'INSERT' }
    : resolved;
};
