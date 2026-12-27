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
const wrappedArray = part({ expression: `( ( ${array} ) )`, ascOrDesc: 'DESC' });
assert.equal(getIndexPartError([wrappedArray], true, false), 'editTable.error.multiValuedIndexVersion');
assert.equal(
  getIndexPartError([wrappedArray, part({ expression: array })], true, true),
  'editTable.error.multipleArrayExpressions',
);
assert.equal(getIndexParts([wrappedArray])[0].ascOrDesc, null);
assert.equal(isArrayExpression(`(${array}`), false);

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

// MySQL 8.0.46 expands JSON operators on readback. Opening the editor must preserve these key parts verbatim.
const readBack = (field: string, order: string): IIndexItem => ({
  ...index,
  name: 'idx_mix',
  columnList: [
    part({ columnName: 'code', expression: null, ascOrDesc: 'DESC' }),
    part({
      columnName: null,
      expression: `cast(json_unquote(json_extract(\`data\`,_utf8mb4'$.${field}')) as unsigned)`,
      ascOrDesc: order,
      subPart: 0,
    }),
    part({
      columnName: null,
      expression: "cast(json_extract(`data`,_utf8mb4'$.ids') as unsigned array)",
      ascOrDesc: null,
      subPart: 0,
    }),
  ],
});
const stored = readBack('score', 'ASC');
const [code, score, ids] = stored.columnList;
const rank = { ...score, expression: "CAST(data->>'$.rank' AS UNSIGNED)", ascOrDesc: 'DESC' };
const edited = updateIndex(stored, { columnList: getIndexParts([code, rank, ids]) }, stored);
assert.equal(edited.editStatus, EditColumnOperationType.Modify);
assert.deepEqual(edited.columnList, [code, rank, ids]);
assert.deepEqual(stored, readBack('score', 'ASC'));
for (const saved of [stored, readBack('rank', 'DESC')]) {
  const reopened = saved.columnList.map((item, i) => ({ ...item, key: String(i) }));
  assert.deepEqual(updateIndex(saved, { columnList: getIndexParts(reopened) }, saved), saved);
}

console.log('indexParts tests passed');
