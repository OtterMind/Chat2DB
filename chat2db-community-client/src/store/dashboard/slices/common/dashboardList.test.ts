import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { createRequire } from 'node:module';
import { test } from 'node:test';
import ts from 'typescript';
import type { IDashboardItem, IPageParams } from '@/typings';
import type { useDashboardStore } from '../../store';

type DashboardPage = { data: IDashboardItem[]; hasNextPage: boolean };
type FetchPage = (params: IPageParams) => Promise<DashboardPage>;
const clientRoot = process.cwd();
const requirePackage = createRequire(path.join(clientRoot, 'package.json'));
const dashboard = (id: number, name = `Dashboard ${id}`): IDashboardItem => ({ id, name });
const page = (data: IDashboardItem[], hasNextPage = false): DashboardPage => ({ data, hasNextPage });

// Run the production Zustand store, replacing network and UI side effects only.
function createStore(fetchPage: FetchPage, services: Partial<typeof import('@/service/dashboard')> = {}) {
  const selectedIds: number[] = [];
  const modules = new Map<string, { exports: unknown }>();
  const load = (filename: string): unknown => {
    const cached = modules.get(filename);
    if (cached) return cached.exports;
    const module = { exports: {} as unknown };
    modules.set(filename, module);
    const code = ts.transpileModule(fs.readFileSync(filename, 'utf8'), {
      compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2020, esModuleInterop: true },
      fileName: filename,
    }).outputText;
    const requireSource = (name: string): unknown => {
      if (name === '@/service/dashboard')
        return {
          getDashboardList: fetchPage,
          getDashboardById: async ({ id }: { id: number }) => {
            selectedIds.push(id);
            return dashboard(id);
          },
          ...services,
        };
      if (name === '@/i18n') return (key: string) => key;
      if (name === '@chat2db/ui') return { staticMessage: { success() {}, error() {} } };
      if (!name.startsWith('.') && !name.startsWith('@/')) return requirePackage(name);
      const resolved = name.startsWith('@/')
        ? path.join(clientRoot, 'src', name.slice(2))
        : path.resolve(path.dirname(filename), name);
      return load(fs.existsSync(`${resolved}.ts`) ? `${resolved}.ts` : path.join(resolved, 'index.ts'));
    };
    new Function('require', 'module', 'exports', code)(requireSource, module, module.exports);
    return module.exports;
  };
  const store = (
    load(path.join(clientRoot, 'src/store/dashboard/store.ts')) as {
      useDashboardStore: typeof useDashboardStore;
    }
  ).useDashboardStore;
  return { store, selectedIds };
}

test('creating a dashboard keeps it selected when a previous detail load finishes', async () => {
  let respond!: (item: IDashboardItem) => void;
  const pending = new Promise<IDashboardItem>((resolve) => {
    respond = resolve;
  });
  const { store } = createStore(async () => page([]), {
    getDashboardById: () => pending,
    createDashboard: async () => 2,
  });
  const load = store.getState().getDashboardById(1);
  await store.getState().createDashboard({ name: 'New' });
  assert.equal(store.getState().currentDashboard?.id, 2);

  respond(dashboard(1));
  await load;
  assert.deepEqual(store.getState().currentDashboard, dashboard(2, 'New'));
  assert.deepEqual(store.getState().dashboardList, [dashboard(2, 'New')]);
});

test('initial detail failure allows a retry and explicit refresh still reports errors', async () => {
  let attempts = 0;
  const { store } = createStore(async () => page([dashboard(1)]), {
    getDashboardById: async ({ id }) => {
      attempts += 1;
      if (attempts !== 2) throw new Error('offline');
      return dashboard(id);
    },
  });
  await store.getState().queryDashboardList();
  await new Promise<void>((resolve) => setImmediate(resolve));
  assert.equal(store.getState().currentDashboard, null);
  assert.equal(store.getState().dashboardListStatus, 'success');
  await store.getState().getDashboardById(1);
  assert.equal(store.getState().currentDashboard?.id, 1);
  await assert.rejects(store.getState().refreshCurrentDashboard(), /offline/);
});

