import assert from 'node:assert/strict';
import Module, { createRequire } from 'node:module';
import { JSDOM } from 'jsdom';
import { act, createElement, forwardRef, useImperativeHandle, useRef, type ReactNode } from 'react';
import { createRoot } from 'react-dom/client';
import { ConsoleStatus } from '@/constants/common';
import { WorkspaceTabType } from '@/constants/workspace';
import type { IBoundInfo, IConsole, IWorkspaceTab } from '@/typings';
import type { EditorCloseGuardMap } from '@/utils/editorCloseGuard';

const dom = new JSDOM('<div id="root"></div>');
const loadModule = createRequire(__filename);
const matchMediaMock = () => ({
  matches: false,
  media: '',
  onchange: null,
  addListener: () => undefined,
  removeListener: () => undefined,
  addEventListener: () => undefined,
  removeEventListener: () => undefined,
  dispatchEvent: () => false,
});
Object.assign(globalThis, {
  window: dom.window,
  document: dom.window.document,
  IS_REACT_ACT_ENVIRONMENT: true,
  matchMedia: matchMediaMock,
  requestAnimationFrame: (callback: (time: number) => void) => setTimeout(() => callback(Date.now()), 0),
  cancelAnimationFrame: (handle: ReturnType<typeof setTimeout>) => clearTimeout(handle),
  ResizeObserver: class ResizeObserver {
    observe() {}
    unobserve() {}
    disconnect() {}
  },
  __APP_NAME__: 'chat2db-community',
  __APP_CAPITAL_NAME__: 'Chat2DB Community',
  __APP_DISPLAY_NAME__: 'Chat2DB Community',
  __APP_PROTOCOL_SCHEME__: 'chat2db-community',
  __APP_VERSION__: '5.3.0',
  __RUNTIME_ENV__: 'community',
  __ENV__: 'test',
});
Object.defineProperty(globalThis, 'navigator', { value: { userAgent: '' }, configurable: true });

const originalModules = new Map<string, NodeModule | undefined>();

function mockModule(name: string, exports: unknown) {
  const filename = loadModule.resolve(name);
  originalModules.set(filename, loadModule.cache[filename]);
  const mock = new Module(filename);
  mock.filename = filename;
  mock.loaded = true;
  mock.exports = exports;
  loadModule.cache[filename] = mock;
}

const originalExtensions: Record<string, ((module: NodeModule, filename: string) => void) | undefined> = {};
for (const ext of ['.less', '.css']) {
  originalExtensions[ext] = require.extensions[ext];
  require.extensions[ext] = () => undefined;
}

interface FakeEditorController {
  getValue: () => string;
  simulateUserEdit: (value: string) => void;
}

const mountedEditors = new Map<string, FakeEditorController>();
const registeredEditorList: EditorCloseGuardMap = {};
const updatedTabBoundInfos: IBoundInfo[] = [];
const updateSavedConsoleCalls: Array<Partial<IConsole> & { id: number }> = [];
const indexDbResolvers = new Map<string | number, Array<(value: unknown) => void>>();

const monacoMock = {
  KeyCode: { Tab: 2, Enter: 3, KeyK: 41, Slash: 85, KeyA: 31, KeyF: 36, KeyS: 49, KeyC: 33, KeyV: 52, KeyX: 54 },
  KeyMod: { CtrlCmd: 2048, Shift: 1024, Alt: 512 },
  Range: class Range {},
  Position: class Position {},
  editor: {
    addKeybindingRules: () => undefined,
    EditorOption: { lineHeight: 65 },
  },
  languages: {
    CompletionItemKind: {},
    registerCompletionItemProvider: () => ({ dispose: () => undefined }),
  },
};

const moduleInternal = Module as typeof Module & {
  _load: (request: string, parent: NodeModule | null, isMain: boolean) => unknown;
};
const originalModuleLoad = moduleInternal._load;
moduleInternal._load = function (request: string, parent: NodeModule | null, isMain: boolean) {
  if (request === 'monaco-editor') {
    return monacoMock;
  }
  return originalModuleLoad.call(this, request, parent, isMain);
};

