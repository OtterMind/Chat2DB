import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import ts from 'typescript';
import type { SqlStatement } from '@/typings/sqlParser';
import {
  SqlParserRequestCoordinator,
  runAfterCommittedSqlParser,
  runAfterCommittedSqlParserWithSnapshot,
  type SqlParserRequestContext,
  type SqlParserRequestScope,
} from './sqlParserRequestCoordinator';
import {
  createSqlExecutionTargetSnapshot,
  resolveSqlExecutionTarget,
} from './sqlExecutionTargetSnapshot';

interface Deferred<T> {
  promise: Promise<T>;
  resolve: (value: T) => void;
}

function deferred<T>(): Deferred<T> {
  let resolvePromise: ((value: T) => void) | undefined;
  const promise = new Promise<T>((resolve) => {
    resolvePromise = resolve;
  });
  return { promise, resolve: (value) => resolvePromise?.(value) };
}

function context(
  scope: SqlParserRequestScope,
  overrides: Partial<Omit<SqlParserRequestContext, 'scope'>> = {},
): SqlParserRequestContext {
  return {
    scope,
    databaseKey: 'db-a',
    sql: 'select 1',
    model: modelA,
    modelVersion: 1,
    ...overrides,
  };
}

const modelA = { id: 'model-a' };
const modelB = { id: 'model-b' };

async function testLatestRequestOwnsAllParserSideEffects() {
  const coordinator = new SqlParserRequestCoordinator();
  const scope = coordinator.createScope();
  const first = deferred<string>();
  const latest = deferred<string>();
  let currentContext = context(scope, { sql: 'select 1', modelVersion: 1 });
  const sideEffects = {
    statements: [] as string[],
    markers: [] as string[],
    completion: [] as string[],
    decorations: [] as string[],
    hints: [] as string[],
  };
  const commit = (value: string) => {
    sideEffects.statements.push(value);
    sideEffects.markers.push(value);
    sideEffects.completion.push(value);
    sideEffects.decorations.push(value);
    sideEffects.hints.push(value);
  };

  const firstStatus = coordinator.run(
    currentContext,
    () => currentContext,
    () => first.promise,
    commit,
  );
  currentContext = context(scope, { sql: 'select 2', modelVersion: 2 });
  const latestStatus = coordinator.run(
    currentContext,
    () => currentContext,
    () => latest.promise,
    commit,
  );
  latest.resolve('S2');
  assert.equal(await latestStatus, 'committed');
  first.resolve('S1');
  assert.equal(await firstStatus, 'stale');
  Object.values(sideEffects).forEach((values) => assert.deepEqual(values, ['S2']));
}

async function testEmptySqlInvalidatesPendingRequest() {
  const coordinator = new SqlParserRequestCoordinator();
  const scope = coordinator.createScope();
  const request = deferred<string>();
  const requestContext = context(scope);
  const commits: string[] = [];
  const status = coordinator.run(
    requestContext,
    () => requestContext,
    () => request.promise,
    (value) => {
      commits.push(value);
    },
  );
  coordinator.invalidate();
  request.resolve('stale');
  assert.equal(await status, 'stale');
  assert.deepEqual(commits, []);
}

async function testUnmountInvalidatesInflightAndLateStarts() {
  const coordinator = new SqlParserRequestCoordinator();
  const scope = coordinator.createScope();
  const request = deferred<string>();
  const requestContext = context(scope);
  const commits: string[] = [];
  const status = coordinator.run(
    requestContext,
    () => requestContext,
    () => request.promise,
    (value) => {
      commits.push(value);
    },
  );
  coordinator.dispose();
  request.resolve('stale');
  assert.equal(await status, 'stale');
  let lateStarts = 0;
  assert.equal(
    await coordinator.run(
      requestContext,
      () => requestContext,
      async () => {
        lateStarts += 1;
        return 'late';
      },
      (value) => commits.push(value),
    ),
    'stale',
  );
  assert.equal(lateStarts, 0);
  assert.deepEqual(commits, []);
}

