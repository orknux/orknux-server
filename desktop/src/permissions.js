'use strict';

/**
 * What a page may ask this app's browser for, and which plain-http server it counts as secure.
 *
 * Chromium gives a microphone only to a secure page, and a server on the local network is usually reached over
 * plain http. The one server the person connected to is therefore named to Chromium as secure - never a pattern,
 * never another address. The switch is read once, before the app is ready.
 */

const { classify } = require('./links');

/** The origin to name as secure for [server], or null where there is none or it already is one (https). */
function plainOrigin(server) {
  if (!server) return null;
  try {
    const url = new URL(server);
    return url.protocol === 'http:' ? url.origin : null;
  } catch {
    return null;
  }
}

/**
 * Whether the app has to start again before a page of [remote] has a microphone: it is reached over plain http and
 * is not the origin this run was started with - the first connection, or a move to another server. [again] says this
 * run is already such a restart, which is never followed by another.
 */
function needsRestart(remote, trusted, again) {
  const origin = plainOrigin(remote);
  return origin !== null && origin !== trusted && !again;
}

/** What the interface uses. The camera is not among it: `media` is allowed for sound alone, below. */
const ALLOWED = new Set(['media', 'notifications', 'clipboard-read', 'clipboard-sanitized-write', 'fullscreen']);

/** Whether [permission] is given to a page at [origin], where the interface is at [port]. [media] is what of `media` was asked. */
function permitted(permission, origin, port, media = []) {
  if (!ALLOWED.has(permission)) return false;
  if (permission === 'media' && media.includes('video')) return false;
  return Boolean(origin) && classify(origin, port).kind === 'ours';
}

module.exports = { plainOrigin, needsRestart, permitted };
