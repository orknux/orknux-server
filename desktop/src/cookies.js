/*
 * Keeps Orknux Client signed in across restarts.
 *
 * Spring Session issues the server's session cookie without Max-Age or Expires,
 * so Chromium drops it when the app quits even though the server-side session
 * survives (14 days by default, or whatever ORKNUX_SESSION_TIMEOUT says).
 * In Orknux Client we give non-empty session cookies from the connected server's
 * origin Chromium's 400-day maximum Max-Age so the session lasts until the
 * person signs out (the server clears it with Max-Age=0 / Expires in the past)
 * or the server ends the session itself.
 *
 * Nothing here touches the server app, third-party origins (such as identity
 * provider redirects), cookies that already carry Max-Age or Expires, or any
 * password.
 */

/** Chromium caps persistent cookie lifetimes at 400 days. */
const PERSIST_SECONDS = 400 * 24 * 60 * 60;

/**
 * Returns a Set-Cookie header with `Max-Age` appended when it describes a
 * session cookie (non-empty value, no `Max-Age`, no `Expires`). Every other
 * header - deletions, cookies with an explicit lifetime, malformed lines - is
 * returned unchanged.
 *
 * @param {string} header
 * @param {number} [maxAgeSeconds]
 * @returns {string}
 */
function persistSetCookie(header, maxAgeSeconds = PERSIST_SECONDS) {
  if (typeof header !== 'string' || header.trim() === '') return header;
  const parts = header.split(';');
  const first = parts[0];
  const eq = first.indexOf('=');
  if (eq <= 0) return header;
  const value = first.slice(eq + 1).trim();
  if (value === '' || value === '""') return header;
  for (let i = 1; i < parts.length; i += 1) {
    const attribute = parts[i].trim();
    if (/^(max-age|expires)\s*=/i.test(attribute)) return header;
  }
  const trimmed = header.replace(/[\s;]+$/, '');
  return `${trimmed}; Max-Age=${maxAgeSeconds}`;
}

function originOf(address) {
  try {
    return new URL(address).origin;
  } catch {
    return null;
  }
}

/**
 * Returns a shallow copy of `responseHeaders` with session `Set-Cookie` headers
 * for `origin` made persistent, or `null` when nothing should be changed.
 *
 * @param {string} url
 * @param {Record<string, string[]>|undefined} responseHeaders
 * @param {string} origin
 * @param {number} [maxAgeSeconds]
 * @returns {Record<string, string[]>|null}
 */
function persistResponseHeaders(url, responseHeaders, origin, maxAgeSeconds = PERSIST_SECONDS) {
  if (!responseHeaders || typeof responseHeaders !== 'object') return null;
  const targetOrigin = originOf(origin);
  if (targetOrigin === null) return null;
  const urlOrigin = originOf(url);
  if (urlOrigin !== targetOrigin) return null;

  let changed = false;
  const next = { ...responseHeaders };
  for (const key of Object.keys(responseHeaders)) {
    if (key.toLowerCase() !== 'set-cookie') continue;
    const values = responseHeaders[key];
    if (!Array.isArray(values)) continue;
    const updated = values.map((entry) => {
      const after = persistSetCookie(entry, maxAgeSeconds);
      if (after !== entry) changed = true;
      return after;
    });
    next[key] = updated;
  }
  return changed ? next : null;
}

/**
 * Installs an `onHeadersReceived` hook on an Electron session so session
 * cookies from `remoteOrigin` survive app restarts. No URL match pattern is
 * passed because Chromium match patterns ignore ports and would conflate or
 * fail on non-default ports; the handler checks the exact origin instead.
 *
 * @param {{ webRequest: { onHeadersReceived: Function } }} targetSession
 * @param {string} remoteOrigin
 * @param {{ maxAgeSeconds?: number }} [options]
 */
function keepSignedIn(targetSession, remoteOrigin, { maxAgeSeconds = PERSIST_SECONDS } = {}) {
  const targetOrigin = originOf(remoteOrigin);
  if (targetOrigin === null) return;
  targetSession.webRequest.onHeadersReceived((details, callback) => {
    const responseHeaders = persistResponseHeaders(details.url, details.responseHeaders, targetOrigin, maxAgeSeconds);
    if (responseHeaders !== null) callback({ responseHeaders });
    else callback({});
  });
}

module.exports = { PERSIST_SECONDS, persistSetCookie, persistResponseHeaders, keepSignedIn };
