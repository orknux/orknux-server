/*
 * What a page of the interface may say to the app, and all it may say: which
 * keys move between tabs, and that it is recording a shortcut so those keys
 * should reach it meanwhile. orknux-ui's session/desktop.ts is the other half,
 * and is a no-op in a browser, where there is no `orknuxDesktop`.
 *
 * Sandboxed and context-isolated like the page: strings and a boolean cross,
 * nothing that could reach back into this process.
 */
const { contextBridge, ipcRenderer } = require('electron');

const askMyGpt = (what, given) => ipcRenderer.invoke('desktop:my-gpt', what, given);

contextBridge.exposeInMainWorld('orknuxDesktop', {
  tabShortcuts: (next, previous) => ipcRenderer.send('desktop:tab-shortcuts', String(next), String(previous)),
  windowShortcuts: (next, previous) => ipcRenderer.send('desktop:window-shortcuts', String(next), String(previous)),
  // The server this app is connected to, or null where it runs its own; it is what shows Disconnect.
  connectedServer: () => ipcRenderer.sendSync('desktop:connected-server'),
  // The app's own version, for the footer to show beside the interface's: they are released together but installed apart.
  appVersion: () => ipcRenderer.sendSync('desktop:app-version'),
  // Asks the person first, in a dialog of the app's: a page cannot do this behind anybody's back.
  disconnect: () => ipcRenderer.send('desktop:disconnect'),
  recordingKeys: (on) => ipcRenderer.send('desktop:recording-keys', on === true),
  /*
   * Something new, as a system notification: the page decides what is news and
   * the app whether and how it is said (notices.js). Strings only, and the
   * address a path of this server's or nothing - the app checks it again.
   */
  notify: (notice) => {
    if (notice === null || typeof notice !== 'object') return;
    ipcRenderer.send('desktop:notify', {
      id: String(notice.id ?? ''),
      title: String(notice.title ?? ''),
      body: notice.body == null ? '' : String(notice.body),
      url: notice.url == null ? null : String(notice.url),
    });
  },
  /*
   * The files of an "Open in Orknux" batch, which the chat page names from its
   * address: given once, read by the app only then. A promise of plain data.
   */
  openedFiles: (id) => ipcRenderer.invoke('desktop:opened-files', String(id)),
  /*
   * A newer package of this app (package-update.js): where it stands, asking
   * orknux.ai, and download-then-install. The page names no address and no
   * file - the feed is fixed in the package - so all it can ask for is the
   * newest release of this app. A copy of the state crosses, never an object.
   */
  packageUpdate: {
    state: () => ipcRenderer.sendSync('desktop:package-update'),
    check: () => ipcRenderer.send('desktop:package-update-check'),
    install: () => ipcRenderer.send('desktop:package-update-install'),
    onState: (listener) => {
      const heard = (_event, state) => listener(state);
      ipcRenderer.on('desktop:package-update-state', heard);
      return () => ipcRenderer.removeListener('desktop:package-update-state', heard);
    },
  },
  /*
   * My GPT (my-gpt.js): the person's own Codex on this computer. A page asks;
   * connecting and the folder are confirmed in the app's own dialog. Absent
   * where this copy came without it. Plain data both ways, never a credential.
   */
  ...(ipcRenderer.sendSync('desktop:has-my-gpt') && {
    myGpt: {
      state: () => askMyGpt('state'),
      connect: (link) => askMyGpt('connect', String(link)),
      disconnect: () => askMyGpt('disconnect'),
      chooseFolder: () => askMyGpt('choose-folder'),
      signIn: () => askMyGpt('sign-in'),
      signOut: () => askMyGpt('sign-out'),
      set: (changes) => askMyGpt('set', JSON.parse(JSON.stringify(changes))),
      onState: (listener) => {
        const heard = (_event, state) => listener(state);
        ipcRenderer.on('desktop:my-gpt-state', heard);
        return () => ipcRenderer.removeListener('desktop:my-gpt-state', heard);
      },
    },
  }),
});

/*
 * A way off a server too old to draw one, on its sign-in pages. Their page is the
 * server's and cannot be changed from here, so this lies over it, and only there:
 * anywhere else the tab's right-click has it. Follows the address, since the
 * interface moves between pages without loading one.
 */
window.addEventListener('DOMContentLoaded', () => {
  const server = ipcRenderer.sendSync('desktop:server-without-menu');
  if (server === null) return;
  // The address beside it as words, and only the button to press.
  const link = document.createElement('div');
  link.dataset.orknuxDisconnect = '';
  Object.assign(link.style, {
    position: 'fixed', left: '50%', bottom: '24px', transform: 'translateX(-50%)', zIndex: '2147483647',
    display: 'flex', alignItems: 'center', gap: '12px', font: '13px system-ui, sans-serif', color: '#a1a1aa', whiteSpace: 'nowrap',
  });
  const where = document.createElement('span');
  where.textContent = new URL(server).host;
  const button = document.createElement('button');
  button.type = 'button';
  button.textContent = 'Disconnect';
  const resting = '#18181b';
  Object.assign(button.style, {
    height: '32px', padding: '0 14px', background: resting, color: '#fafafa', border: '1px solid #3f3f46', borderRadius: '6px',
    font: 'inherit', fontWeight: '500', cursor: 'pointer',
  });
  button.addEventListener('mouseenter', () => { button.style.background = '#27272a'; });
  button.addEventListener('mouseleave', () => { button.style.background = resting; });
  button.addEventListener('click', () => ipcRenderer.send('desktop:disconnect'));
  link.append(where, button);
  const place = () => {
    const signingIn = /^\/(login|forgot-password|reset-password)(\/|$)/.test(window.location.pathname);
    if (signingIn && !link.isConnected) document.body.append(link);
    if (!signingIn && link.isConnected) link.remove();
  };
  new MutationObserver(place).observe(document.body, { childList: true, subtree: true });
  place();
});
