/*
 * The windows as they were left - how many, where, how split, and the page in
 * each tab - so the next start opens them again.
 *
 * Kept for one server and one person: the pages of a server this app no longer
 * goes to, or of whoever was signed in before, are nobody's to be shown.
 *
 * No Electron in here, so `node --test` covers it: main.js asks the windows,
 * and split.js and tabs.js build the panes again.
 */
const fs = require('node:fs');
const path = require('node:path');

/** The smallest window the app makes (main.js), and what a page is worth keeping under. */
const MIN_WIDTH = 900;
const MIN_HEIGHT = 600;
/** This much of a window has to be on the screens for it to stay where it was: a snapped one hangs a few pixels off. */
const ENOUGH = 0.9;
/** Pages about getting in, which are not somewhere anybody was. */
const NOT_A_PLACE = /^\/(login|pair|reset-password|forgot-password)(\/|$)/;

const overlap = (a, b) =>
  Math.max(0, Math.min(a.x + a.width, b.x + b.width) - Math.max(a.x, b.x)) *
  Math.max(0, Math.min(a.y + a.height, b.y + b.height) - Math.max(a.y, b.y));

/**
 * Where a window opens: where it was, or - on screens that no longer hold it - whole on the screen that has most of
 * it, and on the first where none has any.
 *
 * @param {{x: number, y: number, width: number, height: number}} was
 * @param {Array<{x: number, y: number, width: number, height: number}>} areas each screen's work area, the main one first
 */
function placed(was, areas) {
  const { x, y, width, height } = was;
  const held = areas.map((area) => overlap(was, area));
  if (held.reduce((sum, one) => sum + one, 0) >= width * height * ENOUGH) return { x, y, width, height };
  const area = areas[Math.max(0, held.indexOf(Math.max(...held)))];
  const fit = { width: Math.min(width, area.width), height: Math.min(height, area.height) };
  return {
    x: Math.min(Math.max(x, area.x), area.x + area.width - fit.width),
    y: Math.min(Math.max(y, area.y), area.y + area.height - fit.height),
    ...fit,
  };
}

/** Whether a page is one about getting in: where a window goes by itself once its session has ended. */
function isGettingIn(url) {
  try {
    return NOT_A_PLACE.test(new URL(url).pathname);
  } catch {
    return false;
  }
}

/**
 * The part of a page's address worth keeping: from the slash on, as a server on this computer may answer at another
 * port next time. The start page for one that is no place to go back to.
 */
function pageToKeep(url) {
  let parsed;
  try {
    parsed = new URL(url);
  } catch {
    return '/';
  }
  if (!/^https?:$/.test(parsed.protocol) || NOT_A_PLACE.test(parsed.pathname)) return '/';
  // Files opened with Orknux: the chat made from them is not to be made again.
  parsed.searchParams.delete('open');
  return parsed.pathname + parsed.search + parsed.hash;
}

/** What was read back, if it is a layout this app wrote; a file somebody edited must not stop a start. */
function layoutOf(node, depth = 0) {
  if (node === null || typeof node !== 'object' || depth > 12) return null;
  if (node.kind === 'pane') {
    const tabs = (Array.isArray(node.tabs) ? node.tabs : [])
      // A path of ours and nothing else: `//elsewhere` would be another server.
      .filter((tab) => typeof tab?.page === 'string' && /^\/(?![/\\])/.test(tab.page))
      .map((tab) => ({ page: tab.page, title: typeof tab.title === 'string' ? tab.title : 'Orknux' }));
    return tabs.length === 0 ? null : { kind: 'pane', tabs, active: Number.isInteger(node.active) && tabs[node.active] ? node.active : 0 };
  }
  if (node.kind !== 'split') return null;
  const first = layoutOf(node.first, depth + 1);
  const second = layoutOf(node.second, depth + 1);
  if (first === null || second === null) return first ?? second;
  const ratio = node.ratio > 0.02 && node.ratio < 0.98 ? node.ratio : 0.5;
  return { kind: 'split', direction: node.direction === 'column' ? 'column' : 'row', ratio, first, second };
}

function windowOf(held) {
  const layout = layoutOf(held?.layout);
  if (layout === null || !['x', 'y', 'width', 'height'].every((key) => Number.isFinite(held[key]))) return null;
  return {
    x: Math.round(held.x),
    y: Math.round(held.y),
    width: Math.max(MIN_WIDTH, Math.round(held.width)),
    height: Math.max(MIN_HEIGHT, Math.round(held.height)),
    maximized: held.maximized === true,
    working: Number.isInteger(held.working) ? held.working : 0,
    layout,
  };
}

class Arrangement {
  /** @param {string} data the app's data directory */
  constructor(data) {
    this.file = path.join(data, 'windows.json');
    this.last = null;
  }

  /**
   * What was left on this server, the window worked in last at the end, or null.
   *
   * @param {string} server which one, as {@link write} was told
   * @returns {{user: string, windows: object[]} | null}
   */
  read(server) {
    try {
      const held = JSON.parse(fs.readFileSync(this.file, 'utf8'));
      if (held.server !== server || typeof held.user !== 'string' || !Array.isArray(held.windows)) return null;
      const windows = held.windows.map(windowOf).filter((one) => one !== null);
      return windows.length === 0 ? null : { user: held.user, windows };
    } catch {
      return null;
    }
  }

  /** Beside the file and then in its place, so a crash half way leaves the last one whole. */
  write(server, user, windows) {
    const kept = windows.filter((one) => one.layout !== null);
    if (kept.length === 0) return;
    const next = JSON.stringify({ server, user, windows: kept });
    if (next === this.last) return;
    try {
      fs.writeFileSync(`${this.file}.new`, next, { mode: 0o600 });
      fs.renameSync(`${this.file}.new`, this.file);
      this.last = next;
    } catch {
      // Not worth failing over: the next start opens one window.
    }
  }

  forget() {
    this.last = null;
    fs.rmSync(this.file, { force: true });
  }
}

module.exports = { Arrangement, placed, pageToKeep, isGettingIn };
