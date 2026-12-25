/**
 * A tab's current http(s) address, or null while it is still on the splash
 * screen, blank, or already closed.
 */
function copyableUrl(tab) {
  if (!tab || tab.splash) return null;
  if (typeof tab.contents?.isDestroyed === 'function' && tab.contents.isDestroyed()) return null;
  const url = tab.later ?? (typeof tab.contents?.getURL === 'function' ? tab.contents.getURL() : '');
  return /^https?:\/\//i.test(url) ? url : null;
}

/**
 * What a tab's right-click offers, apart from Electron so it can be tested.
 *
 * Refresh first: it is about the page in this tab, the splits are about where
 * the tab sits. It reloads that tab only - another pane's page, half-typed into,
 * is left alone - and ignores the cache, because a page that came up wrong is
 * the usual reason somebody reaches for it. Copy URL sits beside it for the
 * same reason: it acts on the page this tab shows.
 */
function tabMenuTemplate({
  tab,
  canRight,
  canBottom,
  split,
  copyUrl = null,
  canDetach = false,
  moveToNewWindow = null,
  otherWindows = [],
  moveToWindow = null,
  extra = [],
}) {
  const url = copyableUrl(tab);
  const pageItems = [
    { label: 'Refresh', click: () => tab.contents.reloadIgnoringCache() },
  ];
  if (copyUrl !== null) {
    pageItems.push({
      label: 'Copy URL',
      enabled: url !== null,
      click: () => {
        const current = copyableUrl(tab);
        if (current !== null) copyUrl(current);
      },
    });
  }
  const windowItems = [];
  if (moveToNewWindow !== null) {
    windowItems.push({ label: 'Move to new window', enabled: canDetach, click: () => moveToNewWindow(tab) });
  }
  if (moveToWindow !== null && otherWindows.length > 0) {
    windowItems.push({
      label: 'Move to window',
      submenu: otherWindows.map((target) => ({
        label: target.label,
        click: () => moveToWindow(tab, target.id),
      })),
    });
  }
  return [
    ...pageItems,
    { type: 'separator' },
    { label: 'Split horizontally', enabled: canRight, click: () => split(tab, 'right') },
    { label: 'Split vertically', enabled: canBottom, click: () => split(tab, 'bottom') },
    ...(windowItems.length > 0 ? [{ type: 'separator' }, ...windowItems] : []),
    ...extra,
  ];
}

module.exports = { tabMenuTemplate, copyableUrl };
