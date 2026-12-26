import assert from 'node:assert/strict';
import test from 'node:test';
import { createMentionTableRequests } from './mentionTableRequestCoordinator';

function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (reason: unknown) => void;
  const promise = new Promise<T>((next, fail) => {
    resolve = next;
    reject = fail;
  });
  return { promise, resolve, reject };
}

const result = (name: string) => ({ data: [{ name }] });

test('a newer search supersedes the preload before the debounce fires', async () => {
  const preload = deferred<ReturnType<typeof result>>();
  const commits: string[][] = [];
  const views: string[] = [];
  const requests = createMentionTableRequests(
    'workspace',
    { dataSourceId: 1 },
    {
      getTableList: async ({ searchKey }) => (searchKey ? result(searchKey) : preload.promise),
      getViewList: async ({ searchKey }) => {
        views.push(searchKey ?? '');
        return result('orders_view');
      },
    },
    (rows) => commits.push(rows.map((row) => row.name)),
    () => assert.fail('unexpected error on current page'),
  );
  const first = requests.begin('')();
  const next = requests.begin('orders');
  preload.resolve(result('old table'));
  await first;
  assert.deepEqual(views, []);
  assert.deepEqual(commits, []);
  await next();
  assert.deepEqual(views, ['orders']);
  assert.deepEqual(commits, [['orders', 'orders_view']]);
});

test('switching pages drops old results and only clears the page owning the failure', async () => {
  const oldView = deferred<ReturnType<typeof result>>();
  const waitingForView = deferred<void>();
  const cleared: string[] = [];
  const old = createMentionTableRequests(
    'workspace',
    { dataSourceId: 1 },
    {
      getTableList: async () => result('old table'),
      getViewList: () => {
        waitingForView.resolve();
        return oldView.promise;
      },
    },
    () => assert.fail('stale page must not commit results'),
    (page) => cleared.push(page),
  );
  const pending = old.begin('')();
  await waitingForView.promise;
  old.invalidate();
  const next = createMentionTableRequests(
    'stream',
    { dataSourceId: 2 },
    {
      getTableList: async () => Promise.reject({ errorCode: 'QUERY_DATASOURCE_ERROR' }),
      getViewList: () => assert.fail('a failed table request must skip the view lookup'),
    },
    (rows) => assert.deepEqual(rows, []),
    (page) => cleared.push(page),
  );
  oldView.reject({ errorCode: 'QUERY_DATASOURCE_ERROR' });
  await pending;
  assert.deepEqual(cleared, []);
  await next.begin('')();
  assert.deepEqual(cleared, ['stream']);
});

test('a datasource change discards both debounced and in-flight preload results', async () => {
  const tables = deferred<ReturnType<typeof result>>();
  const lookups: number[] = [];
  const commits: string[] = [];
  const requestsFor = (dataSourceId: number) => createMentionTableRequests(
    'workspace',
    { dataSourceId },
    {
      getTableList: async (params) => {
        lookups.push(params.dataSourceId);
        return params.dataSourceId === 1 ? tables.promise : result('current');
      },
      getViewList: async () => ({ data: [] }),
    },
    (rows) => commits.push(...rows.map((row) => row.name)),
    () => assert.fail('successful lookups must not clear the context'),
  );
  const old = requestsFor(1);
  const pending = old.begin('')();
  old.invalidate();
  const intermediate = requestsFor(2);
  const queued = intermediate.begin('');
  intermediate.invalidate();
  await requestsFor(3).begin('')();
  await queued();
  tables.resolve(result('stale'));
  await pending;
  assert.deepEqual(lookups, [1, 3]);
  assert.deepEqual(commits, ['current']);
});

test('a late view cannot replace a newer list or its unfiltered cache', async () => {
  const firstView = deferred<ReturnType<typeof result>>();
  const waitingForView = deferred<void>();
  let count = 0;
  const commits: string[][] = [];
  const requests = createMentionTableRequests(
    'dashboard',
    { dataSourceId: 42 },
    {
      getTableList: async () => result('table'),
      getViewList: async () => {
        if (++count === 1) {
          waitingForView.resolve();
          return firstView.promise;
        }
        return result('new view');
      },
    },
    (rows) => commits.push(rows.map((row) => row.name)),
    () => assert.fail('unexpected error on current page'),
  );
  const pending = requests.begin('')();
  await waitingForView.promise;
  await requests.begin('')();
  firstView.resolve(result('old view'));
  await pending;
  await requests.begin('')();
  assert.equal(count, 2);
  assert.deepEqual(commits, [['table', 'new view'], ['table', 'new view']]);
});
