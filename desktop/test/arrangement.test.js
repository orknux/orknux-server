const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

const { Arrangement, placed, pageToKeep, isGettingIn } = require('../src/arrangement');
const { Layout } = require('../src/split');

const LEFT = { x: 0, y: 0, width: 1920, height: 1040 };
const RIGHT = { x: 1920, y: 0, width: 2560, height: 1400 };
const inside = (one, area) => one.x >= area.x && one.y >= area.y && one.x + one.width <= area.x + area.width && one.y + one.height <= area.y + area.height;

function kept() {
  return new Arrangement(fs.mkdtempSync(path.join(os.tmpdir(), 'orknux-windows-')));
}
const pane = (...pages) => ({ kind: 'pane', tabs: pages.map((page) => ({ page, title: page })), active: 0 });
const window = (layout, more = {}) => ({ x: 10, y: 20, width: 1200, height: 800, maximized: false, working: 0, layout, ...more });

test('a window opens where it was, on whichever screen that is', () => {
  assert.deepEqual(placed({ x: 100, y: 80, width: 1200, height: 800 }, [LEFT, RIGHT]), { x: 100, y: 80, width: 1200, height: 800 });
  assert.deepEqual(placed({ x: 2400, y: 200, width: 1600, height: 1000 }, [LEFT, RIGHT]), { x: 2400, y: 200, width: 1600, height: 1000 });
  // Across the two of them, and snapped to a side, where Windows hangs the borders off the screen.
  assert.deepEqual(placed({ x: 1500, y: 100, width: 1200, height: 800 }, [LEFT, RIGHT]), { x: 1500, y: 100, width: 1200, height: 800 });
  assert.deepEqual(placed({ x: -7, y: 0, width: 974, height: 1047 }, [LEFT]), { x: -7, y: 0, width: 974, height: 1047 });
  // A screen left of the main one has negative places.
  const west = { x: -1920, y: 0, width: 1920, height: 1040 };
  assert.deepEqual(placed({ x: -1800, y: 50, width: 1000, height: 700 }, [LEFT, west]), { x: -1800, y: 50, width: 1000, height: 700 });
});

test('a window of a screen that is gone, or smaller now, opens whole on one that is there', () => {
  const gone = placed({ x: 2400, y: 200, width: 1600, height: 1000 }, [LEFT]);
  assert.ok(inside(gone, LEFT), JSON.stringify(gone));
  assert.deepEqual([gone.width, gone.height], [1600, 1000]);
  const smaller = placed({ x: 2400, y: 200, width: 1900, height: 1100 }, [LEFT, { x: 1920, y: 0, width: 1280, height: 680 }]);
  assert.ok(inside(smaller, { x: 1920, y: 0, width: 1280, height: 680 }), JSON.stringify(smaller));
});

test('a page is kept from its slash on, and getting in is no place to go back to', () => {
  assert.equal(pageToKeep('http://192.168.0.5:8070/workspace/1/issues/4?tab=log#c2'), '/workspace/1/issues/4?tab=log#c2');
  assert.equal(pageToKeep('http://host/chat?open=batch-1'), '/chat');
  for (const url of ['http://host/login', 'http://host/login?next=%2Fchat', 'http://host/pair/K7P-4QX', 'file:///splash.html', 'blob:http://host/x', '', 'about:blank']) {
    assert.equal(pageToKeep(url), '/', url);
  }
});

test('a page about getting in is known as one', () => {
  assert.ok(isGettingIn('http://host/login?next=%2Fchat'));
  assert.ok(!isGettingIn('http://host/loginable'));
  assert.ok(!isGettingIn(''));
});

test('two windows, one of them split, are found again', () => {
  const layout = new Layout();
  layout.add('a', layout.root.id);
  layout.add('b', layout.root.id);
  layout.add('c', layout.root.id);
  layout.move('c', layout.root.id, 'right');
  layout.root.ratio = 0.3;
  layout.panes()[0].active = 'b';
  const split = layout.saved((id) => ({ page: `/${id}`, title: id }));

  const arrangement = kept();
  arrangement.write('http://host', 'alice', [window(split, { working: 2, maximized: true }), window(pane('/x'), { x: 2000 })]);
  const left = arrangement.read('http://host');
  assert.equal(left.user, 'alice');
  assert.equal(left.windows.length, 2);
  assert.deepEqual(left.windows[0], window(split, { working: 2, maximized: true }));
  assert.equal(left.windows[1].x, 2000);

  const again = new Layout();
  const made = again.rebuild(left.windows[0].layout);
  assert.deepEqual(made.map((one) => one.held.tabs.map((tab) => tab.page)), [['/a', '/b'], ['/c']]);
  assert.equal(made[0].held.active, 1);
  assert.equal(again.root.direction, 'row');
  assert.equal(again.root.ratio, 0.3);
  assert.equal(again.panes().length, 2);
});

test('another server is not given them, and nothing is given once they are forgotten', () => {
  const arrangement = kept();
  arrangement.write('http://host', 'alice', [window(pane('/x'))]);
  assert.equal(arrangement.read('http://other'), null);
  arrangement.forget();
  assert.equal(arrangement.read('http://host'), null);
});

test('a window with no tabs is not kept, and having none at all does not lose the last ones', () => {
  const arrangement = kept();
  arrangement.write('http://host', 'alice', [window(pane('/x')), window(null)]);
  assert.equal(arrangement.read('http://host').windows.length, 1);
  arrangement.write('http://host', 'alice', []);
  assert.equal(arrangement.read('http://host').windows.length, 1);
});

test('a file that is damaged or was edited does not stop a start, and cannot name another server', () => {
  const arrangement = kept();
  for (const text of ['', '{', 'null', '[]', '{"server":"http://host","user":"alice","windows":[null,{"layout":7}]}']) {
    fs.writeFileSync(arrangement.file, text);
    assert.equal(arrangement.read('http://host'), null, text);
  }
  arrangement.write('http://host', 'alice', [window({ kind: 'split', direction: 'up', ratio: 9, first: pane('//evil.example/x', '/ok'), second: pane('https://evil.example', '/\\evil.example') })]);
  assert.deepEqual(arrangement.read('http://host').windows[0].layout.tabs, [{ page: '/ok', title: '/ok' }]);
});
