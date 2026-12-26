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

// Some parsers count Unicode code points before a token, while Monaco counts UTF-16 code units.
// Check the actual source before converting: other parsers already return Monaco columns.
export function alignSqlStatementColumns(sql: string, statements: SqlStatement[]) {
  if (!/[\uD800-\uDBFF]/.test(sql)) return statements;
  const source = sql.replace(/\r\n/g, '\n');
  const lines = source.split('\n');
  const lineStarts = [0];
  const columns = new Map<number, number[]>();
  lines.forEach((line, row) => {
    lineStarts.push(lineStarts[row] + line.length + 1);
    if (!/[\uD800-\uDBFF]/.test(line)) return;
    const offsets = [0];
    for (const char of line) offsets.push(offsets[offsets.length - 1] + char.length);
    columns.set(row, offsets);
  });

  // One parser response uses one coordinate system. A comment can contain the very same SQL,
  // so don't choose between two matching positions until all statements have been checked.
  let utf16 = true;
  let codePoints = true;
  let ambiguous = false;
  const matches = statements.map((statement) => {
    const row = statement.sqlStartRowNum - 1;
    const endRow = statement.sqlEndRowNum - 1;
    if (!columns.has(row) && !columns.has(endRow)) return;
    const start = statement.sqlStartColNum - 1;
    if (!statement.sql || !lines[row] || start < 0 || start >= lines[row].length) return;
    const comment = statement.comment ? '-- ' + statement.comment + '\n' : '';
    const text = (comment && statement.sql.startsWith(comment) ? statement.sql.slice(comment.length) : statement.sql)
      .replace(/\r\n/g, '\n');
    const converted = columns.has(row) ? columns.get(row)?.[start] : start;
    const rawMatch = source.startsWith(text, lineStarts[row] + start);
    const convertedMatch = converted !== undefined && source.startsWith(text, lineStarts[row] + converted);
    if (!rawMatch && !convertedMatch) return;
    utf16 &&= rawMatch;
    codePoints &&= convertedMatch;
    if (rawMatch && convertedMatch && start !== converted) ambiguous = true;
    return { row, endRow, start, converted, length: text.length };
  });
  if ((!utf16 && !codePoints) || (utf16 && codePoints && ambiguous)) return [];

  return statements.map((statement, index) => {
    const match = matches[index];
    if (!match) return statement;
    const { row, endRow, start, converted, length } = match;
    const offset = utf16 ? start : converted!;
    // The final token's length may already be in UTF-16, so derive the end from the match.
    const end = lineStarts[row] + offset + length - lineStarts[endRow];
    if (end < 0 || end > lines[endRow]?.length || !Number.isFinite(end)) return statement;
    if (offset === start && end + 1 === statement.sqlEndColNum) return statement;
    return { ...statement, sqlStartColNum: offset + 1, sqlEndColNum: end + 1 };
  });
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