async function testDatabaseAndModelChangesInvalidatePendingRequest() {
  const coordinator = new SqlParserRequestCoordinator();
  const firstScope = coordinator.createScope();
  const databaseRequest = deferred<string>();
  let currentContext = context(firstScope);
  const databaseStatus = coordinator.run(
    currentContext,
    () => currentContext,
    () => databaseRequest.promise,
    () => {
      assert.fail('database-stale request committed');
    },
  );
  currentContext = context(coordinator.createScope(), { databaseKey: 'db-b' });
  databaseRequest.resolve('db-a');
  assert.equal(await databaseStatus, 'stale');

  const modelRequest = deferred<string>();
  currentContext = context(firstScope, { model: modelA, modelVersion: 1 });
  const modelStatus = coordinator.run(
    currentContext,
    () => currentContext,
    () => modelRequest.promise,
    () => {
      assert.fail('model-stale request committed');
    },
  );
  currentContext = context(firstScope, { model: modelB, modelVersion: 1 });
  modelRequest.resolve('model-a');
  assert.equal(await modelStatus, 'stale');
}

async function testAbaContextUsesUniqueScope() {
  const coordinator = new SqlParserRequestCoordinator();
  const firstScope = coordinator.createScope();
  const request = deferred<string>();
  let currentContext = context(firstScope, { databaseKey: 'db-a' });
  const status = coordinator.run(
    currentContext,
    () => currentContext,
    () => request.promise,
    () => {
      assert.fail('ABA-stale request committed');
    },
  );
  currentContext = context(coordinator.createScope(), { databaseKey: 'db-b' });
  const secondAScope = coordinator.createScope();
  assert.notEqual(firstScope, secondAScope);
  currentContext = context(secondAScope, { databaseKey: 'db-a' });
  request.resolve('first-a');
  assert.equal(await status, 'stale');
}

async function testStaleQuickParseCannotExecuteSharedStatement() {
  const coordinator = new SqlParserRequestCoordinator();
  const scope = coordinator.createScope();
  const request = deferred<string>();
  let currentContext = context(scope, { sql: 'select new', modelVersion: 2 });
  let sharedStatement = 'select old';
  const statusPromise = coordinator.run(currentContext, () => currentContext, () => request.promise, (statement) => {
    sharedStatement = statement;
  });
  currentContext = context(scope, { sql: 'select newer', modelVersion: 3 });
  request.resolve('select new');
  const executions: string[] = [];
  const executed = await runAfterCommittedSqlParser(
    () => statusPromise,
    () => {
      executions.push(sharedStatement);
    },
  );
  assert.equal(executed, false);
  assert.deepEqual(executions, [], 'quick execution must not read shared parser refs after a stale result');
}

async function testToolbarCannotExecuteStatementAfterEditorInvalidation() {
  const coordinator = new SqlParserRequestCoordinator();
  const scope = coordinator.createScope();
  const request = deferred<string>();
  let currentContext = context(scope, { sql: 'select old', modelVersion: 1 });
  let sharedStatement = 'select previously parsed';
  const parseStatus = coordinator.run(currentContext, () => currentContext, () => request.promise, (statement) => {
    sharedStatement = statement;
  });

  currentContext = context(scope, { sql: 'select edited', modelVersion: 2 });
  coordinator.invalidate();
  sharedStatement = '';
  request.resolve('select old');
  const executions: string[] = [];
  const executed = await runAfterCommittedSqlParser(
    () => parseStatus,
    () => {
      executions.push(sharedStatement);
    },
  );

  assert.equal(executed, false);
  assert.deepEqual(executions, [], 'the toolbar must not execute a statement parsed before the latest edit');
}

async function testDeferredExecutionUsesTriggerTimeSelectionAndCursor() {
  const request = deferred<void>();
  const liveCursor = { lineNumber: 1, column: 1 };
  const cursorExecutions: Array<{ sql: string; single: boolean }> = [];
  const pendingCursorExecution = runAfterCommittedSqlParserWithSnapshot(
    () => createSqlExecutionTargetSnapshot('', liveCursor),
    async () => {
      await request.promise;
      return 'committed';
    },
    (cursorSnapshot) => {
      cursorExecutions.push(
        resolveSqlExecutionTarget(cursorSnapshot, (position) =>
          position.lineNumber === 1 ? 'select safe' : 'delete from important_table',
        ),
      );
    },
  );

  liveCursor.lineNumber = 3;
  liveCursor.column = 8;
  assert.deepEqual(cursorExecutions, [], 'execution must wait for the parser to commit');
  request.resolve();
  assert.equal(await pendingCursorExecution, true);
  assert.deepEqual(cursorExecutions, [{ sql: 'select safe', single: true }]);

  const selectionRequest = deferred<void>();
  let liveSelection = 'select selected';
  const selectionExecutions: Array<{ sql: string; single: boolean }> = [];
  const pendingSelectionExecution = runAfterCommittedSqlParserWithSnapshot(
    () => createSqlExecutionTargetSnapshot(liveSelection, liveCursor),
    async () => {
      await selectionRequest.promise;
      return 'committed';
    },
    (selectionSnapshot) => {
      selectionExecutions.push(resolveSqlExecutionTarget(selectionSnapshot, () => 'delete from important_table'));
    },
  );

  liveSelection = 'delete from important_table';
  assert.deepEqual(selectionExecutions, [], 'selection execution must wait for the parser to commit');
  selectionRequest.resolve();
  assert.equal(await pendingSelectionExecution, true);
  assert.deepEqual(selectionExecutions, [{ sql: 'select selected', single: false }]);

  let staleExecutions = 0;
  assert.equal(
    await runAfterCommittedSqlParserWithSnapshot(
      () => createSqlExecutionTargetSnapshot('', null),
      async () => 'stale',
      () => {
        staleExecutions += 1;
      },
    ),
    false,
  );
  assert.equal(staleExecutions, 0);
  assert.deepEqual(resolveSqlExecutionTarget(createSqlExecutionTargetSnapshot('', null), () => 'unexpected'), {
    sql: '',
    single: true,
  });
}

