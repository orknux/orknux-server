/*
 * Orknux on one machine: the server on SQLite, in a window of its own.
 *
 * The same jar orknux-one runs, started by this process instead of by a
 * container, with its data in the user's profile instead of a volume. Nothing
 * here knows what the server does; it starts it, shows it, keeps it running
 * and stops it. See ../README.md for what is still to come.
 */
const { app, BrowserWindow, Menu, Notification, Tray, clipboard, dialog, nativeImage, net, screen, session, shell, webContents } = require('electron');
const fs = require('node:fs');
const path = require('node:path');

const { readSettings, writeConnection, prepare } = require('./data');
const { plainOrigin, needsRestart, permitted } = require('./permissions');
const { PROBE_MILLIS, addressesOf, isPlainText, judged } = require('./connect');
const { keepSignedIn } = require('./cookies');
const { Log } = require('./logs');
const { Server } = require('./server');
const { PackageUpdate, installKind, refusalFor } = require('./package-update');
const { Tabs } = require('./tabs');
const { addressOf, Notices, appUserModelId, tabShowing, pageOf, openOnScreen } = require('./notices');
const { Opened, filesOf } = require('./opened');
const { registerOpenWith } = require('./open-with');
const { MyGpt, library, present } = require('./my-gpt');
const { classify, linkMenu, shortcut, stepped, tabKeys, windowKeys, DEFAULT_TAB_KEYS, DEFAULT_WINDOW_KEYS } = require('./links');
const windowState = require('./window-state');
const { Arrangement, placed, pageToKeep, isGettingIn } = require('./arrangement');
const { isOutsideWindows, detachedBounds, otherWindowChoices: formatWindowChoices } = require('./windows');
const look = require('./look');
const manifest = require('../package.json');

/*
 * Whether a server jar the server installs - from Admin › Updates, an upload or
 * a URL - may run instead of the one shipped. Off in every package now: the
 * desktop app updates as a whole package (packageUpdates, below), and the
 * Windows app is to ship its server as a native image, which there is no jar to
 * swap for. Still a switch, so a build that wants the jar updates back sets
 * `orknux.selfUpdate` in the package metadata, and ORKNUX_SELF_UPDATE=false
 * switches it off from outside as the images do.
 */
const selfUpdate = manifest.orknux?.selfUpdate !== false && process.env.ORKNUX_SELF_UPDATE !== 'false';

/** Set to a directory, the app loads the interface, photographs it there and quits: what the smoke test drives. */
const smoke = process.env.ORKNUX_DESKTOP_SMOKE || null;

/*
 * Orknux Client or the server's own app, fixed when the package is built
 * (electron-builder-client.yml), as selfUpdate is: the client carries no runtime
 * and no jar, so there is nothing a setting could switch it to.
 */
const isClient = manifest.orknux?.client === true;
/** What every window and dialog is called: the client is its own app, and says so. */
const APP_NAME = isClient ? 'Orknux Client' : 'Orknux';

/*
 * Whether a newer package of this app may be downloaded and installed from the
 * Updates page (package-update.js) - how the desktop app is updated. Baked into
 * the package at build time: a store or a distribution updates the app itself,
 * and refuses one that replaces its own code underneath it, so their builds set
 * `orknux.packageUpdate` false (dist:*:store); ORKNUX_PACKAGE_UPDATE=false turns
 * it off on one machine.
 */
const packageUpdates = manifest.orknux?.packageUpdate !== false && process.env.ORKNUX_PACKAGE_UPDATE !== 'false';

// Apart from Chromium's own caches, which also live under userData.
const data = process.env.ORKNUX_DATA || path.join(app.getPath('userData'), 'data');
const resources = app.isPackaged ? process.resourcesPath : path.join(__dirname, '..', 'resources');
const java = path.join(resources, 'jre', 'bin', process.platform === 'win32' ? 'java.exe' : 'java');
const imageJar = path.join(resources, 'server', 'app.jar');

/**
 * Every window, in the order they were opened, each with its tabs. The first is
 * the one a start opens and the tray brings back; "Open link in new window"
 * adds the others.
 * @type {Map<BrowserWindow, Tabs>}
 */
const windows = new Map();
/** The windows' title, which every window shows: see server.onNetwork. */
let title = APP_NAME;
/** The next and previous tab and window keys, as the interface last said them; links.js has the defaults. */
let tabKeysChosen = { ...DEFAULT_TAB_KEYS, ...DEFAULT_WINDOW_KEYS };
/** The interface's address once the server answers: what a new tab opens. */
let home = null;
let tray = null;
let server = null;
let quitting = false;
let cookiesFlushed = false;
let log = null;
/** The server this app is connected to, by its origin, or null where it runs its own. */
let remote = null;
/** Whether that server is older than the compatibility question, and so draws no Disconnect in its user menu. */
let remoteTooOldForMenu = false;
/** A newer package of this app, as the Updates page shows it; see package-update.js. */
let packageUpdate = null;
/** The person's own Codex on this computer, answering their chats (my-gpt.js); null until the server is known, and where it did not come with this copy. */
let myGpt = null;
/** The windows as they were left, for the next start: arrangement.js. */
const arrangement = new Arrangement(data);
/** Who is signed in to the interface, or null while nobody is known to be. What is kept is kept for them. */
let person = null;
/** Windows left by somebody who is signed out now: opened if it is they who sign in, and let go of if it is not. */
let waitingFor = null;
/** Nothing is kept any more: the app is on its way out, and windows closing then are not windows closed. */
let keptLast = false;
let keeping = null;
let askingWho = null;
/** How long until a server that could not say who is signed in is asked again. */
const ASK_AGAIN_MILLIS = 10_000;
/** Active tab drag across windows: { source, tabId, dropped, cancelled, timer }. */
let activeDrag = null;

/*
 * Windows shows a notification only for an app it can name, and names it by the
 * AppUserModelID on its Start menu shortcut, which electron-builder writes as the
 * package's appId. Set to the same here, or every notification is dropped
 * without a word; notices.js holds both ids and a test reads them off the yml.
 */
if (process.platform === 'win32') app.setAppUserModelId(appUserModelId(isClient));

/*
 * The plain-http server this app is connected to, named as secure so that its pages have a microphone
 * (permissions.js). Read here because Chromium takes the switch only before the app is ready; a server chosen later
 * is what start() starts again for.
 */
const trusted = isClient ? plainOrigin(readSettings(data).server) : null;
if (trusted !== null) app.commandLine.appendSwitch('unsafely-treat-insecure-origin-as-secure', trusted);
/** Said on the command line by a start that is that second one, so there is never a third. */
const STARTED_AGAIN = '--orknux-started-again';

/** The tray's Mute notifications, kept beside the data so a restart keeps quiet too. */
const mutedFile = path.join(data, '.notifications-muted');
/** What a page asked to be said as a system notification; notices.js decides what is. */
const notices = new Notices({
  show: (notice) => say(notice),
  seen: (url) => inFront(url),
  muted: () => fs.existsSync(mutedFile),
});
/** Notifications on screen, held until they go: one let go of is collected, and its click with it. */
const showing = new Set();

