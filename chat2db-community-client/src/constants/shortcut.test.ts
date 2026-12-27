import assert from 'node:assert/strict';

const globalObj = globalThis as unknown as Record<string, unknown>;
globalObj.__RUNTIME_ENV__ = 'community';
globalObj.__ENV__ = 'test';
globalObj.window = {};

if (typeof globalThis.navigator === 'undefined' || globalThis.navigator.userAgent.startsWith('Node.js')) {
  Object.defineProperty(globalThis, 'navigator', {
    value: { userAgent: 'Mac' },
    configurable: true,
  });
}

async function runShortcutTests() {
  const {
    ShortcutAction,
    DEFAULT_SHORTCUT_CONFIG,
    getEffectiveShortcutConfig,
    getEventShortcutBinding,
    isShortcutCaptureAllowed,
    shortcutBindingToMonacoKeybinding,
  } = await import('./shortcut');

  // 1. Verify Default Shortcuts for Line Comment and Block Comment
  type DefaultConfigKey = keyof typeof DEFAULT_SHORTCUT_CONFIG;
  const lineKey = ShortcutAction.SqlToggleLineComment as DefaultConfigKey;
  const defaultLineComment = DEFAULT_SHORTCUT_CONFIG[lineKey];
  assert.equal(defaultLineComment.action, ShortcutAction.SqlToggleLineComment);
  assert.equal(defaultLineComment.canModify, true);

  const blockKey = ShortcutAction.SqlToggleBlockComment as DefaultConfigKey;
  const defaultBlockComment = DEFAULT_SHORTCUT_CONFIG[blockKey];
  assert.equal(defaultBlockComment.action, ShortcutAction.SqlToggleBlockComment);
  assert.equal(defaultBlockComment.canModify, true);

  const platformModifier = DEFAULT_SHORTCUT_CONFIG[ShortcutAction.ZoomReset].defaultBinding.split(' + ')[0];
  assert.deepEqual(
    [
      ShortcutAction.SwitchToChat,
      ShortcutAction.SwitchToWorkspace,
      ShortcutAction.SwitchToDashboard,
      ShortcutAction.OpenSetting,
    ].map((action) => DEFAULT_SHORTCUT_CONFIG[action].defaultBinding),
    [1, 2, 3, 4].map((index) => `${platformModifier} + ${index}`),
    'top title-bar shortcuts should follow the visible Community action order',
  );

  // 2. Test getEventShortcutBinding with physical key (event.code) on shifted punctuation key
  const fakeSlashShiftEvent = {
    code: 'Slash',
    key: '?',
    ctrlKey: true,
    shiftKey: true,
    altKey: false,
    metaKey: false,
  } as unknown as KeyboardEvent;

  const bindingFromEvent = getEventShortcutBinding(fakeSlashShiftEvent);
  assert.equal(bindingFromEvent, 'Ctrl + Shift + /');

  // Parsing and capture policy are separate: printable keys need a modifier to be saved from Settings.
  assert.equal(isShortcutCaptureAllowed(['a']), false);
  assert.equal(isShortcutCaptureAllowed(['/']), false);
  assert.equal(isShortcutCaptureAllowed(['control']), false);
  assert.equal(isShortcutCaptureAllowed(['f5']), true);
  assert.equal(isShortcutCaptureAllowed(['control', 'shift', '?']), true);

  // 3. Test shortcutBindingToMonacoKeybinding with mock Monaco instance
  const mockMonaco = {
    KeyMod: {
      CtrlCmd: 2048,
      WinCtrl: 256,
      Shift: 1024,
      Alt: 512,
    },
    KeyCode: {
      Slash: 85,
      KeyC: 33,
      Semicolon: 80,
    },
  };

  const lineBinding = defaultLineComment.defaultBinding;
  const defaultLineKeybinding = shortcutBindingToMonacoKeybinding(lineBinding, mockMonaco);
  assert.notEqual(defaultLineKeybinding, null);

  const blockBinding = defaultBlockComment.defaultBinding;
  const defaultBlockKeybinding = shortcutBindingToMonacoKeybinding(blockBinding, mockMonaco);
  assert.notEqual(defaultBlockKeybinding, null);
  const expectedBlock = mockMonaco.KeyMod.CtrlCmd | mockMonaco.KeyMod.Shift | mockMonaco.KeyCode.Slash;
  assert.equal(defaultBlockKeybinding, expectedBlock);

  // 4. Test Remapping / Override Config
  const overrides = {
    [ShortcutAction.SqlToggleLineComment]: {
      binding: 'Ctrl + Shift + C',
    },
  };

  const remappedConfig = getEffectiveShortcutConfig(ShortcutAction.SqlToggleLineComment, overrides);
  assert.equal(remappedConfig.binding, 'Ctrl + Shift + C');
  assert.equal(remappedConfig.isDefault, false);

  const remappedKeybinding = shortcutBindingToMonacoKeybinding(remappedConfig.binding, mockMonaco);
  const expectedRemapped = mockMonaco.KeyMod.CtrlCmd | mockMonaco.KeyMod.Shift | mockMonaco.KeyCode.KeyC;
  assert.equal(remappedKeybinding, expectedRemapped);

  // A function key captured in Settings must register the corresponding SQL editor action.
  const action = ShortcutAction.SqlExecuteCurrent;
  const functionKeys = Object.fromEntries(Array.from({ length: 13 }, (_, i) => [`F${i + 1}`, 100 + i]));
  const monaco = { ...mockMonaco, KeyCode: functionKeys };
  for (let n = 1; n <= 12; n++) {
    const key = `F${n}`;
    assert.ok(isShortcutCaptureAllowed([key]));
    const binding = getEventShortcutBinding({ key, code: key } as KeyboardEvent);
    const config = getEffectiveShortcutConfig(action, { [action]: { binding } });
    assert.equal(shortcutBindingToMonacoKeybinding(config.binding, monaco), functionKeys[key], key);
  }
  const f8 = { key: 'F8', code: 'F8' };
  const ctrlF8 = getEventShortcutBinding({ ...f8, ctrlKey: true } as KeyboardEvent);
  const isMac = platformModifier === '⌘';
  const control = isMac ? monaco.KeyMod.WinCtrl : monaco.KeyMod.CtrlCmd;
  assert.equal(shortcutBindingToMonacoKeybinding(ctrlF8, monaco), control | functionKeys.F8);
  if (isMac) {
    const cmdF8 = getEventShortcutBinding({ ...f8, metaKey: true } as KeyboardEvent);
    const both = getEventShortcutBinding({ ...f8, metaKey: true, ctrlKey: true } as KeyboardEvent);
    assert.equal(shortcutBindingToMonacoKeybinding(cmdF8, monaco), monaco.KeyMod.CtrlCmd | functionKeys.F8);
    assert.equal(shortcutBindingToMonacoKeybinding(both, monaco), monaco.KeyMod.CtrlCmd | control | functionKeys.F8);
  }

  assert.equal(shortcutBindingToMonacoKeybinding('shift + f5', monaco), monaco.KeyMod.Shift | functionKeys.F5);
  assert.equal(isShortcutCaptureAllowed(['F13']), false);
  assert.equal(shortcutBindingToMonacoKeybinding('F13', monaco), null);
  assert.equal(shortcutBindingToMonacoKeybinding(null, monaco), null);

  console.log('All shortcut tests passed successfully!');
}

runShortcutTests().catch((err) => {
  console.error(err);
  process.exit(1);
});