async function testQuickParserFailureOnlyAllowsCurrentExplicitSelection() {
  const coordinator = new SqlParserRequestCoordinator();
  const original = context(coordinator.createScope());
  let current = original;
  const executions: string[] = [];
  const attempt = (selectedSql: string) =>
    runAfterCommittedSqlParserWithSnapshot(
      () => createSqlExecutionTargetSnapshot(selectedSql, { lineNumber: 1, column: 1 }),
      () =>
        coordinator.run(
          original,
          () => current,
          async () => {
            throw new Error('quick parser unavailable');
          },
          () => assert.fail('a failed parser must never commit'),
        ),
      (snapshot) => {
        executions.push(resolveSqlExecutionTarget(snapshot, () => assert.fail('no stale cursor SQL')).sql);
      },
    );

  assert.equal(await attempt('select 1'), true);
  assert.equal(await attempt(''), false);
  const obsolete = attempt('select 1');
  current = { ...original, modelVersion: 2 };
  assert.equal(await obsolete, false);
  assert.deepEqual(executions, ['select 1']);
}

async function testExplicitSelectionWhenDocumentExceedsParserLimit() {
  const coordinator = new SqlParserRequestCoordinator();
  const scope = coordinator.createScope();
  const selection = 'select 1';
  const parseSizes: number[] = [];
  const executions: string[] = [];
  const run = (size: number, selectedSql: string, currentDatabase = 'db-a') => {
    const request = context(scope, { sql: selection.padEnd(size) });
    return runAfterCommittedSqlParserWithSnapshot(
      () => createSqlExecutionTargetSnapshot(selectedSql, { lineNumber: 1, column: 1 }),
      () =>
        coordinator.run(
          request,
          () => ({ ...request, databaseKey: currentDatabase }),
          async () => {
            parseSizes.push(size);
          },
          () => undefined,
        ),
      (snapshot) => {
        executions.push(resolveSqlExecutionTarget(snapshot, () => assert.fail('no stale cursor SQL')).sql);
      },
    );
  };

  assert.equal(await run(49_999, selection), true);
  const previous = deferred<void>();
  const oldRequest = coordinator.run(
    context(scope),
    () => context(scope),
    () => previous.promise,
    () => assert.fail('skipping large SQL must invalidate previous requests'),
  );
  assert.equal(await run(50_000, selection), true);
  previous.resolve();
  assert.equal(await oldRequest, 'stale');
  assert.equal(await run(50_001, selection), true);
  assert.equal(await run(50_000, ''), false);
  assert.equal(await run(50_000, '   '), false);
  assert.equal(await run(50_000, selection, 'db-b'), false);
  assert.equal(
    await runAfterCommittedSqlParser(
      async () => 'too-large',
      () => assert.fail('gutter execution must never fall back to stale parser state'),
    ),
    false,
  );
  coordinator.dispose();
  assert.equal(await run(50_000, selection), false);
  assert.deepEqual(parseSizes, [49_999]);
  assert.deepEqual(executions, [selection, selection, selection]);
}

