/*
 * What the interface asks to be said as a system notification, and what this
 * app makes of it, without Electron in it so `node --test` covers it.
 *
 * The interface decides what is news, because it is the side that knows what
 * is new; this decides what is said, once, and how. Every tab runs the
 * interface and every tab is watching the same bell, so the same item arrives
 * here once per tab - which is why "never twice" is kept here, across all of
 * them, and not only by each page. A burst - a run that finishes three tasks
 * at once - is one notification that says how many, rather than a column of
 * them stacked up the corner of the screen.
 */

/** How long after the first of a burst the rest may still join it. */
const GROUP_MILLIS = 2500;
/** How many ids are remembered as said; old enough to be forgotten is old enough not to come back. */
const REMEMBERED = 500;
const TITLE_LENGTH = 120;
const BODY_LENGTH = 300;

/** What a page sent, as plain strings of a sensible length, or null for anything that is not a notice. */
function noticeOf(sent) {
  if (sent === null || typeof sent !== 'object') return null;
  const id = typeof sent.id === 'string' ? sent.id.slice(0, 200) : '';
  const title = typeof sent.title === 'string' ? sent.title.trim().slice(0, TITLE_LENGTH) : '';
  if (id === '' || title === '') return null;
  const body = typeof sent.body === 'string' ? sent.body.trim().slice(0, BODY_LENGTH) : '';
  const url = typeof sent.url === 'string' && sent.url !== '' ? sent.url : null;
  return { id, title, body, url };
}

/** The part of an address that names a page: its path and query, so two hosts for one server are one page. */
function pageOf(url) {
  try {
    const parsed = new URL(url, 'http://page.invalid');
    return `${parsed.pathname.replace(/\/+$/, '') || '/'}${parsed.search}`;
  } catch {
    return null;
  }
}

/**
 * Where a click on a notice for `url` goes: the tab already showing that page,
 * in whichever window has it, or null when none does and a tab has to be opened.
 * @param {Array<{win: unknown, list: Array<{contents: {getURL(): string}}>}>} windows
 */
function tabShowing(windows, url) {
  const wanted = pageOf(url);
  if (wanted === null) return null;
  for (const tabs of windows) {
    const tab = tabs.list.find((each) => !each.splash && pageOf(addressOf(each)) === wanted);
    if (tab !== undefined) return { tabs, tab };
  }
  return null;
}

/**
 * Whether the page at `url` is open in front of somebody: a tab a pane is
 * showing, in a window of ours that is on screen - shown and not minimised.
 * Focus is not asked for: a chat open in a window beside the one being typed
 * in, or in the other half of a split, is a chat being watched, and a notice
 * for it says what is already on screen.
 * @param {Array<{win: {isMinimized(): boolean, isVisible(): boolean}, workingPlaces(): Array<{splash?: boolean, contents: {getURL(): string}}>}>} windows
 */
function openOnScreen(windows, url) {
  const wanted = pageOf(url);
  if (wanted === null) return false;
  return windows.some(
    (tabs) =>
      !tabs.win.isMinimized() &&
      tabs.win.isVisible() &&
      tabs.workingPlaces().some((tab) => !tab.splash && pageOf(tab.contents.getURL()) === wanted),
  );
}

/** One notice for a burst: the one itself when it is alone, a count when there are several. */
function grouped(burst) {
  if (burst.length === 1) return burst[0];
  const urls = new Set(burst.map((each) => each.url));
  return {
    id: burst.map((each) => each.id).join(' '),
    title: `${burst.length} new notifications`,
    body: burst.slice(0, 3).map((each) => each.title).join('\n') + (burst.length > 3 ? `\n and ${burst.length - 3} more` : ''),
    // Several pages have no one page to open; the window is enough.
    url: urls.size === 1 ? burst[0].url : null,
  };
}

/**
 * The AppUserModelID Windows knows this app by: electron-builder's appId, which
 * it writes on the Start menu shortcut, so the server's package and the client's
 * each have their own - a toast for an id with no shortcut is never shown.
 */
function appUserModelId(isClient) {
  return isClient ? 'ai.orknux.client' : 'ai.orknux.desktop';
}

class Notices {
  /**
   * @param {object} how
   * @param {(notice: {id: string, title: string, body: string, url: string|null}) => void} how.show says one
   * @param {(url: string|null) => boolean} how.seen whether that page is in front of somebody already
   * @param {() => boolean} [how.muted] the tray's Mute notifications
   */
  constructor({ show, seen = () => false, muted = () => false, groupMillis = GROUP_MILLIS, timer = setTimeout }) {
    this.show = show;
    this.seen = seen;
    this.muted = muted;
    this.groupMillis = groupMillis;
    this.timer = timer;
    this.said = new Set();
    this.burst = [];
    this.waiting = false;
  }

  /** A page's notice: said once a burst has gathered, or never, for one said before or in front of somebody. */
  offer(sent) {
    const notice = noticeOf(sent);
    if (notice === null || this.said.has(notice.id)) return false;
    this.remember(notice.id);
    if (this.muted() || this.seen(notice.url)) return false;
    this.burst.push(notice);
    if (!this.waiting) {
      this.waiting = true;
      this.timer(() => this.flush(), this.groupMillis);
    }
    return true;
  }

  flush() {
    this.waiting = false;
    // Muted or looked at while it gathered: the person is there, or asked for quiet.
    const burst = this.burst.filter((notice) => !this.seen(notice.url));
    this.burst = [];
    if (burst.length === 0 || this.muted()) return;
    this.show(grouped(burst));
  }

  remember(id) {
    this.said.add(id);
    if (this.said.size > REMEMBERED) this.said.delete(this.said.values().next().value);
  }
}

/** Where a tab is: its page's address, or the one it opens when it is first shown (tabs.js). */
function addressOf(tab) {
  return tab.later ?? tab.contents.getURL();
}

module.exports = { addressOf, Notices, appUserModelId, noticeOf, pageOf, tabShowing, openOnScreen, grouped, GROUP_MILLIS };