/*
 * "Open in Orknux" from the file manager: the files on a start's command line,
 * gathered into one batch, become one new chat with them attached (opened.js).
 * `electron .` has the app's directory where a package has the first file.
 */
const argvSkip = app.isPackaged ? 1 : 2;
/** Batches complete before there is an interface to open them in; opened with it. */
const chatsWaiting = [];
const opened = new Opened({
  ready: (id) => {
    if (home === null || first() === null) {
      chatsWaiting.push(id);
      return;
    }
    const window = current();
    open(windows.get(window), chatAddress(home, id));
    show(window);
  },
});
opened.add(filesOf(process.argv, process.cwd(), argvSkip));

/** The chat page told to make a new chat from a batch of opened files. */
function chatAddress(base, id) {
  return `${base.replace(/\/+$/, '')}/chat?open=${encodeURIComponent(id)}`;
}

// One app, one server, one database: a second start brings the first one forward instead.
if (!app.requestSingleInstanceLock()) {
  app.quit();
} else {
  app.on('second-instance', (_event, argv, workingDirectory) => {
    const files = filesOf(argv, workingDirectory, argvSkip);
    if (files.length > 0) log?.note(`asked to open ${files.length} file(s): ${files.map((file) => path.basename(file)).join(', ')}`);
    // A file brings the window forward when its chat opens; a plain start does now.
    if (files.length > 0) opened.add(files);
    else show();
  });
  app.whenReady().then(start).catch((failure) => fatal('Orknux could not start', failure.message));
}

/** The window opened first that is still open, or null. */
function first() {
  return windows.keys().next().value ?? null;
}

/** The window somebody is looking at, which is where a dialog belongs; the first one otherwise. */
function current() {
  const focused = BrowserWindow.getFocusedWindow();
  return focused !== null && windows.has(focused) ? focused : first();
}

/** The port a page of ours is served on: the remote server's origin in the client, else the local server's. */
function ourPort() {
  return remote ?? (server === null ? null : server.port);
}

/** The tab a page is in, wherever it is. */
function tabOf(contents) {
  for (const tabs of windows.values()) {
    const tab = tabs.of(contents);
    if (tab !== null) return tab;
  }
  return null;
}

/** Brings a window forward - the one given, or the first - with a tab in it. Also a tray handler, which passes an event. */
function show(chosen) {
  const window = chosen instanceof BrowserWindow ? chosen : first();
  if (window === null) return;
  // Closing the last tab hid the window; it comes back with one.
  if (windows.get(window).list.length === 0) open(windows.get(window), home);
  if (window.isMinimized()) window.restore();
  window.show();
  window.focus();
}

/** What the windows are kept under: the server's address, or one word for the one this app runs, whose port changes. */
function keptUnder() {
  return remote ?? 'this computer';
}

/** Soon, and once for the many things that change together. */
function keepWindows() {
  if (keptLast) return;
  clearTimeout(keeping);
  keeping = setTimeout(keepWindowsNow, 400);
}

/** The window worked in last goes last, so that it is opened last and ends in front. */
function keepWindowsNow() {
  clearTimeout(keeping);
  if (keptLast || home === null || person === null || waitingFor !== null) return;
  // A session that ended sends its pages to the sign-in screen: where they were before that is what is worth having.
  if ([...windows.values()].some((tabs) => tabs.list.some((tab) => isGettingIn(addressOf(tab))))) return;
  const open = [...windows].filter(([window]) => !window.isDestroyed()).sort(([a], [b]) => (a.workedIn ?? 0) - (b.workedIn ?? 0));
  arrangement.write(keptUnder(), person, open.map(([window, tabs]) => ({
    ...window.getNormalBounds(),
    maximized: window.isMaximized(),
    ...tabs.kept(pageToKeep),
  })));
}

/** Kept a last time, before the windows start to go. */
function keepWindowsForGood() {
  keepWindowsNow();
  keptLast = true;
}

/** Who the server says is signed in here, null for nobody, and undefined where it could not be asked. */
async function whoIsIn() {
  try {
    const answer = await session.defaultSession.fetch(new URL('/api/session', home).href, { signal: AbortSignal.timeout(PROBE_MILLIS) });
    if (answer.status === 200) return (await answer.json()).username ?? null;
    return answer.status === 401 ? null : undefined;
  } catch {
    return undefined;
  }
}

/**
 * Opens the windows as they were left: the first of them in `into`, a window that shows nothing of anybody's yet,
 * and each of the others in one of its own.
 */
function reopen(left, into) {
  const main = screen.getPrimaryDisplay();
  const areas = [main, ...screen.getAllDisplays().filter((one) => one.id !== main.id)].map((one) => one.workArea);
  const address = (page) => new URL(page, home).href;
  let last = null;
  left.windows.forEach((held, index) => {
    const bounds = placed(held, areas);
    const window = index === 0 && into !== null ? into : createWindow(null, { bounds, held, address });
    if (window === into) {
      if (window.isMaximized()) window.unmaximize();
      windows.get(window).restore(held, address);
    }
    // Said again once it is there: made on a screen of another scale than the main one, a window gets the wrong size.
    window.setBounds(bounds);
    if (held.maximized) window.maximize();
    last = window;
  });
  if (last !== null) last.focus();
  log.note(`opened ${left.windows.length} window(s) as they were left`);
}

/** Whoever is signed in has changed, or may have: a session cookie came or went. */
async function lookWhoIsIn() {
  const answered = await whoIsIn();
  if (answered === undefined) {
    // Restarting, or the network is away.
    askAgainWhoIsIn(ASK_AGAIN_MILLIS);
    return;
  }
  person = answered;
  if (person === null) return;
  const left = waitingFor;
  waitingFor = null;
  const [only, ...others] = windows.keys();
  // Theirs, and nothing arranged since that opening them would take away.
  if (left !== null && left.user === person && only !== undefined && others.length === 0 && windows.get(only).list.length === 1) reopen(left, only);
  keepWindows();
}

/** Asked {@link lookWhoIsIn} in a while, once for the cookies that change together. */
function askAgainWhoIsIn(millis) {
  clearTimeout(askingWho);
  askingWho = setTimeout(lookWhoIsIn, millis);
}

function watchWhoIsIn() {
  const host = new URL(home).hostname;
  session.defaultSession.cookies.on('changed', (_event, cookie) => {
    if (cookie.domain.replace(/^\./, '') !== host) return;
    // Nothing is kept until it is known whose it would be.
    person = null;
    askAgainWhoIsIn(500);
  });
}

/** What was left for the person signed in, or null; kept for later where nobody is. Asked once the server answers. */
async function leftBefore() {
  const answered = await whoIsIn();
  person = answered ?? null;
  const left = arrangement.read(keptUnder());
  watchWhoIsIn();
  if (answered === undefined) askAgainWhoIsIn(ASK_AGAIN_MILLIS);
  if (left === null || left.user === person) return left;
  if (person === null) waitingFor = left;
  return null;
}