mockModule('@/constants/settings', {
  LangType: {
    EN_US: 'en-US',
    ZH_CN: 'zh-CN',
    JA_JP: 'ja-JP',
    ES_ES: 'es-ES',
    KO_KR: 'ko-KR',
  },
  UpdatedStatus: {
    Default: 'default',
    Available: 'available',
    NotAvailable: 'notAvailable',
    Updating: 'updating',
    Updated: 'updated',
    Installing: 'installing',
    Installed: 'installed',
    UpdateFailed: 'updateFailed',
  },
  DEFAULT_BASE_SETTINGS: {
    appearance: 'dark',
    language: 'en-US',
    customFont: '',
    customFontSize: 13,
    defaultPageSize: 200,
    enableMcp: false,
  },
  DEFAULT_APP_CONFIG: {
    version: '5.3.0',
    countries: null,
    gatewayUrl: null,
    curCountry: null,
    isCN: false,
    isReady: false,
    appUrl: '',
  },
  DATA_TABLE_SETTINGS: {
    selectionMetrics: ['average', 'count', 'sum'],
    showFieldType: true,
    showFieldComment: true,
  },
});
mockModule('react-split-pane', {
  __esModule: true,
  default: ({ children }: { children?: ReactNode }) => createElement('div', null, children),
});
mockModule('antd', {
  Modal: { useModal: () => [{ confirm: () => undefined }, null] },
  Spin: () => createElement('span'),
});
mockModule('@chat2db/ui', {
  staticMessage: {
    success: () => undefined,
    error: () => undefined,
    warning: () => undefined,
  },
});
mockModule('@/i18n', { __esModule: true, default: (key: string) => key });
mockModule('@/blocks/SearchResult', {
  __esModule: true,
  default: () => null,
});
mockModule('@/blocks/SearchResult/hooks/useRefreshTree', {
  __esModule: true,
  default: () => () => undefined,
});
mockModule('@/components/SplitPaneUnpack', {
  __esModule: true,
  default: ({ children }: { children?: ReactNode }) => createElement('div', null, children),
});
mockModule('@/components/DataSourceIdentityMark', {
  useDataSourceIdentityColor: () => undefined,
});
mockModule('@/hooks/useSqlExecutor', {
  __esModule: true,
  default: () => ({
    executing: false,
    canExecuteSQL: true,
    executeSQL: async () => undefined,
    stopExecuteSQL: async () => undefined,
  }),
});
mockModule('@/components/SQLEditor/editor/SQLEditorWithOperation/style', {
  useStyles: () => ({ styles: {}, theme: { appearance: 'light', colorPrimary: '#1677ff' } }),
});
mockModule('@/pages/main/workspace/components/SQLExecute/style', {
  useStyles: () => ({ styles: {}, cx: (...args: unknown[]) => args.filter(Boolean).join(' ') }),
});
mockModule('@/components/SQLEditor/components', {
  OperationLine: () => null,
  MonacoEditorErrorTips: () => null,
});
mockModule('@/components/SQLEditor/editor/SQLEditorWithOperation/RoutineOperationModals', {
  __esModule: true,
  default: () => null,
});
mockModule('@/components/SQLEditor/editor/SQLEditorWithOperation/InitialSaveNameModal', {
  __esModule: true,
  default: () => null,
});
mockModule('@/components/SQLEditor/components/ContextMenu', {
  __esModule: true,
  default: () => null,
});
mockModule('@/store/global', {
  useGlobalStore: (selector: (state: any) => any) =>
    selector({
      setSettingPageActiveTab: () => undefined,
      editorSettings: {},
      getEditorTheme: () => 'default',
      shortcutOverrides: {},
    }),
});
mockModule('@/store/ai', {
  useAIStore: Object.assign(() => ({}), {
    getState: () => ({ setShowPanel: () => undefined }),
  }),
});
mockModule('@/store/tree', {
  useTreeStore: Object.assign(
    (selector: (state: any) => any) =>
      selector({
        restoreDataSourceRuntimeAvailability: () => undefined,
      }),
    { getState: () => ({}) },
  ),
});
mockModule('@/store/session', {
  useUserStore: (selector: (state: any) => any) =>
    selector({
      curUser: { id: 1 },
    }),
});
mockModule('@/store/indexDB', {
  useIndexDBStore: (selector: (state: any) => any) =>
    selector({
      getValue: (storageId: string | number) =>
        new Promise((resolve) => {
          const queue = indexDbResolvers.get(storageId) ?? [];
          queue.push(resolve);
          indexDbResolvers.set(storageId, queue);
        }),
      setValue: async () => undefined,
      deleteValue: async () => undefined,
    }),
});
mockModule('@/store/workspace', {
  useWorkspaceStore: Object.assign(
    (selector: (state: any) => any) =>
      selector({
        activeConsoleId: undefined,
        savedConsoleList: [],
        getSavedConsoleList: () => undefined,
        markWorkspaceTabConsoleSaved: () => undefined,
        setEditorToList: (id: string | number, editor: any) => {
          registeredEditorList[id] = editor;
        },
        deleteEditor: (id: string | number) => {
          delete registeredEditorList[id];
        },
        updateWorkspaceTabBoundInfo: (boundInfo: IBoundInfo) => {
          updatedTabBoundInfos.push(boundInfo);
        },
      }),
    {
      getState: () => ({
        workspaceTabList: [],
        setWorkspaceTabList: () => undefined,
        setActiveConsoleId: () => undefined,
        addWorkspaceTab: () => undefined,
        readFile: async () => undefined,
      }),
    },
  ),
});
mockModule('@/service/history', {
  __esModule: true,
  default: {
    getSavedConsole: async () => null,
    createConsole: async () => 1,
    updateSavedConsole: async (params: Partial<IConsole> & { id: number }) => {
      updateSavedConsoleCalls.push(params);
      return 1;
    },
  },
});

