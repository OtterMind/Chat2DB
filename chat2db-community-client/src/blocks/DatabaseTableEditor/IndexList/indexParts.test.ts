import assert from 'node:assert/strict';
import { EditColumnOperationType } from '@/constants/editTable';
import type { IIndexIncludeColumnItem, IIndexItem } from '@/typings';
import {
  getIndexPartError,
  getIndexParts,
  isArrayExpression,
  isUnnamedExpressionIndex,
  selectIndexColumn,
  supportsExpressions,
  updateIndex,
} from './indexParts';

const scalar = 'LOWER(email)';
const array = "CAST(data->'$.tags' AS UNSIGNED ARRAY)";
const part = (values: Partial<IIndexIncludeColumnItem>) => values as IIndexIncludeColumnItem;

for (const type of ['Normal', 'Unique']) assert.equal(supportsExpressions(type), true);
for (const type of ['Primary', 'Fulltext', 'Spatial', null]) assert.equal(supportsExpressions(type), false);
assert.equal(isArrayExpression(" cast (json_extract(doc, '$.x') AS CHAR(10) aRRaY\n) "), true);
assert.equal(isArrayExpression("CAST('ARRAY' AS CHAR)"), false);
assert.equal(isArrayExpression("JSON_EXTRACT(doc, '$.ARRAY')"), false);

const drafts = [
  part({ key: 'a', columnName: 'name', subPart: 10 }),
  part({ key: 'b', expression: '  ' + scalar + '  ', columnName: 'stale', subPart: 4, ascOrDesc: 'DESC' }),
  part({ key: 'c', expression: array, columnName: null, ascOrDesc: 'ASC' }),
  part({ key: 'd', columnName: 'age', ascOrDesc: 'ASC' }),
];
assert.deepEqual(getIndexParts(drafts), [
  { columnName: 'name', subPart: 10 },
  { expression: scalar, columnName: null, subPart: null, ascOrDesc: 'DESC' },
  { expression: array, columnName: null, ascOrDesc: null },
  { columnName: 'age', ascOrDesc: 'ASC' },
]);
assert.equal(drafts[1].columnName, 'stale');
assert.equal(getIndexPartError(drafts, true, true), undefined);
assert.equal(getIndexPartError(drafts, true, false), 'editTable.error.multiValuedIndexVersion');
assert.equal(getIndexPartError([...drafts, drafts[2]], true, true), 'editTable.error.multipleArrayExpressions');
assert.equal(getIndexPartError([part({ expression: '  ' })], true, true), 'editTable.error.indexExpressionRequired');
assert.equal(getIndexPartError([], true, true), 'editTable.error.indexColumnRequired');
const blank = part({ columnName: null, expression: null });
assert.equal(getIndexPartError([...drafts, blank], true, true), 'editTable.error.indexColumnRequired');
assert.equal(getIndexPartError([blank], false), undefined);
assert.deepEqual(getIndexParts([blank, part({ columnName: 'x', collation: 'NOCASE' })]), [
  { columnName: 'x', collation: 'NOCASE' },
]);

const index: IIndexItem = { name: 'idx', type: 'Normal', columnList: getIndexParts(drafts), editStatus: null };
assert.equal(isUnnamedExpressionIndex(index), false);
assert.equal(isUnnamedExpressionIndex({ ...index, name: '  ' }), true);
assert.equal(isUnnamedExpressionIndex({ ...index, name: null, columnList: [] }), false);
const prefix = index.columnList[0];
assert.equal({ ...prefix, ...selectIndexColumn(prefix, 'name') }.subPart, 10);
assert.equal({ ...prefix, ...selectIndexColumn(prefix, 'age') }.subPart, null);
const parts = { columnList: getIndexParts(index.columnList) };
for (const edit of [{ name: 'renamed' }, { visible: false }, { method: 'BTREE' }, { type: 'Unique' }, { comment: 'x' }]) {
  const updated = updateIndex(index, edit, index);
  assert.equal(updateIndex(updated, parts, index).editStatus, EditColumnOperationType.Modify);
}
const changed = updateIndex(index, { columnList: parts.columnList.slice(1) }, index);
assert.equal(changed.editStatus, EditColumnOperationType.Modify);
assert.equal(updateIndex(changed, parts, index).editStatus, null);
const added = { ...index, editStatus: EditColumnOperationType.Add };
assert.equal(updateIndex(added, parts).editStatus, EditColumnOperationType.Add);
assert.deepEqual(getIndexParts([part({ expression: scalar })]), [{ expression: scalar }]);
assert.equal(index.editStatus, null);

console.log('indexParts tests passed');
