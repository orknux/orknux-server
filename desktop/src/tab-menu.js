/**
 * What a tab's right-click offers, apart from Electron so it can be tested.
 *
 * Refresh first: it is about the page in this tab, the splits are about where
 * the tab sits. It reloads that tab only - another pane's page, half-typed into,
 * is left alone - and ignores the cache, because a page that came up wrong is
 * the usual reason somebody reaches for it.
 */
function tabMenuTemplate({ tab, canRight, canBottom, split, extra = [] }) {
  return [
    { label: 'Refresh', click: () => tab.contents.reloadIgnoringCache() },
    { type: 'separator' },
    { label: 'Split horizontally', enabled: canRight, click: () => split(tab, 'right') },
    { label: 'Split vertically', enabled: canBottom, click: () => split(tab, 'bottom') },
    ...extra,
  ];
}

module.exports = { tabMenuTemplate };