async function start() {
  Menu.setApplicationMenu(null);
  session.defaultSession.setPermissionCheckHandler((wc, permission, origin, details) =>
    permitted(permission, origin || wc?.getURL(), ourPort(), [details?.mediaType]));
  session.defaultSession.setPermissionRequestHandler((wc, permission, answer, details) =>
    answer(permitted(permission, details?.requestingUrl || wc?.getURL(), ourPort(), details?.mediaTypes)));
  fs.mkdirSync(data, { recursive: true });
  log = new Log(path.join(data, 'logs'));
  log.note(`Orknux desktop ${app.getVersion()} starting; data at ${data}; jar updates ${selfUpdate ? 'on' : 'off'}, package updates ${packageUpdates ? 'on' : 'off'}`);

  packageUpdate = makePackageUpdate();

  const settings = readSettings(data);
  if (isClient) {
    remote = await connection(settings);
    if (needsRestart(remote, trusted, process.argv.includes(STARTED_AGAIN))) {
      // The address that answered, which is not always the one typed: the next start has to name this one.
      writeConnection(data, 'client', remote);
      log.note(`starting again so that ${remote} has a microphone`);
      app.relaunch({ args: process.argv.slice(1).concat(STARTED_AGAIN) });
      quit();
      return;
    }
    home = remote;
    title = `${APP_NAME} — ${new URL(remote).host}`;
    keepSignedIn(session.defaultSession, remote);
    startMyGpt();
    const left = await leftBefore();
    if (left !== null) reopen(left, null);
    else createWindow(chatsWaiting.length > 0 ? chatAddress(remote, chatsWaiting.shift()) : remote);
    chatsWaiting.splice(0).forEach((id) => open(windows.get(current()), chatAddress(remote, id)));
    registerOpenWith({ client: true, log, packaged: app.isPackaged });
    watchDownloads();
    createTray();
    log.note(`connected to ${remote}`);
    return;
  }

  const prepared = prepare(data, settings);
  prepared.said.forEach((line) => log.note(line));
  prepared.loud.forEach((line) => log.note(`WARNING ${line}`));

  createWindow(null);
  watchDownloads();
  createTray();

  if (prepared.loud.length > 0) {
    await dialog.showMessageBox(current(), { type: 'warning', title: APP_NAME, message: 'Read this before going on', detail: prepared.loud.join('\n\n') });
  }
  if (!fs.existsSync(java) || !fs.existsSync(imageJar)) {
    fatal('Orknux is incomplete', `The bundled runtime or server is missing:\n${java}\n${imageJar}`);
    return;
  }

  server = new Server({ java, imageJar, selfUpdate, log });
  // What a restart the server asked for starts with: desktop.json read again, in case Network access changed it.
  server.reconfigure = () => {
    const next = readSettings(data);
    const again = prepare(data, next);
    again.said.forEach((line) => log.note(line));
    return { prepared: again, network: next.network };
  };
  server.onNetwork = (network) => {
    title = network === 'exposed' ? 'Orknux — open to the network' : 'Orknux';
    windows.forEach((_tabs, window) => window.isDestroyed() || window.setTitle(title));
  };
  server.onExit = (code) => {
    if (quitting) return;
    unexpected(`The server stopped with exit code ${code}.`);
  };

  let url;
  try {
    url = await server.start({ data, prepared, network: settings.network });
  } catch (failure) {
    if (!quitting) unexpected(failure.message);
    return;
  }
  log.note(`the server answers at ${url}`);
  if (prepared.admin?.first) {
    dialog.showMessageBox(current(), {
      type: 'info',
      title: APP_NAME,
      message: 'Orknux is open to the network, and everybody signs in',
      detail:
        `Sign in with\n\n    username   ${prepared.admin.username}\n    password   ${prepared.admin.password}\n\n` +
        `This was generated for this installation and is kept at ${path.join(data, 'admin-password')}. ` +
        'Change it under the account itself, then delete that file.',
    });
  }
  home = url;
  startMyGpt();
  registerOpenWith({ client: false, log, packaged: app.isPackaged });
  const left = await leftBefore();
  if (left !== null && first() !== null) {
    reopen(left, first());
    chatsWaiting.splice(0).forEach((id) => open(windows.get(current()), chatAddress(url, id)));
    if (smoke !== null) photograph();
    return;
  }
  // Files opened while the server started: the first batch's chat is what the splash becomes.
  const landing = chatsWaiting.length > 0 ? chatAddress(url, chatsWaiting.shift()) : url;
  // The splash's tab becomes the interface's - or a new one, if that was closed while the server started.
  const splash = [...windows.values()].flatMap((tabs) => tabs.list).find((tab) => tab.splash);
  if (splash) {
    splash.splash = false;
    await splash.contents.loadURL(landing);
  } else if (first() !== null) {
    open(windows.get(first()), landing);
  }
  if (first() !== null) chatsWaiting.splice(0).forEach((id) => open(windows.get(first()), chatAddress(url, id)));
  if (smoke !== null) photograph();
}

/** What an address answers to one question: its status and JSON, or null for a body that is not JSON. */
async function asked(address) {
  const answer = await net.fetch(address, { signal: AbortSignal.timeout(PROBE_MILLIS), bypassCustomProtocolHandlers: true });
  let json = null;
  try {
    json = await answer.json();
  } catch {
    // Something that answers in anything else is not a server of ours; judged says so.
  }
  return { status: answer.status, json, url: answer.url };
}

/**
 * Tries what somebody typed: the address it ended up at where one worked, or why
 * none did. A redirect is followed and the address it lands on is the one kept,
 * since http to https is what most servers answer.
 */
async function probe(typed) {
  const parsed = addressesOf(typed);
  if (parsed.wrong) return { why: parsed.wrong };
  const failures = [];
  for (const address of parsed.tries) {
    try {
      const question = await asked(`${address}/api/client/compatibility?client=${encodeURIComponent(app.getVersion())}&kind=desktop`);
      const method = question.status === 200 ? null : await asked(`${address}/api/auth/method`);
      const verdict = judged(app.getVersion(), question, method);
      // Refused by a server that was asked is an answer, and trying another address will not change it.
      if (!verdict.ok) return { why: verdict.why };
      // Electron's fetch may not say where a redirect landed; then it is the address asked.
      remoteTooOldForMenu = verdict.server === null;
      const landed = question.url ? new URL(question.url).origin : address;
      return { address: landed, plain: isPlainText(landed), version: verdict.server };
    } catch (cause) {
      failures.push(String(cause?.cause?.code ?? cause?.message ?? cause));
    }
  }
  log.note(`could not reach ${typed}: ${failures.join('; ')}`);
  // Any of them: an https that was refused over its certificate matters more than the http that then found nothing.
  const said = failures.join(' ');
  return {
    why: /CERT|SSL|TLS/i.test(said)
      ? 'That server\'s certificate is not one this computer trusts, so it was not contacted.'
      : 'Nothing answered at that address. Check it, and that the server is running.',
  };
}

