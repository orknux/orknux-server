// "Open in Orknux" without Electron: `node --test test/` in desktop/docker.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { pathToFileURL } = require('node:url');
const { Opened, filesOf, typeOf } = require('../src/opened');
const { entriesFor } = require('../src/open-with');

const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'opened-'));
const notes = path.join(dir, 'notes.md');
const report = path.join(dir, 'Q4 report.pdf');
fs.writeFileSync(notes, '# hello');
fs.writeFileSync(report, '%PDF-1.7');

test('the files on a command line are found, as paths and as file addresses', () => {
  const argv = ['/opt/Orknux/orknux', '--open', notes, pathToFileURL(report).href];
  assert.deepEqual(filesOf(argv, '/', 1), [notes, report]);
});

test('a plain start opens nothing: switches, folders, the web and what is not there are passed over', () => {
  const argv = ['orknux', '--no-sandbox', '--enable-features=X', dir, 'https://example.invalid/x', path.join(dir, 'gone.txt')];
  assert.deepEqual(filesOf(argv, '/', 1), []);
});

test('a relative path is read against the directory the start came from, and a file named twice is one', () => {
  assert.deepEqual(filesOf(['orknux', 'notes.md', notes], dir, 1), [notes]);
});

test('`electron .` skips the app directory as well as electron', () => {
  assert.deepEqual(filesOf(['electron', '.', notes], dir, 2), [notes]);
});

/** Timers the test moves by hand. */
function clock() {
  const pending = new Map();
  let serial = 0;
  return {
    setTimeout: (run) => {
      pending.set(++serial, run);
      return serial;
    },
    clearTimeout: (id) => pending.delete(id),
    fire: () => {
      const runs = [...pending.values()];
      pending.clear();
      runs.forEach((run) => run());
    },
  };
}

test("Explorer's one start per file is gathered into one batch, handed over once", () => {
  const timers = clock();
  const ready = [];
  const opened = new Opened({ ready: (id) => ready.push(id), timers });
  opened.add([notes]);
  opened.add([report]);
  opened.add([notes]);
  assert.equal(ready.length, 0);
  timers.fire();
  assert.equal(ready.length, 1);

  const taken = opened.take(ready[0]);
  assert.deepEqual(taken.files.map((file) => [file.name, file.type, file.bytes.toString()]), [
    ['notes.md', 'text/markdown', '# hello'],
    ['Q4 report.pdf', 'application/pdf', '%PDF-1.7'],
  ]);
  assert.deepEqual(taken.left, []);
  assert.equal(opened.take(ready[0]), null, 'a batch is given once');
  assert.equal(opened.take('made-up'), null);
});

test('a file gone before the page asks, and files past the most, are named as left out', () => {
  const timers = clock();
  const ready = [];
  const gone = path.join(dir, 'brief.txt');
  fs.writeFileSync(gone, 'x');
  const opened = new Opened({ ready: (id) => ready.push(id), timers, mostFiles: 2 });
  opened.add([gone, notes, report]);
  timers.fire();
  fs.unlinkSync(gone);
  const taken = opened.take(ready[0]);
  assert.deepEqual(taken.files.map((file) => file.name), ['notes.md']);
  assert.deepEqual(taken.left, [
    { name: 'brief.txt', reason: 'it is gone' },
    { name: 'Q4 report.pdf', reason: 'too many files at once' },
  ]);
});

test('a type is named from the extension, and an unknown one is bytes', () => {
  assert.equal(typeOf('a.PNG'), 'image/png');
  assert.equal(typeOf('a.xyz'), 'application/octet-stream');
});

test("Explorer's entry is per package, under the user's own classes, and starts the app with the file", () => {
  const exe = 'C:\\Users\\a\\AppData\\Local\\Programs\\Orknux\\Orknux.exe';
  const server = entriesFor({ client: false, exe });
  assert.deepEqual(server[0], ['add', 'HKCU\\Software\\Classes\\*\\shell\\ai.orknux.desktop', '/ve', '/d', 'Open in Orknux', '/f']);
  assert.deepEqual(server[2], ['add', 'HKCU\\Software\\Classes\\*\\shell\\ai.orknux.desktop\\command', '/ve', '/d', `"${exe}" --open "%1"`, '/f']);
  assert.equal(entriesFor({ client: true, exe })[0][4], 'Open in Orknux Client');
});

test("the uninstaller removes the entry by the same key the app writes", () => {
  const nsh = fs.readFileSync(path.join(__dirname, '..', 'build', 'installer.nsh'), 'utf8');
  assert.match(nsh, /DeleteRegKey HKCU "Software\\Classes\\\*\\shell\\\$\{APP_ID\}"/);
});
