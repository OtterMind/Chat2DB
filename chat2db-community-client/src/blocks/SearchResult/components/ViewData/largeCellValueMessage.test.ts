import zh from '@/i18n/zh-CN/common';
import en from '@/i18n/en-US/common';
import {
  LARGE_CELL_ERROR_CODE,
  LARGE_CELL_ERROR_MESSAGE,
  isLargeCellTokenExpiredError,
} from './largeCellValue';
import { getLargeCellMessageKey } from './largeCellValueErrorMap';

function assertEqual(actual: any, expected: any, message: string) {
  if (actual !== expected) {
    throw new Error(`${message}: expected ${JSON.stringify(expected)}, got ${JSON.stringify(actual)}`);
  }
}

for (const code of Object.values(LARGE_CELL_ERROR_CODE)) {
  const messageKey = getLargeCellMessageKey(code);
  if (!messageKey) {
    throw new Error(`missing message mapping for ${code}`);
  }
  if (!(messageKey in en) || !(messageKey in zh)) {
    throw new Error(`i18n string missing for ${messageKey}`);
  }
}

assertEqual(
  getLargeCellMessageKey('largeCellValue.snapshotExpired : no message.'),
  LARGE_CELL_ERROR_MESSAGE.SNAPSHOT_EXPIRED,
  'raw backend message resolves to a message key',
);
assertEqual(
  getLargeCellMessageKey('  largeCellValue.tokenExpired  '),
  LARGE_CELL_ERROR_MESSAGE.TOKEN_EXPIRED,
  'trimmed key resolves as well',
);

assertEqual(getLargeCellMessageKey(undefined), undefined, 'undefined has no mapping');
assertEqual(getLargeCellMessageKey('common.paramError'), undefined, 'unrelated code has no mapping');
assertEqual(getLargeCellMessageKey('some custom backend text'), undefined, 'free text has no mapping');

const BACKEND_KEYS = [
  'largeCellValue.tokenExpired',
  'largeCellValue.snapshotExpired',
  'largeCellValue.tokenRequired',
  'largeCellValue.fullValueUnsupported',
  'largeCellValue.unsupportedTooLarge',
  'largeCellValue.unsupportedUnstored',
  'largeCellValue.unsupportedNoSnapshot',
  'largeCellValue.readFailed',
  'largeCellValue.downloadFailed',
  'largeCellValue.partialPreviewEditRejected',
  'largeCellValue.unsupportedFormat',
  'largeCellValue.snapshotCellMissing',
  'largeCellValue.snapshotReadFailed',
  'largeCellValue.snapshotWriteFailed',
];
for (const key of BACKEND_KEYS) {
  const messageKey = getLargeCellMessageKey(key);
  if (!messageKey) {
    throw new Error(`backend key without mapping: ${key}`);
  }
}

assertEqual(
  isLargeCellTokenExpiredError({ errorCode: 'largeCellValue.snapshotExpired' }),
  true,
  'snapshotExpired errorCode is treated as expired',
);
assertEqual(
  isLargeCellTokenExpiredError({ errorMessage: 'largeCellValue.snapshotExpired : no message.' }),
  true,
  'snapshotExpired errorMessage is treated as expired',
);
assertEqual(
  isLargeCellTokenExpiredError({ errorCode: 'largeCellValue.snapshotReadFailed' }),
  false,
  'snapshotReadFailed is not treated as expired',
);

console.log('largeCellValueMessage tests passed');
