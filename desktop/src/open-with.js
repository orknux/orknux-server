/*
 * The file manager's way into the app: "Open in Orknux" on a file's right-click
 * menu in Windows Explorer. What a click on it starts is opened.js's to read.
 *
 * Written by the app on every start rather than by the installer, so it is the
 * same for the NSIS and the MSI install, follows the app when it is installed
 * somewhere else, and comes back if something removed it. Per user, under
 * HKCU, as the install is: no administrator. The NSIS uninstaller removes it
 * (build/installer.nsh); an MSI uninstall leaves an entry pointing at nothing,
 * which Explorer shows and which does nothing.
 *
 * On Windows 11 it is under "Show more options": the new menu takes only
 * packaged apps' entries. On Linux the package's desktop entry says which
 * files the app opens (electron-builder.yml, MimeType) and the file manager
 * offers it under Open With; an AppImage has no desktop entry of its own.
 */
const { execFile } = require('node:child_process');
const { appUserModelId } = require('./notices');

/** The registry entries, as `reg add` arguments: a key per package, by its app id, so the server's app and the client live together. */
function entriesFor({ client, exe }) {
  const key = `HKCU\\Software\\Classes\\*\\shell\\${appUserModelId(client)}`;
  const label = client ? 'Open in Orknux Client' : 'Open in Orknux';
  return [
    ['add', key, '/ve', '/d', label, '/f'],
    ['add', key, '/v', 'Icon', '/d', `"${exe}",0`, '/f'],
    ['add', `${key}\\command`, '/ve', '/d', `"${exe}" --open "%1"`, '/f'],
  ];
}

function registerOpenWith({ client, log, platform = process.platform, exe = process.execPath, packaged = false }) {
  // A checkout runs electron.exe, which a menu entry must not name.
  if (platform !== 'win32' || !packaged) return;
  const next = (entries) => {
    if (entries.length === 0) return;
    execFile('reg.exe', entries[0], { windowsHide: true }, (failure) => {
      if (failure) {
        log?.note(`could not add "Open in Orknux" to Explorer: ${failure.message}`);
        return;
      }
      next(entries.slice(1));
    });
  };
  next(entriesFor({ client, exe }));
}

module.exports = { registerOpenWith, entriesFor };
