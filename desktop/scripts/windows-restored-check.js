/*
 * The client itself, started over and over against a small server standing in for Orknux: the windows it had, their
 * places, panes and pages come back, only for the person they were left by, and after a crash too. What is decided
 * without a window is test/arrangement.test.js's.
 *
 *   docker run --rm --init --shm-size=1g -v "$PWD/desktop:/desktop" orknux-desktop-dev \
 *     xvfb-run -a -s "-screen 0 1920x1080x24" node scripts/windows-restored-check.js
 */
const path = require('node:path');

if (process.versions.electron === undefined) outside();
else inside();

function outside() {
  const { spawn } = require('node:child_process');
  const fs = require('node:fs');
  const http = require('node:http');
  const os = require('node:os');
  let failures = 0;
  const check = (what, ok, seen) => {
    if (!ok) failures += 1;
    console.log(`${ok ? 'PASS' : 'FAIL'}: ${what}${seen === undefined ? '' : ` (${JSON.stringify(seen)})`}`);
  };
  let asked = [];
  const site = http.createServer((request, response) => {
    const url = new URL(request.url, 'http://x');
    const user = /who=(\w+)/.exec(request.headers.cookie ?? '')?.[1];
    if (url.pathname === '/api/client/compatibility') {
      response.setHeader('Content-Type', 'application/json');
      return response.end(JSON.stringify({ product: 'orknux', compatible: true, server: '1.8.2', client: url.searchParams.get('client'), serverMajor: 1 }));
    }
    if (url.pathname === '/api/session') {
      response.statusCode = user ? 200 : 401;
      response.setHeader('Content-Type', 'application/json');
      return response.end(user ? JSON.stringify({ username: user, roles: [] }) : '{}');
    }
    if (url.pathname === '/login' && url.searchParams.has('as')) {
      const as = url.searchParams.get('as');
      response.writeHead(302, { Location: '/', 'Set-Cookie': as === '' ? 'who=; Path=/; Max-Age=0' : `who=${as}; Path=/; HttpOnly` });
      return response.end();
    }
    if (url.pathname !== '/favicon.ico') asked.push(url.pathname);
    response.setHeader('Content-Type', 'text/html');
    return response.end(`<title>page ${url.pathname}</title><h1>${url.pathname}</h1>`);
  });
  site.listen(0, '127.0.0.1', async () => {
    const address = `http://127.0.0.1:${site.address().port}`;
    const home = fs.mkdtempSync(path.join(os.tmpdir(), 'orknux-restored-'));
    const data = path.join(home, 'data');
    fs.mkdirSync(data, { recursive: true });
    require('../src/data').writeConnection(data, 'client', address);
    const electron = require('electron');
    const file = path.join(data, 'windows.json');
    /** One start of the app that does `step` and says what its windows were. */
    const run = (step) => new Promise((resolve) => {
      asked = [];
      let said = '';
      const child = spawn(electron, [__filename, '--no-sandbox', '--disable-gpu', `--user-data-dir=${home}/profile`], {
        env: { ...process.env, ORKNUX_DATA: data, STEP: step, ORKNUX_PACKAGE_UPDATE: 'false' }, stdio: ['ignore', 'pipe', 'pipe'],
      });
      child.stdout.on('data', (some) => { said += some; });
      child.stderr.on('data', (some) => { if (process.env.VERBOSE) process.stderr.write(some); });
      const late = setTimeout(() => child.kill('SIGKILL'), 45_000);
      child.on('exit', () => {
        clearTimeout(late);
        const line = said.split('\n').find((one) => one.startsWith('SAW '));
        resolve(line === undefined ? { windows: [], said } : JSON.parse(line.slice(4)));
      });
    });

    /** The panes and pages; a title may differ, as a page moved without a load keeps the last one's. */
    const pagesOf = (seen) => JSON.stringify(seen.windows.map((one) => one.layout), (key, value) => (key === 'title' ? undefined : value));

    const first = await run('arrange');
    check('a first start, signed out, has one window', first.atStart.length === 1, first.atStart);
    const again = await run('look');
    check('started again there are two windows', again.windows.length === 2, again.windows);
    check('each where it was and as large', JSON.stringify(again.windows.map((one) => one.bounds)) === JSON.stringify(first.windows.map((one) => one.bounds)), [first.windows.map((one) => one.bounds), again.windows.map((one) => one.bounds)]);
    check('with its tabs, on the pages they showed, cut as it was', pagesOf(again) === pagesOf(first), again.windows.map((one) => one.layout));
    check('and the window worked in last in front', again.windows.at(-1).front === true, again.windows.map((one) => one.front));
    check('a page behind another waits to be shown before it is loaded', !asked.includes('/behind') && asked.includes('/issues/4'), asked);

    const moved = JSON.parse(fs.readFileSync(file, 'utf8'));
    moved.windows[0].x = 6000;
    fs.writeFileSync(file, JSON.stringify(moved));
    const unplugged = await run('look');
    const { x, y, width, height } = unplugged.windows[0].bounds;
    check('a window of a monitor that is gone opens whole on this one', unplugged.windows.length === 2 && x >= 0 && y >= 0 && x + width <= 1920 && y + height <= 1080, unplugged.windows[0].bounds);

    await run('close-one');
    const one = await run('crash');
    check('a window closed while another is open is not opened again', one.windows.length === 1, one.windows.length);
    const crashed = await run('sign-out');
    check('after a crash, what was opened just before it is there', JSON.stringify(crashed.windows).includes('/just-before'), crashed.windows.map((each) => each.layout));

    const theirs = await run('sign-in-alice');
    check('signed out, a start shows none of the pages', theirs.atStart.length === 1 && !JSON.stringify(theirs.atStart).includes('/just-before'), theirs.atStart);
    check('they are there once the same person signs in', JSON.stringify(theirs.windows).includes('/just-before'), theirs.windows.map((each) => each.layout));
    await run('sign-out');
    const bob = await run('sign-in-bob');
    check('and not when somebody else does', bob.windows.length === 1 && !JSON.stringify(bob.windows).includes('/just-before'), bob.windows.map((each) => each.layout));
    check('whose own windows are what is kept from then on', JSON.parse(fs.readFileSync(file, 'utf8')).user === 'bob');
    console.log(failures === 0 ? 'ALL PASS' : `${failures} FAILED`);
    process.exit(failures === 0 ? 0 : 1);
  });
}

