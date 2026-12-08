import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import ts from 'typescript';

const readPropertyCss = (filePath: string, propertyName: string): string => {
  const sourceText = fs.readFileSync(filePath, 'utf8');
  const sourceFile = ts.createSourceFile(filePath, sourceText, ts.ScriptTarget.Latest, true);
  let matched: string | null = null;
  const visit = (node: ts.Node) => {
    if (matched !== null) return;
    if (ts.isPropertyAssignment(node) && ts.isIdentifier(node.name) && node.name.text === propertyName) {
      matched = sourceText.slice(node.getStart(sourceFile), node.getEnd());
      return;
    }
    if (ts.isVariableDeclaration(node) && ts.isIdentifier(node.name) && node.name.text === propertyName) {
      matched = sourceText.slice(node.getStart(sourceFile), node.getEnd());
      return;
    }
    ts.forEachChild(node, visit);
  };
  ts.forEachChild(sourceFile, visit);
  assert.ok(matched, `Expected ${propertyName} in ${filePath}`);
  return matched;
};

const assertAlwaysVisibleWithoutHover = (cssSource: string, label: string) => {
  assert.equal(/display\s*:\s*none\b/i.test(cssSource), false, `${label} must not hide with display: none`);
  assert.equal(/visibility\s*:\s*hidden\b/i.test(cssSource), false, `${label} must not hide with visibility: hidden`);
  assert.equal(/opacity\s*:\s*0(?:\D|$)/i.test(cssSource), false, `${label} must not hide with opacity: 0`);
  assert.equal(/pointer-events\s*:\s*none\b/i.test(cssSource), false, `${label} must stay hit-testable`);
  assert.equal(/:hover\b/i.test(cssSource), false, `${label} must not gate visibility on :hover`);
};

const clientRoot = process.cwd();
const taskCenterStylePath = path.join(clientRoot, 'src/blocks/ImportAndExport/components/TaskCenter/style.ts');
const uploadStylePath = path.join(clientRoot, 'src/components/UploadLocalFile/style.ts');

const taskActionsCss = readPropertyCss(taskCenterStylePath, 'taskActions');
assert.match(taskActionsCss, /display\s*:\s*flex\b/i);
assertAlwaysVisibleWithoutHover(taskActionsCss, 'TaskCenter.taskActions');

const taskCenterSource = fs.readFileSync(taskCenterStylePath, 'utf8');
assert.equal(
  /\.task-item-actions[\s\S]*?(?:display\s*:\s*none|visibility\s*:\s*hidden|opacity\s*:\s*0(?:\D|$))/i.test(
    taskCenterSource,
  ),
  false,
  'TaskCenter .task-item-actions must stay visible without :hover',
);

const deleteIconBoxCss = readPropertyCss(uploadStylePath, 'deleteIconBox');
assertAlwaysVisibleWithoutHover(deleteIconBoxCss, 'UploadLocalFile.deleteIconBox');

const fileItemCss = readPropertyCss(uploadStylePath, 'fileItem');
assert.equal(
  /deleteIconBox[\s\S]*?(?:display\s*:\s*none|visibility\s*:\s*hidden|opacity\s*:\s*0(?:\D|$))/i.test(fileItemCss),
  false,
  'UploadLocalFile.fileItem must not hide deleteIconBox without :hover',
);
