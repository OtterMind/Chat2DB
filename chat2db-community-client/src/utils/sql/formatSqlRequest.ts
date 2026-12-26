import type { DatabaseTypeCode } from '@/constants';

export interface SqlFormatRequest {
  sql: string;
  dbType?: DatabaseTypeCode;
}

export type SqlFormatRequester = (request: SqlFormatRequest) => Promise<string>;

export async function formatSqlWithRequester(
  requester: SqlFormatRequester,
  sql: string,
  dbType?: DatabaseTypeCode,
): Promise<string | undefined> {
  try {
    const formatted = await requester({ sql, dbType });
    return formatted?.trim() ? formatted : undefined;
  } catch {
    // The request layer reports the error. No replacement should reach the editor.
    return undefined;
  }
}