const FakeSQLEditor = forwardRef<any, any>(({ id, defaultValue, onChange, onContentChange }, ref) => {
  const valueRef = useRef(defaultValue ?? '');
  const baselineRef = useRef(defaultValue ?? '');

  mountedEditors.set(id, {
    getValue: () => valueRef.current,
    simulateUserEdit: (nextValue: string) => {
      valueRef.current = nextValue;
      onContentChange?.(nextValue, false);
    },
  });

  useImperativeHandle(ref, () => ({
    getId: () => id,
    getInstance: () => null,
    getValue: () => valueRef.current,
    setValue: (nextValue: string, type = 'end') => {
      const normalized = nextValue || '';
      valueRef.current = normalized;
      if (type === 'reset') {
        baselineRef.current = normalized;
      }
      onContentChange?.(normalized, type === 'reset');
      onChange?.(normalized);
    },
    getContentDiffBaseline: () => baselineRef.current,
    resetContentDiffBaseline: (nextValue?: string) => {
      baselineRef.current = nextValue ?? valueRef.current;
    },
    getSelectedContent: () => '',
    getCursorSQL: () => '',
    getCursorCurLineNearestSQL: () => '',
    handleSQLParser: () => undefined,
    handleQuickSQLParser: () => undefined,
    getTableIdentifierAtPosition: () => null,
  }));

  return createElement('div', { 'data-editor-id': id });
});

mockModule('@/components/SQLEditor/editor/SQLEditor', {
  __esModule: true,
  default: FakeSQLEditor,
});

const SQLExecute = (loadModule('./index') as typeof import('./index')).default;
const { createSavedConsoleLoadSQL } = loadModule(
  '@/pages/main/workspace/utils/savedConsoleRestore',
) as typeof import('@/pages/main/workspace/utils/savedConsoleRestore');
const { confirmDirtyEditorTabs } = loadModule('@/utils/editorCloseGuard') as typeof import('@/utils/editorCloseGuard');

function createDeferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

async function resolveAndFlush<T>(deferred: { resolve: (value: T) => void }, value: T) {
  await act(async () => {
    deferred.resolve(value);
    await Promise.resolve();
    await Promise.resolve();
  });
}