/**
 * The server to show: the remembered one if it answers, or whichever is typed.
 *
 * One that does not answer, or no longer goes with this version, comes back to
 * the window with the reason, as it may be down for a minute and is still the one
 * meant. Disconnecting is what forgets to go straight there.
 */
async function connection(settings) {
  let said = null;
  if (settings.mode === 'client' && settings.server) {
    const reached = await probe(settings.server);
    if (reached.address) return reached.address;
    said = reached.why;
  }
  return askWhere(settings.server, said);
}

/** The window that asks. Closing it leaves, as there is nothing behind it. */
function askWhere(server, said) {
  return new Promise((resolve) => {
    const asking = new BrowserWindow({
      width: 520,
      height: 480,
      resizable: false,
      title: APP_NAME,
      backgroundColor: '#09090b',
      icon: trayImage(),
      webPreferences: { contextIsolation: true, nodeIntegration: false, sandbox: true, preload: path.join(__dirname, 'connect-preload.js') },
    });
    let chosen = false;
    const talk = asking.webContents.ipc;
    talk.handle('connect:start', () => ({ server, said, version: app.getVersion() }));
    talk.handle('connect:try', async (_event, typed, plainAccepted) => {
      const reached = await probe(typed);
      if (reached.why) return { why: reached.why };
      if (reached.plain && !plainAccepted) return { warn: reached.address };
      chosen = true;
      writeConnection(data, 'client', reached.address);
      resolve(reached.address);
      asking.close();
      return {};
    });
    asking.on('closed', () => {
      if (!chosen) quit();
    });
    asking.loadFile(path.join(__dirname, 'connect.html'));
  });
}

/**
 * Back to the question of which server. Starting again rather than rearranging a
 * running app, as every tab holds a page of the server being left.
 */
async function disconnect() {
  const { response } = await dialog.showMessageBox(current() ?? undefined, {
    type: 'question',
    title: APP_NAME,
    message: `Disconnect from ${new URL(remote).host}?`,
    detail: 'Orknux starts again and asks which server to connect to. Anything not saved in an open tab is lost.',
    buttons: ['Disconnect', 'Cancel'],
    defaultId: 1,
    cancelId: 1,
  });
  if (response !== 0) return;
  // Signed out as well as away, so what is left here is not a way in. The server being gone is no reason to stay.
  await session.defaultSession.fetch(`${remote}/api/session`, { method: 'DELETE', headers: { Origin: remote }, signal: AbortSignal.timeout(PROBE_MILLIS) }).catch(() => undefined);
  await session.defaultSession.clearStorageData({ origin: remote, storages: ['cookies'] }).catch(() => undefined);
  writeConnection(data, 'ask', remote);
  // Signed out and away: what was open here is nobody's to find.
  arrangement.forget();
  keptLast = true;
  app.relaunch();
  quit();
}

/**
 * What every page of the interface runs with, in every tab. The preload is
 * page-preload.js: the tab keys, and nothing else.
 */
const PAGE_PREFERENCES = { contextIsolation: true, nodeIntegration: false, sandbox: true, preload: path.join(__dirname, 'page-preload.js') };

/** A tab on the interface, or on the splash while there is no interface yet, among the tabs given. */
function open(tabs, url, more = {}) {
  if (url !== null) return tabs.open({ url, ...more });
  const tab = tabs.open({ file: path.join(__dirname, 'splash.html'), query: look.remembered(data), ...more });
  tab.splash = true;
  return tab;
}

/**
 * Where links from a tab go, the same on Windows and Linux.
 *
 * The app's own pages stay in the app; anything else is the web, and opens
 * where the web is read - a GitHub issue opening inside the app is a page with
 * no address bar and no way back. What links.js refuses is said rather than
 * dropped: a link that does nothing reads as a broken app.
 *
 * A link the page opens "in a new tab" - an open-definition icon, Add a model,
 * Ctrl+click, the middle button - opens in a tab beside it, and behind it for
 * Ctrl+click and the middle button, as a browser does. Loading it in place
 * threw away whatever the page had not saved, which is exactly why the page
 * asked for a new tab. Shift+click asks for a new window, and gets one of this
 * app's.
 */