async function testSameLineExecutionTargets() {
  // Load the production helpers without importing the browser-only SQL service or OS detection.
  const helpers = {} as typeof import('../helper/utils');
  const source = readFileSync('src/components/SQLEditor/helper/utils.ts', 'utf8');
  const { outputText } = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2020 },
  });
  new Function('exports', 'require', outputText)(helpers, () => ({ osNow: () => ({ isMac: false }) }));
  const { findNearestSQL, findSqlStatement } = helpers;
  const first = { sql: 'SELECT 1;', sqlStartRowNum: 1, sqlStartColNum: 1, sqlEndRowNum: 1, sqlEndColNum: 10 };
  const second = { ...first, sql: 'SELECT 2;', sqlStartColNum: 11, sqlEndColNum: 20 };
  const statements = [first, second] as SqlStatement[];
  const cursor = { lineNumber: 1, column: 15 };
  assert.equal(findSqlStatement(cursor, statements), second);
  assert.equal(findNearestSQL(cursor, statements), second);
  assert.equal(findNearestSQL({ lineNumber: 2, column: 1 }, statements), null);
  assert.equal(findNearestSQL({ lineNumber: 1, column: 21 }, statements), second);

  // With no whitespace after the delimiter, a token's end column is the next token's start.
  const adjacent = [first, { ...second, sqlStartColNum: 10, sqlEndColNum: 19 }] as SqlStatement[];
  assert.equal(findSqlStatement({ lineNumber: 1, column: 10 }, adjacent), adjacent[1]);
  assert.equal(findSqlStatement({ lineNumber: 1, column: 10 }, statements), first);
  const multiline = [
    { ...first, sqlEndRowNum: 2 },
    { ...second, sqlStartRowNum: 2, sqlEndRowNum: 2 },
  ] as SqlStatement[];
  assert.equal(findNearestSQL({ lineNumber: 2, column: 15 }, multiline), multiline[1]);
  const gap = [
    { ...first, sqlEndRowNum: 2, sqlEndColNum: 4 },
    { ...second, sqlStartRowNum: 2, sqlStartColNum: 12, sqlEndRowNum: 3, sqlEndColNum: 6 },
  ] as SqlStatement[];
  assert.equal(findNearestSQL({ lineNumber: 2, column: 7 }, gap), gap[0]);

  // MySQL counts code points before each token but uses UTF-16 for the final token's length.
  const sql = "SELECT '😀';SELECT 2;";
  const mysql = [
    { ...first, sql: "SELECT '😀'", sqlEndColNum: 12 },
    { ...second, sql: 'SELECT 2', sqlStartColNum: 12, sqlEndColNum: 20 },
  ] as SqlStatement[];
  const aligned = helpers.alignSqlStatementColumns(sql, mysql);
  assert.equal(findSqlStatement({ lineNumber: 1, column: 12 }, aligned)?.sql, mysql[0].sql);
  assert.equal(findNearestSQL({ lineNumber: 1, column: 13 }, aligned)?.sql, mysql[1].sql);
  assert.equal(aligned[1].sqlEndColNum, 21);
  assert.deepEqual(helpers.alignSqlStatementColumns(sql, aligned), aligned, 'UTF-16 columns stay unchanged');
  const multilineSql = "SELECT\n'😀😀';SELECT 2;";
  const twoRows = helpers.alignSqlStatementColumns(multilineSql, [
    { ...mysql[0], sql: "SELECT\n'😀😀'", sqlEndRowNum: 2, sqlEndColNum: 7 },
    { ...mysql[1], sqlStartRowNum: 2, sqlEndRowNum: 2, sqlStartColNum: 6, sqlEndColNum: 14 },
  ]);
  assert.equal(findNearestSQL({ lineNumber: 2, column: 7 }, twoRows), twoRows[0]);
  assert.equal(twoRows[1].sqlStartColNum, 8);
  const annotated = helpers.alignSqlStatementColumns('-- note\r\n' + sql, [
    { ...mysql[1], sql: '-- note\nSELECT 2', comment: 'note', sqlStartRowNum: 2, sqlEndRowNum: 2 },
  ]);
  assert.equal(annotated[0].sqlStartColNum, 13);
  assert.equal(annotated[0].sql, '-- note\nSELECT 2');
  const transformed = { ...mysql[1], sql: 'SELECT something_else' };
  assert.equal(helpers.alignSqlStatementColumns(sql, [transformed])[0], transformed);

  // The raw column of SELECT 1 also matches a prefix of the previous SELECT 11.
  const prefixSql = "SELECT '😀😀😀😀😀😀😀😀😀😀';SELECT 11;SELECT 1;SELECT 3;";
  const prefixStatements = [
    { ...first, sql: "SELECT '😀😀😀😀😀😀😀😀😀😀'", sqlEndColNum: 30 },
    { ...second, sql: 'SELECT 11', sqlStartColNum: 21, sqlEndColNum: 30 },
    { ...second, sql: 'SELECT 1', sqlStartColNum: 31, sqlEndColNum: 39 },
    { ...second, sql: 'SELECT 3', sqlStartColNum: 40, sqlEndColNum: 48 },
  ] as SqlStatement[];
  const adjusted = helpers.alignSqlStatementColumns(prefixSql, prefixStatements);
  const third = { lineNumber: 1, column: 41 };
  assert.equal(findNearestSQL(third, adjusted)?.sql, 'SELECT 1');
  assert.equal(findSqlStatement(third, adjusted)?.sql, 'SELECT 1');
  assert.deepEqual(adjusted.map((item) => item.sqlStartColNum), [1, 31, 41, 50]);
  assert.deepEqual(helpers.alignSqlStatementColumns(prefixSql, adjusted), adjusted);

  // A comment can match the raw column exactly; the next statement disambiguates the parser's units.
  const commentSql = "SELECT '😀😀😀😀😀😀😀😀😀😀';/*SELECT 1*/SELECT 1;SELECT 2;";
  const withComment = [
    prefixStatements[0],
    { ...second, sql: 'SELECT 1', sqlStartColNum: 33, sqlEndColNum: 41 },
    { ...second, sql: 'SELECT 2', sqlStartColNum: 42, sqlEndColNum: 50 },
  ] as SqlStatement[];
  const projected = helpers.alignSqlStatementColumns(commentSql, withComment);
  const lastDigit = { lineNumber: 1, column: 50 };
  assert.equal(findNearestSQL(lastDigit, projected)?.sql, 'SELECT 1');
  assert.equal(findSqlStatement(lastDigit, projected)?.sql, 'SELECT 1');
  assert.deepEqual(projected.map((item) => item.sqlStartColNum), [1, 43, 52]);
  assert.deepEqual(helpers.alignSqlStatementColumns(commentSql, projected), projected);
  const ambiguous = helpers.alignSqlStatementColumns(commentSql.slice(0, 51), withComment.slice(0, 2));
  assert.equal(findNearestSQL(lastDigit, ambiguous), null, 'never guess when both coordinate systems match');

  const selected = createSqlExecutionTargetSnapshot('SELECT 2', cursor);
  const executions: string[] = [];
  await runAfterCommittedSqlParser(
    async () => {
      cursor.column = 1;
      return 'committed';
    },
    () => {
      executions.push(resolveSqlExecutionTarget(selected, (pos) => findSqlStatement(pos, statements)?.sql ?? '').sql);
    },
  );
  assert.deepEqual(executions, ['SELECT 2']);
}