test('refreshing the visible dashboard cannot take over a pending selection', async () => {
  let respond!: (item: IDashboardItem) => void;
  const pending = new Promise<IDashboardItem>((resolve) => {
    respond = resolve;
  });
  const requests: number[] = [];
  const { store } = createStore(async () => page([]), {
    getDashboardById: async ({ id }) => {
      requests.push(id);
      return id === 2 ? pending : dashboard(id);
    },
  });
  store.getState().setCurrentDashboard(dashboard(1));
  const selection = store.getState().getDashboardById(2);
  const refreshed = await store.getState().refreshCurrentDashboard();
  respond(dashboard(2));
  await selection;
  assert.equal(store.getState().currentDashboard?.id, 2);
  assert.equal(refreshed, false);
  assert.deepEqual(requests, [2]);
});

test('an initial list response cannot take over a pending route selection', async () => {
  let respond!: (item: IDashboardItem) => void;
  const pending = new Promise<IDashboardItem>((resolve) => {
    respond = resolve;
  });
  const { store } = createStore(async () => page([dashboard(1)]), {
    getDashboardById: async ({ id }) => (id === 2 ? pending : dashboard(id)),
  });
  const list = store.getState().queryDashboardList();
  const selection = store.getState().getDashboardById(2);
  await list;
  respond(dashboard(2));
  await selection;
  assert.equal(store.getState().currentDashboard?.id, 2);
});

for (const switchFirst of [true, false]) {
  test(`saving a new chart cannot undo a ${switchFirst ? 'completed' : 'pending'} dashboard switch`, async () => {
    let created!: (id: number) => void;
    let selected!: (item: IDashboardItem) => void;
    const writes: IDashboardItem[] = [];
    const owner = { ...dashboard(1), chartIds: [10] };
    const { store } = createStore(async () => page([]), {
      createChart: () => new Promise<number>((resolve) => {
        created = resolve;
      }),
      getDashboardById: ({ id }) => id === 1 ? Promise.resolve(owner) : new Promise<IDashboardItem>((resolve) => {
        selected = resolve;
      }),
      updateDashboard: async (patch) => {
        writes.push(patch);
        return true;
      },
    });
    store.getState().setDashboardList([owner, dashboard(2)]);
    store.getState().setCurrentDashboard(owner);
    const save = store.getState().createDashboardChart({});
    const selection = store.getState().getDashboardById(2);
    if (switchFirst) {
      selected(dashboard(2));
      await selection;
    }
    created(20);
    await save;
    if (!switchFirst) {
      selected(dashboard(2));
      await selection;
    }
    assert.deepEqual(store.getState().currentDashboard, dashboard(2));
    assert.equal(writes.length, 1);
    assert.equal(writes[0].id, 1);
    assert.deepEqual(writes[0].chartIds, [10, 20]);
    assert.deepEqual(store.getState().dashboardList[0].chartIds, [10, 20]);
  });
}

test('a refresh started before a chart save cannot drop the new chart from the next save', async () => {
  let respond!: (item: IDashboardItem) => void;
  const pending = new Promise<IDashboardItem>((resolve) => {
    respond = resolve;
  });
  const owner = { ...dashboard(1), chartIds: [10] };
  let chartId = 20;
  const writes: IDashboardItem[] = [];
  const { store } = createStore(async () => page([]), {
    getDashboardById: () => pending,
    createChart: async () => chartId++,
    updateDashboard: async (patch) => {
      writes.push(patch);
      return true;
    },
  });
  store.getState().setCurrentDashboard(owner);
  const refresh = store.getState().refreshCurrentDashboard();
  await store.getState().createDashboardChart({});
  respond(owner);
  await refresh;
  await store.getState().createDashboardChart({});
  assert.deepEqual(writes.map((patch) => patch.chartIds), [[10, 20], [10, 20, 21]]);
});

