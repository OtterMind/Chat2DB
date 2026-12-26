import type { SqlExecutionTargetSnapshot } from './sqlExecutionTargetSnapshot';

export type SqlParserRequestScope = symbol;
export type SqlParserRequestStatus = 'committed' | 'stale' | 'too-large' | 'failed';

export const isCommittedSqlParserRequest = (status: SqlParserRequestStatus) => status === 'committed';

export async function runAfterCommittedSqlParser(
  parse: () => Promise<SqlParserRequestStatus>,
  execute: () => void | Promise<void>,
  onUnavailable?: () => void,
): Promise<boolean> {
  const status = await parse();
  if (!isCommittedSqlParserRequest(status)) {
    if (status !== 'stale') onUnavailable?.();
    return false;
  }
  await execute();
  return true;
}

export async function runAfterCommittedSqlParserWithSnapshot(
  capture: () => SqlExecutionTargetSnapshot,
  parse: () => Promise<SqlParserRequestStatus>,
  execute: (snapshot: SqlExecutionTargetSnapshot) => void | Promise<void>,
  onUnavailable?: () => void,
): Promise<boolean> {
  const snapshot = capture();
  const status = await parse();
  // An explicit selection is self-contained. Cursor execution still needs fresh statements.
  if (status === 'stale') return false;
  if (status !== 'committed' && !snapshot.selectedSql.trim()) {
    onUnavailable?.();
    return false;
  }
  await execute(snapshot);
  return true;
}

export interface SqlParserRequestContext {
  scope: SqlParserRequestScope;
  databaseKey: string;
  sql: string;
  model: unknown;
  modelVersion: number | null;
}

export class SqlParserRequestCoordinator {
  private generation = 0;

  private active = true;

  createScope(): SqlParserRequestScope {
    return Symbol('sql-parser-request-scope');
  }

  activate() {
    this.generation += 1;
    this.active = true;
  }

  invalidate() {
    this.generation += 1;
  }

  dispose() {
    this.generation += 1;
    this.active = false;
  }

  async run<T>(
    context: SqlParserRequestContext,
    readCurrentContext: () => SqlParserRequestContext,
    request: () => Promise<T>,
    commit: (result: T) => void,
  ): Promise<SqlParserRequestStatus> {
    if (!this.active || !isSameSqlParserRequestContext(context, readCurrentContext())) {
      return 'stale';
    }
    const generation = this.generation + 1;
    this.generation = generation;
    if (context.sql.length >= 50_000) {
      return 'too-large';
    }
    let result: T;
    try {
      result = await request();
    } catch {
      return this.isCurrent(generation, context, readCurrentContext()) ? 'failed' : 'stale';
    }
    if (!this.isCurrent(generation, context, readCurrentContext())) {
      return 'stale';
    }
    commit(result);
    return 'committed';
  }

  private isCurrent(generation: number, context: SqlParserRequestContext, currentContext: SqlParserRequestContext) {
    return this.active && this.generation === generation && isSameSqlParserRequestContext(context, currentContext);
  }
}

function isSameSqlParserRequestContext(left: SqlParserRequestContext, right: SqlParserRequestContext) {
  return (
    left.scope === right.scope &&
    left.databaseKey === right.databaseKey &&
    left.sql === right.sql &&
    left.model === right.model &&
    left.modelVersion === right.modelVersion
  );
}
