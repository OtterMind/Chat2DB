import lodash from 'lodash';
import { EditColumnOperationType } from '@/constants/editTable';
import type { IIndexIncludeColumnItem, IIndexItem } from '@/typings';

export function supportsExpressions(type: unknown) {
  return type === 'Normal' || type === 'Unique';
}

export function isUnnamedExpressionIndex(index: IIndexItem) {
  return !index.name?.trim() && index.columnList?.some((part) => part.expression != null);
}

export function selectIndexColumn(part: IIndexIncludeColumnItem, columnName: string) {
  // A prefix length belongs to the original column and may be invalid for its replacement.
  return part.columnName !== columnName && part.subPart ? { columnName, subPart: null } : { columnName };
}

export function isArrayExpression(expression?: string | null) {
  // A key part copied from SHOW CREATE TABLE may include enclosing parentheses.
  const match = /^([(\s]*)cast\s*\([\s\S]*\barray\s*\)([)\s]*)$/i.exec(expression ?? '');
  return !!match && match[1].replace(/\s/g, '').length === match[2].replace(/\s/g, '').length;
}

export function getIndexPartError(
  parts: IIndexIncludeColumnItem[],
  allowExpressions: boolean,
  supportMultiValuedIndexes?: boolean,
) {
  if (allowExpressions && (!parts.length || parts.some((part) => part.expression == null && !part.columnName))) {
    return 'editTable.error.indexColumnRequired';
  }
  if (parts.some((part) => part.expression != null && !part.expression.trim())) {
    return 'editTable.error.indexExpressionRequired';
  }
  const arrays = parts.filter((part) => isArrayExpression(part.expression));
  if (arrays.length && !supportMultiValuedIndexes) {
    return 'editTable.error.multiValuedIndexVersion';
  }
  if (arrays.length > 1) {
    return 'editTable.error.multipleArrayExpressions';
  }
}

export function getIndexParts(parts: IIndexIncludeColumnItem[]) {
  return parts
    .filter((part) => part.columnName || part.expression != null)
    .map((part) => {
      const result = lodash.omit(part, 'key');
      if (result.expression != null) {
        result.expression = result.expression.trim();
        if (result.columnName != null) result.columnName = null;
        if (result.subPart) result.subPart = null;
        if (isArrayExpression(result.expression) && result.ascOrDesc) result.ascOrDesc = null;
      }
      return result;
    });
}

export function updateIndex(index: IIndexItem, changes: Partial<IIndexItem>, original?: IIndexItem) {
  const updated = { ...index, ...changes };
  if (original) {
    // Confirming the key parts must not clear a pending rename, visibility or comment change.
    updated.editStatus = lodash.isEqual(lodash.omit(updated, 'editStatus'), lodash.omit(original, 'editStatus'))
      ? original.editStatus
      : EditColumnOperationType.Modify;
  }
  return updated;
}