test('returning to a dashboard during a save retains both the selection and the saved layout', async () => {
  let respond!: (item: IDashboardItem) => void;
  const pending = new Promise<IDashboardItem>((resolve) => {
    respond = resolve;
  });
  let finish!: (ok: boolean) => void;
  const saving = new Promise<boolean>((resolve) => {
    finish = resolve;
  });
  const owner = { ...dashboard(1), chartIds: [10] };
  const { store } = createStore(async () => page([]), {
    getDashboardById: () => pending,
    createChart: async () => 20,
    updateDashboard: () => saving,
  });
  store.getState().setCurrentDashboard(owner);
  const save = store.getState().createDashboardChart({});
  await new Promise<void>((resolve) => setImmediate(resolve));
  store.getState().setCurrentDashboard(dashboard(2));
  const selection = store.getState().getDashboardById(1);
  finish(true);
  await save;
  assert.equal(store.getState().currentDashboard?.id, 2);
  respond({ ...owner, name: 'Updated title' });
  await selection;
  assert.equal(store.getState().currentDashboard?.id, 1);
  assert.equal(store.getState().currentDashboard?.name, 'Updated title');
  assert.deepEqual(store.getState().currentDashboard?.chartIds, [10, 20]);
});

for (const failFirst of [false, true]) {
  test(`chart saves use the latest committed layout after a ${failFirst ? 'failed' : 'successful'} save`, async () => {
    let finish!: () => void;
    const saving = new Promise<void>((resolve) => {
      finish = resolve;
    });
    let chartId = 20;
    const writes: IDashboardItem[] = [];
    const { store } = createStore(async () => page([]), {
      createChart: async () => chartId++,
      updateDashboard: async (patch) => {
        writes.push(patch);
        if (writes.length === 1) {
          await saving;
          if (failFirst) throw new Error('offline');
        }
        return true;
      },
    });
    store.getState().setCurrentDashboard({ ...dashboard(1), chartIds: [10] });
    const first = store.getState().createDashboardChart({});
    const second = store.getState().createDashboardChart({});
    await new Promise<void>((resolve) => setImmediate(resolve));
    const pendingWrites = writes.length;
    finish();
    if (failFirst) await assert.rejects(first, /offline/);
    else await first;
    await second;
    const expected = failFirst ? [10, 21] : [10, 20, 21];
    assert.deepEqual(writes[1].chartIds, expected);
    assert.deepEqual(store.getState().currentDashboard?.chartIds, expected);
    assert.deepEqual(JSON.parse(writes[1].schema!).map(({ i }) => Number(i)), expected);
    assert.equal(pendingWrites, 1);
  });
}

test('a slow chart save does not block saves on other dashboards', async () => {
  let finish!: (ok: boolean) => void;
  const saving = new Promise<boolean>((resolve) => {
    finish = resolve;
  });
  let chartId = 20;
  const { store } = createStore(async () => page([]), {
    createChart: async () => chartId++,
    updateDashboard: async ({ id }) => (id === 1 ? saving : true),
  });
  store.getState().setCurrentDashboard(dashboard(1));
  const first = store.getState().createDashboardChart({});
  await new Promise<void>((resolve) => setImmediate(resolve));
  store.getState().setCurrentDashboard(dashboard(2));
  await store.getState().createDashboardChart({});
  assert.deepEqual(store.getState().currentDashboard?.chartIds, [21]);
  finish(true);
  await first;
  assert.deepEqual(store.getState().currentDashboard?.chartIds, [21]);
});

for (const deletedId of [1, 3]) {
  test(`deleting ${deletedId} while switching from 1 to 3 invalidates only a deleted target`, async () => {
    let respond!: (item: IDashboardItem) => void;
    const pending = new Promise<IDashboardItem>((resolve) => {
      respond = resolve;
    });
    const { store } = createStore(async () => page([]), {
      deleteDashboard: async () => 'success',
      getDashboardById: () => pending,
    });
    store.getState().setDashboardList([dashboard(1), dashboard(2), dashboard(3)]);
    store.getState().setCurrentDashboard(dashboard(1));
    const selection = store.getState().getDashboardById(3);
    await store.getState().deleteDashboard(deletedId);
    respond(dashboard(3));
    await selection;
    assert.equal(store.getState().currentDashboard?.id, deletedId === 3 ? 1 : 3);
  });
}

