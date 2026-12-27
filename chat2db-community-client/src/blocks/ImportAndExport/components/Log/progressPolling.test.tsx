import assert from 'node:assert/strict';
import Module, { createRequire } from 'node:module';
import test from 'node:test';
import { JSDOM } from 'jsdom';
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { ACTIVE_TASK_POLL_INTERVAL, FAILED_TASK_POLL_INTERVAL } from '@/store/importExport/taskCenterUtils';

test('a failed progress refresh is visible until this task recovers', async (t) => {
  const dom = new JSDOM('<div id="root"></div>');
  Object.assign(globalThis, { window: dom.window, document: dom.window.document, IS_REACT_ACT_ENVIRONMENT: true });
  const container = document.getElementById('root')!;
  const root = createRoot(container);
  const load = createRequire(__filename);
  const mockModule = (name: string, value: unknown) => {
    const path = load.resolve(name);
    const previous = load.cache[path];
    const mock = new Module(path);
    mock.loaded = true;
    mock.exports = value;
    load.cache[path] = mock;
    t.after(() => {
      if (previous) load.cache[path] = previous;
      else delete load.cache[path];
    });
  };

  const requests: number[] = [];
  const cursors: Array<number | undefined> = [];
  const running = { status: 'RUNNING', progress: 35, processedRows: 3500 };
  let loadDetails: () => Promise<typeof running | null | undefined> = async () => running;
  mockModule('@/service/importExport', {
    getTaskDetails: async ({ taskId }: { taskId: number }) => {
      requests.push(taskId);
      return loadDetails();
    },
    getTaskEvents: async ({ afterSequence }: { afterSequence?: number }) => {
      cursors.push(afterSequence);
      return afterSequence ? [] : [{ sequence: 7, code: 'SQL_BATCH_STARTED' }];
    },
  });
  const getTaskList = () => {};
  mockModule('@/store/importExport', { useImportExportStore: () => ({ getTaskList }) });
  mockModule('@/i18n', (key: string) => key);
  mockModule('ahooks', { useSize: () => undefined });
  mockModule('antd', { Progress: () => null, Spin: () => null });
  mockModule('./style', { useStyles: () => ({ styles: {} }) });
  mockModule('@/components/ConsoleOutput', { ConsoleOutputEmpty: () => null });
  const Log = (load('./index') as typeof import('./index')).default;
  const timers = new Map<() => void, number>();
  t.mock.method(globalThis, 'setTimeout', (callback: () => void, delay: number) => {
    const handle = () => callback();
    timers.set(handle, delay);
    return handle;
  });
  t.mock.method(globalThis, 'clearTimeout', (callback: () => void) => timers.delete(callback));
  const tick = async (delay: number) => {
    assert.deepEqual([...timers.values()], [delay], 'schedule one poll with the expected delay');
    const [callback] = timers.keys();
    timers.delete(callback);
    await act(async () => { callback(); });
  };
  const render = (taskId: number) => act(async () => { root.render(<Log taskId={taskId} />); });

  try {
    await render(1);
    assert.match(container.textContent!, /workspace\.task\.progress\.rows/);
    loadDetails = async () => { throw new Error('Temporary failure'); };
    await tick(ACTIVE_TASK_POLL_INTERVAL);
    assert.match(container.textContent!, /35%/);
    assert.doesNotMatch(container.textContent!, /workspace\.task\.progress\.rows/);
    assert.equal(container.querySelector('[role="status"]')?.textContent, 'workspace.task.progress.loadFailed');
    await tick(FAILED_TASK_POLL_INTERVAL);
    assert.deepEqual(requests, [1, 1, 1]);
    assert.equal(container.querySelectorAll('[role="status"]').length, 1);
    loadDetails = async () => ({ status: 'SUCCESS', progress: 100, processedRows: 10000 });
    await tick(FAILED_TASK_POLL_INTERVAL);
    assert.match(container.textContent!, /100%/);
    assert.match(container.textContent!, /workspace\.task\.progress\.rows/);
    assert.equal(container.querySelector('[role="status"]'), null);
    assert.deepEqual(cursors, [undefined, 7], 'keep the log cursor while task details are unavailable');
    assert.equal(timers.size, 0, 'stop polling after completion');

    loadDetails = async () => running;
    await render(2);
    let rejectOld!: (error: Error) => void;
    loadDetails = () => new Promise((_, reject) => { rejectOld = reject; });
    await tick(ACTIVE_TASK_POLL_INTERVAL);
    loadDetails = async () => running;
    await render(3);
    await act(async () => rejectOld(new Error('Late failure')));
    assert.equal(container.querySelector('[role="status"]'), null);
    await tick(ACTIVE_TASK_POLL_INTERVAL);
    assert.deepEqual(requests, [1, 1, 1, 1, 2, 2, 3, 3]);

    loadDetails = async () => null;
    await tick(ACTIVE_TASK_POLL_INTERVAL);
    assert.match(container.textContent!, /35%/);
    assert.equal(container.querySelector('[role="status"]')?.textContent, 'workspace.task.progress.loadFailed');
    loadDetails = async () => undefined;
    await render(4);
    assert.doesNotMatch(container.textContent!, /35%/);
    assert.match(container.textContent!, /workspace\.task\.events\.loadFailed/);
    loadDetails = async () => running;
    await tick(FAILED_TASK_POLL_INTERVAL);
    assert.match(container.textContent!, /35%/);
    assert.equal(container.querySelector('[role="status"]'), null);
  } finally {
    act(() => root.unmount());
    dom.window.close();
  }
  assert.equal(timers.size, 0, 'unmount cancels polling');
});
