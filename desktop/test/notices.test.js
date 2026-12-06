// What becomes a system notification, without Electron: `node --test test/` in desktop/docker.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { Notices, appUserModelId, noticeOf, pageOf, tabShowing, openOnScreen } = require('../src/notices');

/** A Notices whose clock is run by hand, and what it said. */
function harness({ seen = () => false, muted = () => false } = {}) {
  const said = [];
  const pending = [];
  const notices = new Notices({ show: (notice) => said.push(notice), seen, muted, timer: (run) => pending.push(run) });
  const tick = () => pending.splice(0).forEach((run) => run());
  return { notices, said, tick };
}

const ISSUE = { id: 'news:1', title: '#4 The build is red', body: 'alice assigned to you', url: 'http://127.0.0.1:8080/workspace/1/issues/4' };

test('one notice is said once, as it was sent', () => {
  const { notices, said, tick } = harness();
  assert.equal(notices.offer(ISSUE), true);
  tick();
  assert.deepEqual(said, [ISSUE]);
});

test('the same item from every tab, or from the same tab again, is said once', () => {
  const { notices, said, tick } = harness();
  notices.offer(ISSUE);
  notices.offer({ ...ISSUE });
  tick();
  notices.offer(ISSUE);
  tick();
  assert.equal(said.length, 1);
});

test('several within the window are one notification that counts them', () => {
  const { notices, said, tick } = harness();
  notices.offer(ISSUE);
  notices.offer({ id: 'news:2', title: 'A task finished', body: '', url: 'http://127.0.0.1:8080/workspace/1/tasks/9' });
  notices.offer({ id: 'chat:3', title: 'Gemma answered in Trip', body: '', url: 'http://127.0.0.1:8080/chat/3' });
  tick();
  assert.equal(said.length, 1);
  assert.equal(said[0].title, '3 new notifications');
  assert.match(said[0].body, /The build is red/);
  // Three pages have no one page to open.
  assert.equal(said[0].url, null);
});

test('a burst about one page still opens that page', () => {
  const { notices, said, tick } = harness();
  notices.offer(ISSUE);
  notices.offer({ ...ISSUE, id: 'news:2', title: 'new comment' });
  tick();
  assert.equal(said[0].title, '2 new notifications');
  assert.equal(said[0].url, ISSUE.url);
});

test('nothing for the page in front of somebody, nothing while muted', () => {
  const inFront = harness({ seen: (url) => url === ISSUE.url });
  inFront.notices.offer(ISSUE);
  inFront.tick();
  assert.deepEqual(inFront.said, []);
  const muted = harness({ muted: () => true });
  muted.notices.offer(ISSUE);
  muted.tick();
  assert.deepEqual(muted.said, []);
});

test('a page looked at while the burst gathered is dropped from it', () => {
  let looking = false;
  const { notices, said, tick } = harness({ seen: () => looking });
  notices.offer(ISSUE);
  looking = true;
  tick();
  assert.deepEqual(said, []);
});

test('what is not a notice is not said', () => {
  assert.equal(noticeOf(null), null);
  assert.equal(noticeOf({ id: 'x' }), null);
  assert.equal(noticeOf({ title: 'no id' }), null);
  assert.equal(noticeOf({ id: 'x', title: 'y'.repeat(500) }).title.length, 120);
  assert.equal(noticeOf({ id: 'x', title: 'y', url: 7 }).url, null);
});

test('a page is its path and query, whatever host it was reached at', () => {
  assert.equal(pageOf('http://127.0.0.1:8080/chat/3'), '/chat/3');
  assert.equal(pageOf('http://localhost:8080/chat/3/'), '/chat/3');
  assert.equal(pageOf('/workspace/1/issues/4?tab=comments'), '/workspace/1/issues/4?tab=comments');
});

test('a click goes to the tab already showing the page, in whichever window has it', () => {
  const tab = (url, more = {}) => ({ contents: { getURL: () => url }, ...more });
  const first = { win: 'first', list: [tab('http://127.0.0.1:8080/workflows'), tab('http://127.0.0.1:8080/chat/3', { splash: true })] };
  const second = { win: 'second', list: [tab('http://127.0.0.1:8080/workspace/1/issues/4')] };
  const found = tabShowing([first, second], ISSUE.url);
  assert.equal(found.tabs, second);
  assert.equal(found.tab, second.list[0]);
  // A splash is not the page, and nothing showing it means a new tab.
  assert.equal(tabShowing([first, second], 'http://127.0.0.1:8080/chat/3'), null);
});

test('the AppUserModelID is each package appId, or Windows shows nothing', () => {
  const appId = (file) => fs.readFileSync(path.join(__dirname, '..', file), 'utf8').match(/^appId:\s*(\S+)/m)[1];
  assert.equal(appUserModelId(false), appId('electron-builder.yml'));
  assert.equal(appUserModelId(true), appId('electron-builder-client.yml'));
});

/** A window as openOnScreen reads one: on screen or not, and the page each of its panes shows. */
function window_({ minimized = false, visible = true, showing = [] } = {}) {
  return {
    win: { isMinimized: () => minimized, isVisible: () => visible },
    workingPlaces: () => showing.map((url) => ({ contents: { getURL: () => url } })),
  };
}

const CHAT = 'http://127.0.0.1:8080/chat/7';

test('a chat open on screen is not announced, focused or not, in either half of a split', () => {
  assert.equal(openOnScreen([window_({ showing: [CHAT] })], CHAT), true);
  assert.equal(openOnScreen([window_({ showing: ['http://127.0.0.1:8080/chat/2'] }), window_({ showing: ['http://127.0.0.1:8080/workspace/1', CHAT] })], CHAT), true);
});

test('a chat in a tab nobody can see is still announced', () => {
  assert.equal(openOnScreen([window_({ showing: ['http://127.0.0.1:8080/chat/2'] })], CHAT), false);
  assert.equal(openOnScreen([window_({ minimized: true, showing: [CHAT] })], CHAT), false);
  assert.equal(openOnScreen([window_({ visible: false, showing: [CHAT] })], CHAT), false);
  assert.equal(openOnScreen([], CHAT), false);
});
