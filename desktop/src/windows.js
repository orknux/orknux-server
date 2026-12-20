/*
 * Decisions about moving tabs between windows and opening a detached tab in a
 * window of its own, kept apart from Electron so `node --test` can cover them.
 */

const MIN_WINDOW_WIDTH = 900;
const MIN_WINDOW_HEIGHT = 600;
const DEFAULT_STRIP_CENTER = 18;
const MAX_LABEL_LENGTH = 60;

/** Whether a screen coordinate falls inside a window's bounds rectangle. */
function isPointInBounds(bounds, point) {
  if (!bounds || !point) return false;
  return (
    point.x >= bounds.x &&
    point.x < bounds.x + bounds.width &&
    point.y >= bounds.y &&
    point.y < bounds.y + bounds.height
  );
}

/** Whether a screen coordinate falls outside every given window bounds rectangle. */
function isOutsideWindows(boundsList, point) {
  if (!point) return false;
  return !boundsList.some((bounds) => isPointInBounds(bounds, point));
}

/**
 * Where a window opened by dragging a tab out lands: centered on the cursor
 * horizontally, with the tab strip under it vertically, clamped to the display's
 * work area so it can never open off-screen.
 */
function detachedBounds(point, sourceBounds, workArea) {
  const width = Math.min(Math.max(sourceBounds.width, MIN_WINDOW_WIDTH), workArea.width);
  const height = Math.min(Math.max(sourceBounds.height, MIN_WINDOW_HEIGHT), workArea.height);
  const rawX = Math.round(point.x - width / 2);
  const rawY = Math.round(point.y - DEFAULT_STRIP_CENTER);
  const maxX = workArea.x + Math.max(0, workArea.width - width);
  const maxY = workArea.y + Math.max(0, workArea.height - height);
  return {
    x: Math.min(maxX, Math.max(workArea.x, rawX)),
    y: Math.min(maxY, Math.max(workArea.y, rawY)),
    width,
    height,
  };
}

/** Truncates a window title cleanly for the Move to window submenu. */
function shortenTitle(title) {
  const clean = typeof title === 'string' && title.trim() !== '' ? title.trim() : 'Orknux';
  return clean.length > MAX_LABEL_LENGTH ? `${clean.slice(0, MAX_LABEL_LENGTH - 1)}…` : clean;
}

/**
 * Builds the Move to window submenu entries for every window other than
 * `currentId`, naming each by its active tab's title (plus tab count when it
 * holds several) and numbering duplicates so two identical windows stay distinct.
 *
 * @param {Array<{id: number, title: string, tabCount: number}>} list
 * @param {number} currentId
 * @returns {Array<{id: number, label: string}>}
 */
function otherWindowChoices(list, currentId) {
  const candidates = list
    .filter((entry) => entry.id !== currentId)
    .map((entry) => {
      const base = shortenTitle(entry.title);
      return {
        id: entry.id,
        label: entry.tabCount > 1 ? `${base} (${entry.tabCount} tabs)` : base,
      };
    });
  const counts = new Map();
  for (const item of candidates) counts.set(item.label, (counts.get(item.label) ?? 0) + 1);
  const seen = new Map();
  return candidates.map((item) => {
    if ((counts.get(item.label) ?? 0) < 2) return item;
    const n = (seen.get(item.label) ?? 0) + 1;
    seen.set(item.label, n);
    return { id: item.id, label: `${item.label} #${n}` };
  });
}

module.exports = {
  isPointInBounds,
  isOutsideWindows,
  detachedBounds,
  otherWindowChoices,
  MIN_WINDOW_WIDTH,
  MIN_WINDOW_HEIGHT,
};