function wire(tab, tabs) {
  const contents = tab.contents;
  const port = ourPort;
  // Always follow the tab's current window, so a tab moved between windows stays wired to it.
  const host = () => tab.tabs;
  // A tab that never showed a page and was sent elsewhere at once would stay empty.
  tab.leaveIfEmpty = () => {
    const owner = host();
    if (owner !== null && !tab.committed) owner.close(tab);
  };

  contents.setWindowOpenHandler(({ url, disposition }) => {
    const link = classify(url, port());
    const owner = host();
    if (link.kind === 'ours' && disposition === 'new-window' && !link.url.startsWith('blob:')) openWindow(link.url);
    else if (link.kind === 'ours' && owner !== null) open(owner, link.url, { after: tab, activate: disposition !== 'background-tab' });
    else follow(link);
    return { action: 'deny' };
  });
  /*
   * Ours at its own address loads in place; ours at localhost is loaded again
   * at 127.0.0.1 (links.js says why). Anything else is not loaded here at all -
   * a file: address included, which is what a file dropped where the page did
   * not take it becomes, and which would replace Orknux with the picture.
   */
  const steer = (event, url, redirected = false) => {
    const link = classify(url, port());
    if (link.kind === 'ours' && !link.moved) {
      tab.signingIn = false;
      return;
    }
    /*
     * Signing in with a provider: the server sends this page to it, and it has to
     * come back here with the session. Out in the browser it would arrive there
     * instead. Only ever begun by the server's own redirect, and for the web alone.
     */
    if (remote !== null && link.kind === 'outside' && /^https?:/.test(link.url) && (redirected || tab.signingIn)) {
      tab.signingIn = true;
      return;
    }
    event.preventDefault();
    if (link.kind === 'ours') {
      contents.loadURL(link.url);
    } else {
      follow(link);
      tab.leaveIfEmpty();
    }
  };
  // The event's own url and isMainFrame: the positional arguments after it are deprecated.
  contents.on('will-navigate', (event) => steer(event, event.url));
  // The server redirecting a page of ours elsewhere is a link like any other; a frame inside the page is the page's business.
  contents.on('will-redirect', (event) => {
    if (event.isMainFrame) steer(event, event.url, true);
  });
  /*
   * A page with unsaved work - the workflow editor, a form - asks before it is
   * left. Electron does not ask on its behalf: it quietly cancels, so a link, a
   * tab's close or the window's stayed where it was with nothing said.
   */
  contents.on('will-prevent-unload', (event) => {
    const parent = host()?.win ?? tabs.win;
    const choice = dialog.showMessageBoxSync(parent, {
      type: 'question',
      title: APP_NAME,
      message: 'Leave this page?',
      detail: 'Changes you made may not be saved.',
      buttons: ['Leave', 'Stay'],
      defaultId: 1,
      cancelId: 1,
    });
    if (choice === 0) event.preventDefault();
  });
  contents.on('before-input-event', (event, input) => {
    // Recording a shortcut on Preferences: every key is the page's, the tab keys included, or they could never be chosen.
    const owner = host();
    if (owner !== null && !tab.recording) keys(owner, event, input);
  });
  contents.on('context-menu', (_event, params) => {
    const owner = host();
    if (owner !== null) contextMenu(owner, tab, params, contents);
  });
  /*
   * What page-preload.js passes on. From a page of ours only: a tab never shows
   * anything else (steer), and this says so rather than assumes it.
   */
  const fromUs = () => classify(contents.getURL(), port()).kind === 'ours';
  contents.ipc.on('desktop:tab-shortcuts', (_event, next, previous) => {
    if (fromUs()) tabKeysChosen = { ...tabKeysChosen, ...tabKeys(next, previous) };
  });
  contents.ipc.on('desktop:window-shortcuts', (_event, next, previous) => {
    if (fromUs()) tabKeysChosen = { ...tabKeysChosen, ...windowKeys(next, previous) };
  });
  contents.ipc.on('desktop:app-version', (event) => {
    event.returnValue = app.getVersion();
  });
  contents.ipc.on('desktop:connected-server', (event) => {
    event.returnValue = remote !== null && fromUs() ? remote : null;
  });
  contents.ipc.on('desktop:server-without-menu', (event) => {
    event.returnValue = remote !== null && remoteTooOldForMenu && fromUs() ? remote : null;
  });
  contents.ipc.on('desktop:disconnect', () => {
    if (remote !== null && fromUs()) disconnect();
  });
  // A newer package of this app: where it stands, asking the feed, and download-then-install. See package-update.js.
  contents.ipc.on('desktop:package-update', (event) => {
    event.returnValue = fromUs() && packageUpdate !== null ? packageUpdate.state : null;
  });
  contents.ipc.on('desktop:package-update-check', () => {
    if (fromUs()) packageUpdate?.check();
  });
  contents.ipc.on('desktop:package-update-install', () => {
    if (fromUs()) packageUpdate?.install();
  });
  // My GPT, for Preferences: each answers the state after it, and a refusal reaches the page as the error it is.
  contents.ipc.on('desktop:has-my-gpt', (event) => {
    event.returnValue = fromUs() && myGpt !== null;
  });
  contents.ipc.handle('desktop:my-gpt', (_event, what, given) => {
    if (!fromUs() || myGpt === null) return null;
    switch (what) {
      case 'state': return myGpt.look();
      case 'connect': return myGpt.connect(given);
      case 'disconnect': return myGpt.disconnect();
      case 'choose-folder': return myGpt.chooseFolder();
      case 'sign-in': return myGpt.signIn();
      case 'sign-out': return myGpt.signOut();
      case 'set': return myGpt.set(given);
      default: return null;
    }
  });
  /*
   * Something new for the person, which the interface found and this says - in
   * the system's own notifications, once, and never for the page in front of
   * them. The address is the page's to name and this app's to check: a page of
   * ours or none, read against the page it came from.
   */
  /*
   * The files of an "Open in Orknux" batch, to a page of ours that names it:
   * read now, handed over once (opened.js). Bytes cross as a Uint8Array.
   */
  contents.ipc.handle('desktop:opened-files', (_event, id) => (fromUs() && typeof id === 'string' ? opened.take(id) : null));
  contents.ipc.on('desktop:notify', (_event, sent) => {
    if (!fromUs() || sent === null || typeof sent !== 'object') return;
    let url = null;
    if (typeof sent.url === 'string' && sent.url !== '') {
      try {
        const link = classify(new URL(sent.url, contents.getURL()).href, port());
        if (link.kind === 'ours') url = link.url;
      } catch {
        url = null;
      }
    }
    notices.offer({ ...sent, url });
  });
  contents.ipc.on('desktop:recording-keys', (_event, on) => {
    tab.recording = fromUs() && on === true;
  });
  // A page that leaves while recording cannot say it stopped.
  contents.on('did-navigate', () => {
    tab.recording = false;
  });
  // The colours this page is drawn in, for the next start's splash; again on moving within it, which is how leaving Preferences after a Save looks.
  const remember = () => {
    if (!tab.splash) look.capture(contents, data);
  };
  contents.on('did-finish-load', remember);
  contents.on('did-navigate-in-page', remember);
}

/** My GPT's bridge, on the server this app shows, going on where the last start left it. */
function startMyGpt() {
  const from = library(app.isPackaged, process.resourcesPath);
  if (myGpt !== null || !present(from)) return;
  try {
    myGpt = new MyGpt({
      from,
      dir: path.join(data, 'my-gpt'),
      server: () => (home === null ? null : home.replace(/\/+$/, '')),
      askFolder: askMyGptFolder,
      browse: (url) => shell.openExternal(url),
      // Electron's own: the proxy and the certificates this machine trusts, as the windows have. Without the window's session.
      fetch: (url, options) => net.fetch(String(url), { ...options, credentials: 'omit' }),
      log: (line) => log.note(`my gpt: ${line}`),
    });
  } catch (failure) {
    log.note(`My GPT is not available: ${failure.message}`);
    return;
  }
  myGpt.on('state', (state) => {
    for (const tabs of windows.values()) for (const tab of tabs.list) if (!tab.contents.isDestroyed()) tab.contents.send('desktop:my-gpt-state', state);
  });
  myGpt.resume();
}

/** The folder Codex is to work in, asked in the app's own words: a page cannot answer for the person. */
async function askMyGptFolder(server) {
  const { response } = await dialog.showMessageBox(current(), {
    type: 'question',
    title: APP_NAME,
    message: 'Let Codex on this computer answer your chats?',
    detail: `Messages you send to My GPT on ${new URL(server).host} go to the Codex installed here, signed in as you. Choose the folder it may work in.`,
    buttons: ['Choose folder…', 'Cancel'],
    defaultId: 0,
    cancelId: 1,
  });
  if (response !== 0) return null;
  const chosen = await dialog.showOpenDialog(current(), { title: 'The folder Codex works in', properties: ['openDirectory', 'createDirectory'] });
  return chosen.canceled ? null : chosen.filePaths[0] ?? null;
}

/**
 * The package update, made once: refused in words where this copy cannot
 * update itself, and the updater loaded only where it can, so a store build
 * never so much as reads the feed. Every page of ours is told when it moves.
 */
