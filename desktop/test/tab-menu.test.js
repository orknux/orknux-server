const test = require('node:test');
const assert = require('node:assert/strict');

const { tabMenuTemplate } = require('../src/tab-menu');

/** A tab whose page counts its reloads. */
function tab() {
  const counted = { reloads: 0 };
  return { counted, contents: { reloadIgnoringCache: () => (counted.reloads += 1) } };
}

test("a tab's right-click offers Refresh first, and it reloads that tab and no other", () => {
  const mine = tab();
  const other = tab();
  const items = tabMenuTemplate({ tab: mine, canRight: true, canBottom: true, split: () => {} });

  assert.equal(items[0].label, 'Refresh');
  assert.equal(items[1].type, 'separator');
  items[0].click();
  assert.equal(mine.counted.reloads, 1);
  assert.equal(other.counted.reloads, 0);
});

test('the splits are still offered after it, each only where the pane can be cut, and the extras last', () => {
  const split = [];
  const mine = tab();
  const items = tabMenuTemplate({
    tab: mine,
    canRight: true,
    canBottom: false,
    split: (which, side) => split.push([which, side]),
    extra: [{ type: 'separator' }, { label: 'Disconnect from server' }],
  });

  assert.deepEqual(items.map((item) => item.label ?? item.type), [
    'Refresh', 'separator', 'Split horizontally', 'Split vertically', 'separator', 'Disconnect from server',
  ]);
  assert.equal(items[2].enabled, true);
  assert.equal(items[3].enabled, false);
  items[2].click();
  assert.deepEqual(split, [[mine, 'right']]);
});

test('Move to new window is disabled when the tab is alone, and enabled with company', () => {
  const moved = [];
  const mine = tab();
  const alone = tabMenuTemplate({
    tab: mine,
    canRight: false,
    canBottom: false,
    split: () => {},
    canDetach: false,
    moveToNewWindow: (which) => moved.push(which),
  });
  assert.equal(alone[4].type, 'separator');
  assert.equal(alone[5].label, 'Move to new window');
  assert.equal(alone[5].enabled, false);

  const shared = tabMenuTemplate({
    tab: mine,
    canRight: true,
    canBottom: true,
    split: () => {},
    canDetach: true,
    moveToNewWindow: (which) => moved.push(which),
  });
  assert.equal(shared[5].enabled, true);
  shared[5].click();
  assert.deepEqual(moved, [mine]);
});

test('Move to window lists other open windows in a submenu and hands back the chosen id', () => {
  const moved = [];
  const mine = tab();
  const items = tabMenuTemplate({
    tab: mine,
    canRight: true,
    canBottom: true,
    split: () => {},
    canDetach: false,
    moveToNewWindow: () => {},
    otherWindows: [
      { id: 2, label: 'Sprint Board' },
      { id: 3, label: 'Chat (2 tabs)' },
    ],
    moveToWindow: (which, id) => moved.push([which, id]),
  });
  const menu = items.find((item) => item.label === 'Move to window');
  assert.ok(menu);
  assert.deepEqual(menu.submenu.map((entry) => entry.label), ['Sprint Board', 'Chat (2 tabs)']);
  menu.submenu[1].click();
  assert.deepEqual(moved, [[mine, 3]]);
});

test('Copy URL sits right after Refresh and copies the tab current http(s) URL', () => {
  const copied = [];
  let url = 'http://192.168.0.190:8070/workspace/1/issues/133';
  const mine = {
    splash: false,
    contents: {
      reloadIgnoringCache: () => {},
      getURL: () => url,
      isDestroyed: () => false,
    },
  };
  const items = tabMenuTemplate({
    tab: mine,
    canRight: true,
    canBottom: true,
    split: () => {},
    copyUrl: (value) => copied.push(value),
  });

  assert.deepEqual(items.map((item) => item.label ?? item.type), [
    'Refresh', 'Copy URL', 'separator', 'Split horizontally', 'Split vertically',
  ]);
  assert.equal(items[1].enabled, true);
  items[1].click();
  url = 'https://orknux.example/chat/group/1?message=1648';
  items[1].click();
  assert.deepEqual(copied, [
    'http://192.168.0.190:8070/workspace/1/issues/133',
    'https://orknux.example/chat/group/1?message=1648',
  ]);
});

test('Copy URL is disabled for splash, non-http(s), blank, or destroyed tabs', () => {
  const copied = [];
  const cases = [
    { splash: true, contents: { reloadIgnoringCache: () => {}, getURL: () => 'http://localhost:8080/', isDestroyed: () => false } },
    { splash: false, contents: { reloadIgnoringCache: () => {}, getURL: () => 'file:///app/splash.html', isDestroyed: () => false } },
    { splash: false, contents: { reloadIgnoringCache: () => {}, getURL: () => 'about:blank', isDestroyed: () => false } },
    { splash: false, contents: { reloadIgnoringCache: () => {}, getURL: () => '', isDestroyed: () => false } },
    { splash: false, contents: { reloadIgnoringCache: () => {}, getURL: () => 'http://localhost:8080/', isDestroyed: () => true } },
  ];

  for (const mine of cases) {
    const items = tabMenuTemplate({
      tab: mine,
      canRight: true,
      canBottom: true,
      split: () => {},
      copyUrl: (value) => copied.push(value),
    });
    const copyItem = items.find((item) => item.label === 'Copy URL');
    assert.ok(copyItem);
    assert.equal(copyItem.enabled, false);
    copyItem.click();
  }
  assert.deepEqual(copied, []);
});