function testProductionExecutionPathsUseCommittedParserState() {
  const editorSource = readFileSync('src/components/SQLEditor/editor/SQLEditor/index.tsx', 'utf8');
  const operationSource = readFileSync(
    'src/components/SQLEditor/editor/SQLEditorWithOperation/index.tsx',
    'utf8',
  );
  const completionSource = readFileSync(
    'src/components/SQLEditor/core/completionProviderManager.ts',
    'utf8',
  );
  const parserChangeSource = completionSource.slice(
    completionSource.indexOf('public onParserChange'),
    completionSource.indexOf('public bindModelDBInfo'),
  );
  const toolbarExecutionSource = operationSource.slice(
    operationSource.indexOf('const handleExecuteSingleSQL'),
    operationSource.indexOf('const handleShortCutExecuteSQL'),
  );
  const gutterExecutionSource = editorSource.slice(
    editorSource.indexOf('const handleClickExecuteButton'),
    editorSource.indexOf('const handleHover ='),
  );
  assert.match(
    gutterExecutionSource,
    /createSqlExecutionTargetSnapshot\([\s\S]*?getSelectedContent\(\)[\s\S]*?getPosition\(\)[\s\S]*?await runAfterCommittedSqlParser\([\s\S]*?resolveSqlExecutionTarget\([\s\S]*?findSqlStatement\(/,
    'the gutter must prefer the trigger-time selection and otherwise use the decorated statement by row and column',
  );
  const shortcutExecutionSource = operationSource.slice(
    operationSource.indexOf('const handleShortCutExecuteSQL'),
    operationSource.indexOf('/** Save current editor data. */'),
  );

  assert.match(
    editorSource,
    /const handleImmediateContentChange[\s\S]*?invalidateSqlParserRequestWork\(\)[\s\S]*?onContentChange\?\.\(sql\)/,
    'the immediate Monaco content event must invalidate stale parser state',
  );
  assert.match(editorSource, /onContentChange=\{handleImmediateContentChange\}/);
  assert.match(editorSource, /const nextSqlStatementList = alignSqlStatementColumns\(sql, sqlStatementList \|\| \[\]\)/);
  const immediate = editorSource.slice(
    editorSource.indexOf('const handleImmediateContentChange'),
    editorSource.indexOf('const handleValueChange'),
  );
  const delayed = editorSource.slice(
    editorSource.indexOf('const handleValueChange'),
    editorSource.indexOf('const handleCursorChange'),
  );
  assert.match(immediate, /handleSQLParser\(sql\)/, 'schedule before quick parse can cancel pending work');
  assert.doesNotMatch(delayed, /setSqlTemp\(|handleSQLParser\(/, 'Monaco onChange must not restart parsing');
  assert.match(
    operationSource,
    /case SQLOptType\.EXECUTE_SINGLE_SQL:[\s\S]{0,160}handleExecuteSingleSQL\(typeof params === 'string'/,
    'gutter execution must preserve the SQL from its committed quick parse',
  );
  [toolbarExecutionSource, shortcutExecutionSource].forEach((executionSource) => {
    assert.match(
      executionSource,
      /await runAfterCommittedSqlParserWithSnapshot\([\s\S]*?createSqlExecutionTargetSnapshot\([\s\S]*?editor\.getSelectedContent\(\)[\s\S]*?editor\.getInstance\(\)\?\.getPosition\(\)[\s\S]*?editor\.handleQuickSQLParser\(sqlSnapshot, executionBoundInfo\)/,
      'execution must capture selection and cursor state before awaiting its current quick parse',
    );
    assert.match(
      executionSource,
      /resolveSqlExecutionTarget\(targetSnapshot,[\s\S]*?editor\.getCursorCurLineNearestSQL\(position\)/,
      'execution must resolve the committed statement at its trigger-time cursor position',
    );
    assert.doesNotMatch(
      executionSource,
      /getCursorCurLineNearestSQL\(\)/,
      'execution must not read the live cursor after awaiting the parser',
    );
    const postParseSource = executionSource.slice(executionSource.indexOf('editor.handleQuickSQLParser'));
    assert.doesNotMatch(
      postParseSource,
      /getSelectedContent\(\)|getPosition\(\)/,
      'execution must not read live selection or cursor state after starting the parser',
    );
  });
  assert.match(
    toolbarExecutionSource,
    /if \(committedSql !== undefined\) \{[\s\S]*?await execute\(committedSql\);[\s\S]*?return;[\s\S]*?runAfterCommittedSqlParserWithSnapshot/,
    'gutter execution must use its already committed SQL without starting another parser request',
  );
  assert.match(
    toolbarExecutionSource,
    /single: true,[\s\S]*?resolveSqlExecutionTarget\(targetSnapshot,[\s\S]*?execute\(target\.sql\)/,
    'toolbar execution must stay single-statement and use SQL resolved from its trigger-time snapshot',
  );
  assert.match(
    shortcutExecutionSource,
    /resolveSqlExecutionTarget\([\s\S]*?sql: target\.sql,[\s\S]*?single: target\.single/,
    'shortcut execution must use both SQL and selection mode from its trigger-time snapshot',
  );
  assert.match(parserChangeSource, /this\.originColumnList = \[\]/);
  assert.equal(
    parserChangeSource.includes('setTimeout'),
    false,
    'clearing parser completion state must not allow an old delayed column update to write back',
  );
}

void Promise.all([
  testLatestRequestOwnsAllParserSideEffects(),
  testEmptySqlInvalidatesPendingRequest(),
  testUnmountInvalidatesInflightAndLateStarts(),
  testDatabaseAndModelChangesInvalidatePendingRequest(),
  testAbaContextUsesUniqueScope(),
  testStaleQuickParseCannotExecuteSharedStatement(),
  testToolbarCannotExecuteStatementAfterEditorInvalidation(),
  testDeferredExecutionUsesTriggerTimeSelectionAndCursor(),
  testQuickParserFailureOnlyAllowsCurrentExplicitSelection(),
  testExplicitSelectionWhenDocumentExceedsParserLimit(),
  testSameLineExecutionTargets(),
  testProductionExecutionPathsUseCommittedParserState(),
])
  .then(() => console.log('SQL parser request coordinator tests passed'))
  .catch((error) => {
    console.error(error);
    process.exitCode = 1;
  });