function makePackageUpdate() {
  const kind = installKind({
    platform: process.platform,
    packaged: app.isPackaged,
    execPath: process.execPath,
    resourcesPath: process.resourcesPath,
    productName: app.getName(),
    env: process.env,
  });
  const refusal = refusalFor(kind, packageUpdates);
  log.note(`package updates: ${kind} install, ${refusal === null ? 'on' : `off (${refusal})`}`);
  const made = new PackageUpdate({
    updater: refusal === null ? require('electron-updater').autoUpdater : null,
    current: app.getVersion(),
    refusal,
    client: isClient,
    beforeInstall: async () => {
      // Stopped and waited for here, so before-quit has nothing left to stop.
      if (server !== null && server.child !== null) await server.stop();
      server = null;
    },
    note: (line) => log?.note(line),
  });
  made.onChange((state) => {
    for (const contents of webContents.getAllWebContents()) {
      if (!contents.isDestroyed() && classify(contents.getURL(), ourPort()).kind === 'ours') {
        contents.send('desktop:package-update-state', state);
      }
    }
  });
  return made;
}

/** A link that is not a page of ours: to the operating system, or said why not. */
function follow(link) {
  if (link.kind === 'outside') {
    // On Linux this is xdg-open, and a desktop with no browser or mail program set fails here, not in silence.
    shell.openExternal(link.url).catch((failure) => {
      log?.note(`could not open ${link.url}: ${failure.message}`);
      tell('This link could not be opened', link.url, failure.message);
    });
  } else if (link.kind === 'refused') {
    log?.note(`refused to open ${link.url}`);
    tell(link.scheme ? `Orknux does not open ${link.scheme} links` : 'This is not a link Orknux can open', link.url,
      'Only web, mail and phone links open from here.');
  }
}

/** Says a link was not opened, with the link to copy: somebody may still want it elsewhere. */
function tell(message, url, why) {
  dialog.showMessageBox(current(), {
    type: 'warning', title: APP_NAME, message, detail: `${url}\n\n${why}`, buttons: ['Copy link', 'Close'], defaultId: 1, cancelId: 1,
  }).then(({ response }) => {
    if (response === 0) clipboard.writeText(url);
  });
}

/** The tab keys, in a tab and in the strip alike, for the window they were pressed in. */
function keys(tabs, event, input) {
  const asked = shortcut(input, tabKeysChosen);
  if (asked === null) return;
  if (asked === 'next-window' || asked === 'previous-window') {
    // With nowhere to go the keys stay the page's: Alt and an arrow is also back and forward.
    if (stepWindow(tabs, asked === 'next-window' ? 1 : -1)) event.preventDefault();
    return;
  }
  event.preventDefault();
  if (asked === 'new') tabs.openHome();
  else if (asked === 'new-window') {
    if (home !== null) openWindow(home);
  }
  else if (asked === 'close') tabs.close(tabs.active);
  else if (asked === 'next') tabs.step(1);
  else if (asked === 'previous') tabs.step(-1);
}

/**
 * Moves to the next or previous pane, and on through the panes of the app's other
 * windows in the order they were opened: a split and a second window are the same
 * thing to somebody who wants to be in the other one. Says whether there was one.
 */
function stepWindow(tabs, by) {
  const stops = [...windows.values()].filter((one) => one.win.isVisible()).flatMap((one) => one.workingPlaces().map((tab) => ({ tabs: one, tab })));
  if (stops.length < 2) return false;
  const here = stops.findIndex((stop) => stop.tab === tabs.active);
  const there = stops[stepped(here, by, stops.length)];
  if (there.tabs !== tabs) {
    there.tabs.win.show();
    there.tabs.win.focus();
  }
  there.tabs.select(there.tab);
  return true;
}

/*
 * Right-click. Electron draws no menu of its own, so without this a link could
 * not be copied or opened beside the page, a field had no Paste, and a picture -
 * a diagram an agent drew - could not be saved or copied at all. What a link
 * offers is links.js's linkMenu.
 */
function contextMenu(tabs, tab, params, contents) {
  const items = [];
  if (params.mediaType === 'image' && params.srcURL) {
    // Through the same Save dialog as any download; see watchDownloads.
    items.push({ label: 'Save image as…', click: () => contents.downloadURL(params.srcURL) });
    items.push({ label: 'Copy image', click: () => contents.copyImageAt(params.x, params.y) });
    items.push({ label: 'Copy image address', click: () => clipboard.writeText(params.srcURL) });
  }
  if (params.linkURL) {
    if (items.length > 0) items.push({ type: 'separator' });
    const link = classify(params.linkURL, remote ?? (server === null ? null : server.port));
    const actions = {
      tab: () => open(tabs, link.url, { after: tab }),
      side: () => tabs.openOnSide(link.url, tab),
      window: () => openWindow(link.url),
      outside: () => follow(link),
      // A mail link copies as the address, which is what gets pasted into a mail.
      copy: () => clipboard.writeText(params.linkURL.replace(/^mailto:/, '')),
    };
    items.push(...linkMenu(link).map(({ action, label }) => ({ label, click: actions[action] })));
  }
  if (params.isEditable || params.selectionText) {
    if (items.length > 0) items.push({ type: 'separator' });
    items.push(...(params.isEditable
      ? [
        { role: 'cut', enabled: params.editFlags.canCut },
        { role: 'copy', enabled: params.editFlags.canCopy },
        { role: 'paste', enabled: params.editFlags.canPaste },
        { type: 'separator' },
        { role: 'selectAll' },
      ]
      : [{ role: 'copy' }]));
  }
  if (items.length > 0) Menu.buildFromTemplate(items).popup({ window: tabs.win });
}

/*
 * A download opened "in a new tab" - an attachment, an artifact served to be
 * saved - opens a tab that never shows a page. It goes once the file is under
 * way, as a browser's does. The file itself is Electron's: a Save dialog, the
 * same on both systems.
 */
function watchDownloads() {
  session.defaultSession.on('will-download', (_event, item, contents) => {
    const tab = tabOf(contents);
    if (!tab || tab.committed) return;
    item.once('updated', () => tab.leaveIfEmpty());
    item.once('done', () => tab.leaveIfEmpty());
  });
}

/**
 * A window with its strip and its tabs, opening `url` - or the splash, for the
 * first window of a start, while there is no interface yet.
 *
 * The first window opens where the last one was closed; a later one at the size
 * of the window it came from, where the system puts it. Every window remembers
 * its place as it moves, so a start with no windows to put back (arrangement.js)
 * opens where the last one moved was. `held` is one of those that are.
 */
