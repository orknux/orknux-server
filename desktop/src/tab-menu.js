/**
 * What a tab's right-click offers, apart from Electron so it can be tested.
 *
 * Refresh first: it is about the page in this tab, the splits are about where
 * the tab sits. It reloads that tab only - another pane's page, half-typed into,
 * is left alone - and ignores the cache, because a page that came up wrong is
 * the usual reason somebody reaches for it.
 */
function tabMenuTemplate({
  tab,
  canRight,
  canBottom,
  split,
  canDetach = false,
  moveToNewWindow = null,
  otherWindows = [],
  moveToWindow = null,
  extra = [],
}) {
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
    { label: 'Refresh', click: () => tab.contents.reloadIgnoringCache() },
    { type: 'separator' },
    { label: 'Split horizontally', enabled: canRight, click: () => split(tab, 'right') },
    { label: 'Split vertically', enabled: canBottom, click: () => split(tab, 'bottom') },
    ...(windowItems.length > 0 ? [{ type: 'separator' }, ...windowItems] : []),
    ...extra,
  ];
}

module.exports = { tabMenuTemplate };