async function run() {
  const container = document.getElementById('root')!;
  const root = createRoot(container);
  const originalSetInterval = globalThis.setInterval;
  const originalClearInterval = globalThis.clearInterval;
  const activeIntervals = new Map<number, () => void>();
  let nextIntervalId = 1;
  (globalThis as any).setInterval = (handler: () => void) => {
    const id = nextIntervalId++;
    activeIntervals.set(id, handler);
    return id;
  };
  (globalThis as any).clearInterval = (id?: number) => {
    if (id !== undefined) {
      activeIntervals.delete(id);
    }
  };

  try {
    // Scenario 1: Untouched restored RELEASE console with stale empty snapshot must stay clean and skip auto-save.
    const deferred1 = createDeferred<IConsole | null>();
    const tab1: IWorkspaceTab = {
      id: 42,
      type: WorkspaceTabType.CONSOLE,
      title: 'Orders Console',
      uniqueData: {
        consoleId: 42,
        workspaceTabId: 42,
        status: ConsoleStatus.RELEASE,
        ddl: '',
      },
    };
    const loadSQL1 = createSavedConsoleLoadSQL({
      tabId: tab1.id,
      tabType: tab1.type,
      uniqueData: tab1.uniqueData,
      readSavedConsole: () => deferred1.promise,
    });
    assert.ok(loadSQL1);

    act(() => {
      root.render(
        createElement(SQLExecute, {
          boundInfo: { ...tab1.uniqueData },
          initDDL: '',
          type: WorkspaceTabType.CONSOLE,
          loadSQL: loadSQL1,
          isActive: true,
        }),
      );
    });

    await resolveAndFlush(deferred1, { id: 42, ddl: 'select * from orders' } as IConsole);

    assert.equal(mountedEditors.get('42')?.getValue(), 'select * from orders');
    assert.equal(
      registeredEditorList[42]?.hasUnsavedChangesBeforeClose?.(),
      false,
      'untouched restored RELEASE console must not report dirty state before close',
    );
    assert.equal(
      await confirmDirtyEditorTabs([tab1], registeredEditorList, async () => {
        throw new Error('untouched restored console must not prompt on close');
      }),
      true,
    );

    // Triggering the auto-save interval on an untouched restored console must not call updateSavedConsole.
    await act(async () => {
      for (const callback of activeIntervals.values()) {
        callback();
      }
      await Promise.resolve();
    });
    assert.equal(updateSavedConsoleCalls.length, 0, 'auto-save interval must not write an untouched restored console');

    // Switching away triggers persistAutomaticValue on exit; it must not issue updateSavedConsole.
    act(() => {
      root.render(
        createElement(SQLExecute, {
          boundInfo: { ...tab1.uniqueData },
          initDDL: '',
          type: WorkspaceTabType.CONSOLE,
          loadSQL: loadSQL1,
          isActive: false,
        }),
      );
    });
    await act(async () => {
      await Promise.resolve();
    });
    assert.equal(
      await registeredEditorList[42]?.persistBeforeApplicationExit?.(),
      true,
    );
    assert.equal(updateSavedConsoleCalls.length, 0, 'untouched restored console must not trigger spurious auto-save');
    assert.equal(updatedTabBoundInfos[updatedTabBoundInfos.length - 1]?.ddl, 'select * from orders');

    act(() => {
      root.render(null);
    });

    // Scenario 2: User edits typed while loadSQL() is pending must not be overwritten when loadSQL() resolves.
    const deferred2 = createDeferred<IConsole | null>();
    const tab2: IWorkspaceTab = {
      id: 43,
      type: WorkspaceTabType.CONSOLE,
      title: 'Pending Edit Console',
      uniqueData: {
        consoleId: 43,
        workspaceTabId: 43,
        status: ConsoleStatus.RELEASE,
        ddl: '',
      },
    };
    const loadSQL2 = createSavedConsoleLoadSQL({
      tabId: tab2.id,
      tabType: tab2.type,
      uniqueData: tab2.uniqueData,
      readSavedConsole: () => deferred2.promise,
    });
    assert.ok(loadSQL2);

    act(() => {
      root.render(
        createElement(SQLExecute, {
          boundInfo: { ...tab2.uniqueData },
          initDDL: '',
          type: WorkspaceTabType.CONSOLE,
          loadSQL: loadSQL2,
          isActive: true,
        }),
      );
    });

    act(() => {
      mountedEditors.get('43')?.simulateUserEdit('select 999 -- user edit');
    });

    await resolveAndFlush(deferred2, { id: 43, ddl: 'select * from stale_server_sql' } as IConsole);

    assert.equal(
      mountedEditors.get('43')?.getValue(),
      'select 999 -- user edit',
      'in-flight loadSQL must not overwrite edits typed before restore resolves',
    );
    assert.equal(
      registeredEditorList[43]?.hasUnsavedChangesBeforeClose?.(),
      true,
      'edits typed before restore resolves must stay marked dirty until saved',
    );
    let persisted = false;
    await act(async () => {
      persisted = Boolean(await registeredEditorList[43]?.persistBeforeApplicationExit?.());
    });
    assert.equal(persisted, true);
    assert.deepEqual(updateSavedConsoleCalls, [
      { id: 43, status: ConsoleStatus.RELEASE, ddl: 'select 999 -- user edit' },
    ]);

    act(() => {
      root.render(null);
    });

    // Scenario 3: Non-empty stale snapshot stays clean after restore until edited afterwards.
    updateSavedConsoleCalls.length = 0;
    const deferred3 = createDeferred<IConsole | null>();
    const tab3: IWorkspaceTab = {
      id: 44,
      type: WorkspaceTabType.CONSOLE,
      title: 'Stale Snapshot Console',
      uniqueData: {
        consoleId: 44,
        workspaceTabId: 44,
        status: ConsoleStatus.RELEASE,
        ddl: 'select * from stale_snapshot',
      },
    };
    const loadSQL3 = createSavedConsoleLoadSQL({
      tabId: tab3.id,
      tabType: tab3.type,
      uniqueData: tab3.uniqueData,
      readSavedConsole: () => deferred3.promise,
    });
    assert.ok(loadSQL3);

    act(() => {
      root.render(
        createElement(SQLExecute, {
          boundInfo: { ...tab3.uniqueData },
          initDDL: 'select * from stale_snapshot',
          type: WorkspaceTabType.CONSOLE,
          loadSQL: loadSQL3,
          isActive: true,
        }),
      );
    });

    await resolveAndFlush(deferred3, { id: 44, ddl: 'select * from fresh_server' } as IConsole);

    assert.equal(mountedEditors.get('44')?.getValue(), 'select * from fresh_server');
    assert.equal(registeredEditorList[44]?.hasUnsavedChangesBeforeClose?.(), false);
    assert.equal(updateSavedConsoleCalls.length, 0);

    act(() => {
      mountedEditors.get('44')?.simulateUserEdit('select * from fresh_server -- edited');
    });
    assert.equal(registeredEditorList[44]?.hasUnsavedChangesBeforeClose?.(), true);

    act(() => {
      root.render(null);
    });

    // Scenario 4: Programmatic reset from local draft lookup on a VIEW tab must not block loadSQL().
    const deferredView = createDeferred<string>();
    act(() => {
      root.render(
        createElement(SQLExecute, {
          boundInfo: {
            workspaceTabId: 'VIEW:1:app::v_orders',
            viewName: 'v_orders',
          },
          initDDL: '',
          type: WorkspaceTabType.VIEW,
          loadSQL: () => deferredView.promise,
          isActive: true,
        }),
      );
    });

    await act(async () => {
      const resolvers = indexDbResolvers.get('VIEW:1:app::v_orders') ?? [];
      resolvers.forEach((resolve) => resolve(undefined));
      await Promise.resolve();
    });
    await resolveAndFlush(deferredView, 'CREATE VIEW v_orders AS SELECT 1');

    assert.equal(
      mountedEditors.get('VIEW:1:app::v_orders')?.getValue(),
      'CREATE VIEW v_orders AS SELECT 1',
      'programmatic reset must not be treated as a user edit that blocks loadSQL',
    );

    console.log('saved console restore lifecycle tests passed');
  } finally {
    globalThis.setInterval = originalSetInterval;
    globalThis.clearInterval = originalClearInterval;
    act(() => {
      root.unmount();
    });
    moduleInternal._load = originalModuleLoad;
    for (const [filename, original] of originalModules) {
      if (original) loadModule.cache[filename] = original;
      else delete loadModule.cache[filename];
    }
    for (const [ext, handler] of Object.entries(originalExtensions)) {
      if (handler) require.extensions[ext] = handler;
      else delete require.extensions[ext];
    }
    dom.window.close();
  }
}

void run().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
