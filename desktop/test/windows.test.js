const test = require('node:test');
const assert = require('node:assert/strict');

const { isPointInBounds, isOutsideWindows, detachedBounds, otherWindowChoices } = require('../src/windows');

test('a point inside any visible window is not outside', () => {
  const windows = [
    { x: 0, y: 0, width: 1000, height: 700 },
    { x: 1100, y: 100, width: 900, height: 600 },
  ];
  assert.equal(isPointInBounds(windows[0], { x: 0, y: 0 }), true);
  assert.equal(isPointInBounds(windows[0], { x: 999, y: 699 }), true);
  assert.equal(isPointInBounds(windows[0], { x: 1000, y: 300 }), false);
  assert.equal(isOutsideWindows(windows, { x: 500, y: 300 }), false);
  assert.equal(isOutsideWindows(windows, { x: 1500, y: 400 }), false);
  assert.equal(isOutsideWindows(windows, { x: 1050, y: 400 }), true);
  assert.equal(isOutsideWindows(windows, { x: 500, y: 800 }), true);
});

test('a detached window centers horizontally on the cursor and stays inside the work area', () => {
  const workArea = { x: 0, y: 0, width: 1920, height: 1040 };
  const source = { x: 100, y: 100, width: 1200, height: 800 };

  assert.deepEqual(detachedBounds({ x: 960, y: 200 }, source, workArea), {
    x: 360,
    y: 182,
    width: 1200,
    height: 800,
  });

  // Near top-left corner: clamped to workArea origin.
  assert.deepEqual(detachedBounds({ x: 10, y: 5 }, source, workArea), {
    x: 0,
    y: 0,
    width: 1200,
    height: 800,
  });

  // Near bottom-right corner: clamped so the whole window fits on screen.
  assert.deepEqual(detachedBounds({ x: 1900, y: 1030 }, source, workArea), {
    x: 720,
    y: 240,
    width: 1200,
    height: 800,
  });

  // Tiny source or tiny display still respects minimum and display bounds.
  assert.deepEqual(detachedBounds({ x: 400, y: 300 }, { width: 500, height: 400 }, { x: 0, y: 0, width: 800, height: 550 }), {
    x: 0,
    y: 0,
    width: 800,
    height: 550,
  });
});

test('other window choices skip the current window, note tab counts, shorten long titles, and number duplicates', () => {
  const longTitle = 'A very long workspace page title that should be shortened cleanly for the popup menu';
  const choices = otherWindowChoices(
    [
      { id: 1, title: 'Current', tabCount: 2 },
      { id: 2, title: 'Chat', tabCount: 1 },
      { id: 3, title: 'Chat', tabCount: 1 },
      { id: 4, title: 'Issues', tabCount: 3 },
      { id: 5, title: longTitle, tabCount: 1 },
      { id: 6, title: '', tabCount: 1 },
    ],
    1,
  );
  assert.deepEqual(choices.map((item) => item.id), [2, 3, 4, 5, 6]);
  assert.equal(choices[0].label, 'Chat #1');
  assert.equal(choices[1].label, 'Chat #2');
  assert.equal(choices[2].label, 'Issues (3 tabs)');
  assert.equal(choices[3].label.length, 60);
  assert.ok(choices[3].label.endsWith('…'));
  assert.equal(choices[4].label, 'Orknux');
});