test('a failed selection releases the visible dashboard for refresh and allows retry', async () => {
  let failed = false;
  const { store } = createStore(async () => page([]), {
    getDashboardById: async ({ id }) => {
      if (id === 2 && !failed) {
        failed = true;
        throw new Error('offline');
      }
      return dashboard(id);
    },
  });
  store.getState().setCurrentDashboard(dashboard(1));
  await assert.rejects(store.getState().getDashboardById(2), /offline/);
  assert.equal(await store.getState().refreshCurrentDashboard(), true);
  assert.equal(store.getState().currentDashboard?.id, 1);
  await store.getState().getDashboardById(2);
  assert.equal(store.getState().currentDashboard?.id, 2);
});

test('concurrent list entry points request each page only once', async () => {
  let resolve!: (value: DashboardPage) => void;
  const pending = new Promise<DashboardPage>((done) => {
    resolve = done;
  });
  let requests = 0;
  const { store, selectedIds } = createStore(() => {
    requests += 1;
    return pending;
  });
  const first = store.getState().queryDashboardList();
  const duplicate = store.getState().queryDashboardList();
  assert.equal(store.getState().dashboardListStatus, 'loading');
  assert.equal(requests, 1);
  resolve(page([dashboard(1), dashboard(2)], true));
  await Promise.all([first, duplicate]);
  assert.deepEqual(
    store.getState().dashboardList.map((item) => item.id),
    [1, 2],
  );
  assert.equal(store.getState().dashboardListParams.pageNo, 2);
  assert.equal(store.getState().dashboardListStatus, 'success');
  assert.deepEqual(selectedIds, [1]);
});

test('initial failure settles and retry requests the same first page', async () => {
  const requestedPages: number[] = [];
  const { store } = createStore(async ({ pageNo }) => {
    requestedPages.push(pageNo);
    if (requestedPages.length === 1) throw new Error('HTTP 500');
    return page([dashboard(1)]);
  });
  await assert.doesNotReject(store.getState().queryDashboardList());
  assert.equal(store.getState().dashboardListStatus, 'error');
  assert.equal(store.getState().dashboardListParams.pageNo, 1);
  assert.deepEqual(store.getState().dashboardList, []);
  await store.getState().queryDashboardList();
  assert.deepEqual(requestedPages, [1, 1]);
  assert.equal(store.getState().dashboardListStatus, 'success');
  assert.equal(store.getState().dashboardListParams.hasNextPage, false);
});

test('later page failure preserves existing rows and retries without skipping a page', async () => {
  const requestedPages: number[] = [];
  const { store } = createStore(async ({ pageNo }) => {
    requestedPages.push(pageNo);
    if (requestedPages.length === 2) throw new Error('offline');
    return page([dashboard(pageNo)], pageNo === 1);
  });
  await store.getState().queryDashboardList();
  await store.getState().queryDashboardList();
  assert.equal(store.getState().dashboardListStatus, 'error');
  assert.deepEqual(
    store.getState().dashboardList.map((item) => item.id),
    [1],
  );
  assert.equal(store.getState().dashboardListParams.pageNo, 2);
  assert.equal(store.getState().dashboardListParams.hasNextPage, true);
  await store.getState().queryDashboardList();
  assert.deepEqual(requestedPages, [1, 2, 2]);
  assert.deepEqual(
    store.getState().dashboardList.map((item) => item.id),
    [1, 2],
  );
  assert.equal(store.getState().dashboardListStatus, 'success');
});

test('an empty successful page is settled and does not keep requesting', async () => {
  let requests = 0;
  const { store } = createStore(async () => {
    requests += 1;
    return page([]);
  });
  await store.getState().queryDashboardList();
  await store.getState().queryDashboardList();
  assert.equal(requests, 1);
  assert.equal(store.getState().dashboardListStatus, 'success');
  assert.equal(store.getState().dashboardListParams.hasNextPage, false);
});

test('different dashboards with equal titles remain separate across pages', async () => {
  const { store } = createStore(async ({ pageNo }) => page([dashboard(pageNo, 'Same title')], pageNo === 1));
  await store.getState().queryDashboardList();
  await store.getState().queryDashboardList();
  assert.deepEqual(
    store.getState().dashboardList.map((item) => item.id),
    [1, 2],
  );
});

test('an explicit dashboard route keeps control of its selection', async () => {
  const { store, selectedIds } = createStore(async () => page([dashboard(1)]));
  await store.getState().queryDashboardList(42);
  assert.deepEqual(selectedIds, []);
});
