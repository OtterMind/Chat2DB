import { DatabaseTypeCode } from '@/constants';
import sqlServer from '@/service/sql';
import * as monaco from 'monaco-editor';
import { SqlStatement } from '@/typings/sqlParser';
import { osNow } from '@/utils';
/**
 * Format SQL.
 */

/**
 * Format SQL.
 * @param sql SQL statement.
 * @param dbType Database type.
 * @returns Formatted SQL.
 */
export function formatSql(sql: string, dbType?: DatabaseTypeCode): Promise<string> {
  // const supportedLanguages = new Set(Object.values(DatabaseTypeCode).map((value) => value.toLowerCase()));
  // const language = dbType?.toLowerCase();
  // const sqlLang = language && supportedLanguages.has(language) ? language : 'sql';
  // try {
  //   const formattedSql = format(sql ?? '', { language: sqlLang });
  //   if (formattedSql) {
  //     resolve(formattedSql);
  //     return;
  //   }
  // } catch (error) {
  //   console.error('Frontend SQL formatting error:', error);
  // }
  return new Promise((resolve) => {
    sqlServer
      .sqlFormat({ sql, dbType })
      .then(resolve)
      .catch((error) => {
        console.error('Server-side SQL formatting error:', error);
        resolve(sql);
      });
  });
}

/**
 * Find the parser object at the current cursor position.
 * @param curPosition
 * @param sqlStatementList
 * @returns
 */

export function findSqlStatement(curPosition: monaco.IPosition, sqlStatementList: SqlStatement[]) {
  const { lineNumber, column } = curPosition;
  let atEnd: SqlStatement | undefined;
  for (const statement of sqlStatementList || []) {
    const afterStart =
      lineNumber > statement.sqlStartRowNum ||
      (lineNumber === statement.sqlStartRowNum && column >= statement.sqlStartColNum);
    if (!afterStart) continue;
    if (
      lineNumber < statement.sqlEndRowNum ||
      (lineNumber === statement.sqlEndRowNum && column < statement.sqlEndColNum)
    ) {
      return statement;
    }
    // The parser reports the column after the last token. Prefer a statement starting there.
    if (lineNumber === statement.sqlEndRowNum && column === statement.sqlEndColNum) {
      atEnd = statement;
    }
  }
  return atEnd;
}

export function findNearestSQL(curPosition: monaco.IPosition, sqlStatementList: SqlStatement[]) {
  const current = findSqlStatement(curPosition, sqlStatementList);
  if (current) return current;
  const { lineNumber, column } = curPosition;
  let nearestStatement: SqlStatement | null = null;
  let minDistance = Infinity;

  for (const statement of sqlStatementList || []) {
    // In a gap, only compare boundaries on the same line as the cursor.
    const distance = Math.min(
      lineNumber === statement.sqlStartRowNum ? Math.abs(statement.sqlStartColNum - column) : Infinity,
      lineNumber === statement.sqlEndRowNum ? Math.abs(statement.sqlEndColNum - column) : Infinity,
    );
    if (distance < minDistance) {
      minDistance = distance;
      nearestStatement = statement;
    }
  }

  return nearestStatement;
}

export const keyboardKey = (function () {
  if (osNow().isMac) {
    return {
      command: '⌘',
      Shift: '⇧',
    };
  }
  return {
    command: 'Ctrl',
    Shift: 'Shift',
  };
})();