function createWindow(url, { bounds = null, initialTab = null, held = null, address = null } = {}) {
  const from = current();
  const state = bounds !== null
    ? { ...bounds, maximized: false }
    : from === null
      ? windowState.restore(data)
      : { ...from.getNormalBounds(), x: undefined, y: undefined, maximized: false };
  const created = new BrowserWindow({
    x: state.x,
    y: state.y,
    width: state.width,
    height: state.height,
    minWidth: 900,
    minHeight: 600,
    title,
    backgroundColor: '#09090b',
    icon: trayImage(),
    show: smoke === null,
    // The window's own page is the tab strip; the interface is in the tabs under it.
    webPreferences: { ...PAGE_PREFERENCES, preload: path.join(__dirname, 'tabs-preload.js') },
  });
  if (state.maximized) created.maximize();
  // tabs.html has a static <title>Orknux</title>; keep the window title set for this app (e.g. "Orknux Client — host").
  created.on('page-title-updated', (event) => event.preventDefault());
  windowState.track(created, data);
  const tabs = new Tabs(created, {
    webPreferences: PAGE_PREFERENCES,
    prepare: (tab) => wire(tab, tabs),
    home: () => home,
    // The user menu is the place for this, but it is the server's to draw and an older one does not; without this, and with no tray, there would be no way off it.
    tabMenu: () => (remoteTooOldForMenu ? [{ type: 'separator' }, { label: 'Disconnect from server', click: disconnect }] : []),
    moveToNewWindow: (tab) => moveTabToNewWindow(tabs, tab),
    otherWindows: () => otherWindowChoices(created),
    moveToWindow: (tab, targetId) => moveTabToWindowById(tabs, tab, targetId),
    onDragStart: (what) => beginTabDrag(tabs, what),
    onDragEnd: (reason) => endTabDrag(tabs, reason),
    onCrossWindowDrop: (tabId, drop) => crossWindowDrop(tabs, tabId, drop),
    onChange: keepWindows,
  });
  ['resize', 'move', 'maximize', 'unmaximize'].forEach((event) => created.on(event, keepWindows));
  created.on('focus', () => {
    created.workedIn = Date.now();
    keepWindows();
  });
  // Windows is shutting down or signing out, which ends this app without a before-quit.
  created.on('query-session-end', keepWindowsNow);
  created.on('session-end', keepWindowsForGood);
  windows.set(created, tabs);
  created.webContents.on('before-input-event', (event, input) => keys(tabs, event, input));
  if (held !== null) tabs.restore(held, address);
  else if (initialTab !== null) tabs.adopt(initialTab);
  else open(tabs, url);

  /*
   * Closing the window leaves Orknux running in the tray, because a workflow on
   * a schedule or a Slack mention does not wait for the window to be open. Only
   * for the last window, and only where there is a tray to come back from;
   * without one, closing the last window quits.
   *
   * Any other window closes for good - its tabs first, each through its page's
   * own leave-this-page question, and the window once the last of them has gone
   * (Tabs.forget closes it). A window torn down around its tabs would lose what
   * an editor in one of them had not saved, without asking.
   */
  created.on('close', (event) => {
    if (quitting) return;
    const others = [...windows.keys()].some((window) => window !== created && !window.isDestroyed());
    if (others) {
      if (tabs.list.length === 0) return;
      event.preventDefault();
      [...tabs.list].forEach((tab) => tabs.close(tab));
      return;
    }
    if (tray === null) return;
    event.preventDefault();
    created.hide();
    if (!fs.existsSync(path.join(data, '.told-about-tray')) && Notification.isSupported()) {
      new Notification({ title: 'Orknux is still running', body: 'Schedules and Slack keep working. Quit from the tray icon.' }).show();
      fs.writeFileSync(path.join(data, '.told-about-tray'), '');
    }
  });
  created.on('closed', () => {
    windows.delete(created);
    keepWindows();
    if (activeDrag?.source === tabs) {
      if (activeDrag.timer) clearTimeout(activeDrag.timer);
      activeDrag = null;
      clearDragOverlays();
    }
  });
  return created;
}

/** "Open link in new window", Ctrl+N, and Shift+click: a page of ours in a window of its own, in the same session as every other. */
function openWindow(url) {
  const created = createWindow(url);
  created.show();
  created.focus();
  return created;
}

/** Submenu entries naming every other open window for "Move to window". */
function otherWindowChoices(currentWin) {
  const list = [...windows.entries()]
    .filter(([win]) => !win.isDestroyed())
    .map(([win, tabs]) => ({
      id: win.id,
      title: tabs.active?.title || 'Orknux',
      tabCount: tabs.list.length,
    }));
  return formatWindowChoices(list, currentWin.id);
}

/** Moves a live tab into a new separate window without reloading its page. */
function moveTabToNewWindow(sourceTabs, tab, bounds = null) {
  if (tab === null || sourceTabs.list.length < 2) return null;
  const detached = sourceTabs.detach(tab, { closeIfEmpty: false });
  if (detached === null) return null;
  const created = createWindow(null, { bounds, initialTab: detached });
  created.show();
  created.focus();
  return created;
}

/** Moves a live tab into an existing window, closing the source window if it became empty. */
function moveTabToWindow(sourceTabs, tab, targetWin, { pane = null, zone = 'center' } = {}) {
  const targetTabs = windows.get(targetWin);
  if (tab === null || targetTabs === undefined || targetTabs === sourceTabs || targetWin.isDestroyed()) return false;
  const detached = sourceTabs.detach(tab, { closeIfEmpty: false });
  if (detached === null) return false;
  targetTabs.adopt(detached, { activate: true, pane, zone });
  if (sourceTabs.list.length === 0 && !sourceTabs.win.isDestroyed()) sourceTabs.win.close();
  if (targetWin.isMinimized()) targetWin.restore();
  targetWin.show();
  targetWin.focus();
  return true;
}

function moveTabToWindowById(sourceTabs, tab, targetId) {
  const targetWin = [...windows.keys()].find((win) => !win.isDestroyed() && win.id === targetId);
  if (targetWin === undefined) return false;
  return moveTabToWindow(sourceTabs, tab, targetWin);
}

function clearDragOverlays(focusTabs = null) {
  for (const one of windows.values()) {
    one.hideDragOverlay({ focus: one === focusTabs });
  }
}

/** Broadcasts a tab drag to every other visible window so the user can drop into any of them. */
function beginTabDrag(sourceTabs, what) {
  if (activeDrag?.timer) clearTimeout(activeDrag.timer);
  activeDrag = { source: sourceTabs, tabId: what.tab, dropped: false, cancelled: false, timer: null };
  for (const one of windows.values()) {
    if (one === sourceTabs || one.win.isDestroyed() || !one.win.isVisible() || one.win.isMinimized()) continue;
    one.showDragOverlay(what);
  }
}

/** Handles a dragged tab dropped onto a different window's overlay. */
function crossWindowDrop(targetTabs, tabId, drop) {
  const drag = activeDrag;
  if (drag?.timer) clearTimeout(drag.timer);
  if (drag !== null) drag.dropped = true;
  activeDrag = null;
  const sourceTabs = drag?.source ?? [...windows.values()].find((one) => one !== targetTabs && one.find(tabId) !== null);
  clearDragOverlays();
  if (!sourceTabs) return;
  const tab = sourceTabs.find(tabId);
  if (tab === null) return;
  moveTabToWindow(sourceTabs, tab, targetTabs.win, { pane: drop.pane, zone: drop.zone });
}

/**
 * Ends a tab drag. When `dragend` fires outside every visible Orknux window
 * (after giving any cross-window `drop` IPC a moment to arrive), detaches the
 * tab into a new separate window at the cursor.
 */