function inside() {
  const { app } = require('electron');
  const manifest = require('../package.json');
  manifest.orknux = { ...manifest.orknux, client: true };
  const { Tabs } = require('../src/tabs');
  const pause = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
  /** The app's own tabs by window: it keeps them to itself. */
  const all = new Map();
  const draw = Tabs.prototype.draw;
  Tabs.prototype.draw = function drawn() {
    all.set(this.win, this);
    return draw.call(this);
  };
  const windows = () => [...all].filter(([win]) => !win.isDestroyed());
  const seen = () => windows().map(([win, tabs]) => ({
    bounds: win.getNormalBounds(), front: win.isFocused(), layout: tabs.kept((url) => new URL(url).pathname),
  }));
  const until = async (what) => {
    for (let i = 0; i < 100; i += 1) {
      if (what()) return true;
      await pause(100);
    }
    return false;
  };
  require('../src/main');

  app.whenReady().then(async () => {
    await until(() => windows().length > 0);
    await pause(2_500);
    const result = { atStart: seen() };
    const step = process.env.STEP;
    const [, tabs] = windows()[0];
    const go = async (tab, to) => {
      await tab.contents.executeJavaScript(`location.href = ${JSON.stringify(to)}; 0`).catch(() => undefined);
      await pause(1_800);
    };
    const link = (tab, to, disposition) => tab.contents.executeJavaScript(`window.open(${JSON.stringify(to)}, '_blank'${disposition === 'new-window' ? ", 'width=950,height=650'" : ''}); 0`, true);
    if (step === 'arrange') {
      await go(tabs.active, '/login?as=alice');
      const base = tabs.active;
      await go(base, '/behind');
      await link(base, '/board', 'tab');
      await pause(800);
      // As the interface moves between its own pages: no load, a new address.
      await tabs.active.contents.executeJavaScript("history.pushState({}, '', '/issues/4'); 0");
      await link(base, '/chat/7', 'tab');
      await pause(800);
      tabs.split(tabs.active, 'right');
      tabs.layoutTree.root.ratio = 0.4;
      tabs.layout();
      tabs.win.setBounds({ x: 40, y: 60, width: 1300, height: 820 });
      await link(base, '/second', 'new-window');
      await pause(1_200);
      const [other] = windows().at(-1);
      other.setBounds({ x: 700, y: 200, width: 1000, height: 700 });
      other.focus();
      await pause(700);
    }
    if (step === 'close-one') {
      windows().at(-1)[0].close();
      await until(() => windows().length === 1);
      await pause(700);
    }
    if (step === 'crash') await link(tabs.active, '/just-before', 'tab');
    if (step === 'sign-out') result.windows = seen();
    if (step === 'sign-out') await go(tabs.active, '/login?as=');
    if (step.startsWith('sign-in-')) await go(tabs.active, `/login?as=${step.slice(8)}`);
    await pause(1_200);
    result.windows ??= seen();
    process.stdout.write(`SAW ${JSON.stringify(result)}\n`, () => {
      if (step === 'crash') process.kill(process.pid, 'SIGKILL');
      else app.quit();
    });
  });
}
