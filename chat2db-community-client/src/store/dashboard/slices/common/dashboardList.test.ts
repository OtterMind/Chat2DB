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

test('overlapping chart deletions stay removed after switching dashboards', async () => {
  const complete = new Map<number, () => void>();
  const writes: IDashboardItem[] = [];
  let finishFirst!: () => void;
  const saving = new Promise<boolean>((resolve) => {
    finishFirst = () => resolve(true);
  });
  const { store } = createStore(async () => page([]), {
    deleteChart: ({ id }) => new Promise<string>((resolve) => complete.set(id, () => resolve('success'))),
    updateDashboard: async (item) => {
      writes.push(item);
      return writes.length === 1 ? saving : true;
    },
  });
  const source = {
    ...dashboard(1),
    chartIds: [10, 20, 30],
    schema: JSON.stringify([{ i: '10' }, { i: '20' }, { i: '30' }]),
  };
  const other = dashboard(2);
  store.setState({ currentDashboard: source, dashboardList: [source, other] });
  const first = store.getState().deleteChart(10);
  const second = store.getState().deleteChart(20);
  store.getState().setCurrentDashboard(other);

  complete.get(20)!();
  complete.get(10)!();
  await new Promise<void>((resolve) => setImmediate(resolve));
  assert.equal(writes.length, 1, 'do not let the older save finish after the newer one');
  assert.deepEqual(writes[0].chartIds, [10, 30]);
  finishFirst();
  await Promise.all([first, second]);
  assert.deepEqual(writes[1].chartIds, [30]);
  assert.deepEqual(JSON.parse(writes[1].schema!), [{ i: '30' }]);
  assert.equal(writes[1].id, source.id);
  assert.deepEqual(store.getState().dashboardList[0].chartIds, [30]);
  assert.deepEqual(store.getState().currentDashboard, other);
});

test('a delayed removal keeps charts added to the owner before navigating away', async () => {
  let finish!: () => void;
  const writes: IDashboardItem[] = [];
  const { store } = createStore(async () => page([]), {
    deleteChart: () => new Promise<string>((resolve) => {
      finish = () => resolve('success');
    }),
    updateDashboard: async (item) => {
      writes.push(item);
      return true;
    },
  });
  const original = { ...dashboard(1), chartIds: [10, 20] };
  const other = dashboard(2);
  store.setState({ currentDashboard: original, dashboardList: [original, other] });
  const deletion = store.getState().deleteChart(10);
  const edited = { ...original, chartIds: [10, 20, 30], schema: '[{"i":"10"},{"i":"20"},{"i":"30"}]' };
  await store.getState().updateDashboard(edited);
  store.getState().setCurrentDashboard(other);
  finish();
  await deletion;
  assert.deepEqual(writes[1].chartIds, [20, 30]);
  assert.equal(writes[1].schema, '[{"i":"20"},{"i":"30"}]');
  assert.deepEqual(store.getState().currentDashboard, other);
});

for (const when of ['before', 'during']) {
  test(`switching dashboards keeps a chart pinned ${when} deletion`, async () => {
    let finish!: () => void;
    const cached = { ...dashboard(1), chartIds: [10], schema: '[{"i":"10"}]' };
    const pinned = { ...cached, chartIds: [10, 20], schema: '[{"i":"10"},{"i":"20","x":6}]' };
    const other = dashboard(2);
    const writes: IDashboardItem[] = [];
    const { store } = createStore(async () => page([cached, other]), {
      getDashboardById: async () => pinned,
      deleteChart: () => new Promise<string>((resolve) => {
        finish = () => resolve('success');
      }),
      updateDashboard: async (item) => {
        writes.push(item);
        return true;
      },
    });
    await store.getState().queryDashboardList(1);
    store.getState().setCurrentDashboard(cached);
    if (when === 'before') await store.getState().refreshCurrentDashboard();
    const deletion = store.getState().deleteChart(10);
    if (when === 'during') await store.getState().refreshCurrentDashboard();
    store.getState().setCurrentDashboard(other);
    finish();
    await deletion;

    assert.deepEqual(writes, [{ id: 1, chartIds: [20], schema: '[{"i":"20","x":6}]' }]);
    assert.deepEqual(store.getState().dashboardList[0].chartIds, [20]);
    assert.equal(store.getState().currentDashboard, other);
  });
}

for (const readFirst of [false, true]) {
  test(`a refresh cannot restore a deleted chart when it finishes ${readFirst ? 'before' : 'after'} the layout save`, async () => {
    const owner = { ...dashboard(1), chartIds: [10, 20], schema: '[{"i":"10"},{"i":"20"}]' };
    let respond!: () => void;
    let save!: () => void;
    const { store } = createStore(async () => page([]), {
      getDashboardById: () => new Promise((resolve) => {
        respond = () => resolve(owner);
      }),
      deleteChart: async () => 'success',
      updateDashboard: () => new Promise((resolve) => {
        save = () => resolve(true);
      }),
    });
    store.setState({ currentDashboard: owner, dashboardList: [owner] });
    const refresh = store.getState().refreshCurrentDashboard();
    const deletion = store.getState().deleteChart(10);
    await new Promise<void>((resolve) => setImmediate(resolve));
    if (readFirst) {
      respond();
      await refresh;
    }
    save();
    await deletion;
    if (!readFirst) {
      respond();
      await refresh;
    }
    assert.deepEqual(store.getState().currentDashboard?.chartIds, [20]);
    assert.equal(store.getState().dashboardList[0].schema, '[{"i":"20"}]');
  });
}

test('failed updates keep the settings open and leave the selected dashboard intact', async () => {
  const { store } = createStore(async () => page([]), {
    updateDashboard: async () => {
      throw new Error('save failed');
    },
  });
  const selected = dashboard(1);
  store.setState({ currentDashboard: selected, settingDashboard: selected, dashboardList: [selected] });
  await store.getState().handleConfirmSettingModal(dashboard(1, 'Changed'));
  assert.deepEqual(store.getState().settingDashboard, selected);
  assert.deepEqual(store.getState().currentDashboard, selected);
  await assert.rejects(store.getState().updateDashboard(dashboard(1, 'Retry')), /save failed/);
});

test('a layout save failure after a successful chart deletion keeps the chart removed', async () => {
  const { store } = createStore(async () => page([]), {
    deleteChart: async () => 'success',
    updateDashboard: async () => {
      throw new Error('layout failed');
    },
  });
  const selected = { ...dashboard(1), chartIds: [10, 20], schema: '[{"i":"10"},{"i":"20"}]' };
  store.setState({ currentDashboard: selected, dashboardList: [selected] });
  await assert.rejects(store.getState().deleteChart(10), /layout failed/);
  assert.deepEqual(store.getState().currentDashboard?.chartIds, [20]);
  assert.equal(store.getState().dashboardList[0].schema, '[{"i":"20"}]');
});