function endTabDrag(sourceTabs, reason) {
  const drag = activeDrag;
  if (drag === null) {
    clearDragOverlays(sourceTabs);
    return;
  }
  if (reason === 'cancel' && sourceTabs !== drag.source && drag.source.find(drag.tabId) !== null) {
    return;
  }
  if (reason === 'drop' || reason === 'cancel') {
    if (drag.timer) clearTimeout(drag.timer);
    if (reason === 'drop') drag.dropped = true;
    else drag.cancelled = true;
    activeDrag = null;
    clearDragOverlays(sourceTabs);
    return;
  }
  if (drag.timer) return;
  drag.timer = setTimeout(() => {
    drag.timer = null;
    if (drag.dropped || drag.cancelled || activeDrag !== drag) return;
    activeDrag = null;
    const point = screen.getCursorScreenPoint();
    const visibleBounds = [...windows.keys()]
      .filter((win) => !win.isDestroyed() && win.isVisible() && !win.isMinimized())
      .map((win) => win.getBounds());
    const tab = drag.source.find(drag.tabId);
    if (isOutsideWindows(visibleBounds, point) && tab !== null && drag.source.list.length > 1) {
      clearDragOverlays();
      const display = screen.getDisplayNearestPoint(point);
      const bounds = detachedBounds(point, drag.source.win.getNormalBounds(), display.workArea);
      moveTabToNewWindow(drag.source, tab, bounds);
      return;
    }
    clearDragOverlays(sourceTabs);
  }, 60);
}

/** Whether the page at `url` is in front of somebody: the active tab of a window of ours on screen, focused or not. */
function inFront(url) {
  if (url === null) return false;
  return openOnScreen([...windows.values()], url);
}

/** One system notification, with the app's mark, that brings the window back to its page when clicked. */
function say(notice) {
  if (!Notification.isSupported()) return;
  const shown = new Notification({ title: notice.title, body: notice.body, icon: trayImage() });
  showing.add(shown);
  const done = () => showing.delete(shown);
  shown.on('click', () => {
    done();
    reveal(notice.url);
  });
  shown.on('close', done);
  shown.on('failed', done);
  shown.show();
}

/**
 * The window brought back - shown, restored, focused - on the page a notice was
 * about: the tab already showing it if one is, a new tab beside the others if
 * not. Never the tab somebody was in, loaded over: that could be an editor with
 * work in it.
 */
function reveal(url) {
  const found = url === null ? null : tabShowing([...windows.values()], url);
  const window = found?.tabs.win ?? first();
  if (window === null || window.isDestroyed()) return;
  const tabs = windows.get(window);
  if (found !== null) tabs.select(found.tab);
  else if (url !== null && home !== null) open(tabs, url);
  else if (tabs.list.length === 0) open(tabs, home);
  if (window.isMinimized()) window.restore();
  window.show();
  window.focus();
}

function trayImage() {
  const file = path.join(resources, 'tray', 'tray.png');
  return fs.existsSync(file) ? nativeImage.createFromPath(file) : undefined;
}

function createTray() {
  const image = trayImage();
  if (image === undefined || smoke !== null) return;
  try {
    tray = new Tray(image);
  } catch {
    tray = null;
    return;
  }
  tray.setToolTip('Orknux');
  tray.setContextMenu(Menu.buildFromTemplate([
    { label: 'Open Orknux', click: show },
    { label: 'New window', click: () => { if (home !== null) openWindow(home); } },
    // A client keeps nothing of anybody's there.
    ...(isClient ? [] : [{ label: 'Open data folder', click: () => shell.openPath(data) }]),
    ...(remote === null ? [] : [{ label: 'Disconnect from server', click: disconnect }]),
    { type: 'separator' },
    {
      label: 'Mute notifications',
      type: 'checkbox',
      checked: fs.existsSync(mutedFile),
      click: (item) => {
        try {
          if (item.checked) fs.writeFileSync(mutedFile, '');
          else fs.rmSync(mutedFile, { force: true });
        } catch (failure) {
          log?.note(`could not keep Mute notifications: ${failure.message}`);
        }
      },
    },
    { type: 'separator' },
    { label: 'Quit Orknux', click: () => app.quit() },
  ]));
  tray.on('click', show);
}

/** The server stopped and was not asked to: say why, from its own last words, and offer to try again. */
function unexpected(why) {
  const tail = log?.last(25) ?? '';
  dialog.showMessageBox(current() ?? undefined, {
    type: 'error',
    title: APP_NAME,
    message: 'The Orknux server stopped',
    detail: `${why}\n\nThe last lines it wrote:\n\n${tail}\n\nThe whole log is in ${path.join(data, 'logs')}.`,
    buttons: ['Start again', 'Open log folder', 'Quit'],
    defaultId: 0,
    cancelId: 2,
  }).then(({ response }) => {
    if (response === 0) {
      app.relaunch();
      quit();
    } else if (response === 1) {
      shell.openPath(path.join(data, 'logs'));
      quit();
    } else {
      quit();
    }
  });
}

function fatal(title, detail) {
  log?.note(`${title}: ${detail}`);
  dialog.showErrorBox(title, detail);
  quit();
}

function quit() {
  keepWindowsForGood();
  quitting = true;
  app.quit();
}

/*
 * Quitting stops the server first and waits for it, so the database is closed
 * by the process that opened it rather than by the end of one.
 */
app.on('before-quit', (event) => {
  keepWindowsForGood();
  quitting = true;
  // Its card in a chat is closed and Orknux told, but a server that has gone away does not hold the app open.
  if (myGpt !== null) {
    event.preventDefault();
    const leaving = myGpt;
    myGpt = null;
    Promise.race([leaving.stop(), new Promise((resolve) => { setTimeout(resolve, 3_000); })])
      .catch(() => undefined)
      .finally(() => app.quit());
    return;
  }
  if (isClient && remote !== null && !cookiesFlushed) {
    event.preventDefault();
    cookiesFlushed = true;
    Promise.resolve()
      .then(() => session.defaultSession.cookies.flushStore())
      .catch(() => undefined)
      .finally(() => app.quit());
    return;
  }
  if (server === null || server.child === null) return;
  event.preventDefault();
  log?.note('stopping the server');
  server.stop().then(() => {
    server = null;
    app.quit();
  });
});

app.on('window-all-closed', () => {
  if (tray === null) quit();
});

/** The smoke test's photograph: the interface as the window drew it, then out. */
async function photograph() {
  fs.mkdirSync(smoke, { recursive: true });
  await new Promise((resolve) => setTimeout(resolve, 6000));
  // The tab's page, not the window's: the window's own page is only the strip.
  const tabs = windows.get(first());
  const page = tabs.active.contents;
  const image = await page.capturePage();
  fs.writeFileSync(path.join(smoke, 'window.png'), image.toPNG());
  fs.writeFileSync(path.join(smoke, 'result.json'), JSON.stringify({
    url: page.getURL(),
    title: page.getTitle(),
    port: server.port,
    tabs: tabs.list.length,
  }, null, 2));
  log.note(`smoke: photographed ${page.getURL()}`);
  quit();
}
