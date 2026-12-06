/*
 * "Open in Orknux" from the file manager, without Electron: `node --test`
 * covers it.
 *
 * Explorer's right-click entry and a Linux file manager's Open With both start
 * the app with the files on its command line - Explorer once per file, so five
 * files chosen together are five starts within a moment of each other. The
 * first start is this app; every other one reaches it as `second-instance`
 * with its own command line. What arrives is gathered for a moment into one
 * batch, and a batch is one new chat with the files attached: the page asks
 * for it by its id, once, and the files are read only then.
 */
const fs = require('node:fs');
const path = require('node:path');
const { fileURLToPath } = require('node:url');

/** How long after the last file arrives the batch is handed over: Explorer's starts for one choice land well inside it. */
const GATHER_MILLIS = 400;
/** More than this many files in one go is a slip of the hand, not a chat; the rest are named as left out. */
const MOST_FILES = 20;

/**
 * The files a command line names, as absolute paths.
 *
 * What the system passes is the file's path on Windows and a path or a
 * `file://` address on Linux (the desktop entry's `%U`); `--open` before them
 * is only a marker. Anything else on the line - Chromium's own switches, the
 * app's directory under `electron .`, a folder, something gone since - is not
 * a file to open and is passed over, so a plain start opens nothing.
 */
function filesOf(argv, cwd, skip) {
  const found = [];
  for (const word of argv.slice(skip)) {
    if (typeof word !== 'string' || word === '' || word.startsWith('-')) continue;
    let candidate = word;
    if (/^file:\/\//i.test(word)) {
      try {
        candidate = fileURLToPath(word);
      } catch {
        continue;
      }
    } else if (/^[a-z][a-z0-9+.-]+:\/\//i.test(word)) {
      continue;
    }
    const full = path.resolve(cwd, candidate);
    try {
      if (fs.statSync(full).isFile() && !found.includes(full)) found.push(full);
    } catch {
      // Gone, or not ours to read: nothing to open.
    }
  }
  return found;
}

/** A content type from the name, for what the chat shows inline; anything not known goes as bytes and the server decides. */
const TYPES = {
  '.txt': 'text/plain', '.log': 'text/plain', '.md': 'text/markdown', '.csv': 'text/csv', '.tsv': 'text/tab-separated-values',
  '.json': 'application/json', '.xml': 'application/xml', '.yaml': 'application/yaml', '.yml': 'application/yaml',
  '.html': 'text/html', '.htm': 'text/html', '.pdf': 'application/pdf',
  '.png': 'image/png', '.jpg': 'image/jpeg', '.jpeg': 'image/jpeg', '.gif': 'image/gif', '.webp': 'image/webp', '.svg': 'image/svg+xml',
  '.mp3': 'audio/mpeg', '.wav': 'audio/wav', '.ogg': 'audio/ogg', '.m4a': 'audio/mp4', '.mp4': 'video/mp4', '.webm': 'video/webm',
  '.zip': 'application/zip',
  '.docx': 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
  '.xlsx': 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
  '.pptx': 'application/vnd.openxmlformats-officedocument.presentationml.presentation',
};

function typeOf(file) {
  return TYPES[path.extname(file).toLowerCase()] ?? 'application/octet-stream';
}

/**
 * The batches waiting for a page: gathered as they arrive, handed over once.
 *
 * `ready(id)` is called when a batch is complete - the app opens the chat page
 * on it - and `take(id)` is the page asking for its files, which reads them and
 * forgets the batch, so an address reloaded or copied opens nothing twice.
 */
class Opened {
  constructor({ ready, gatherMillis = GATHER_MILLIS, mostFiles = MOST_FILES, timers = { setTimeout, clearTimeout } }) {
    this.ready = ready;
    this.gatherMillis = gatherMillis;
    this.mostFiles = mostFiles;
    this.timers = timers;
    this.batches = new Map();
    this.gathering = null;
    this.timer = null;
    this.next = 1;
  }

  /** Files from one start; joined to the batch still gathering, or the first of a new one. */
  add(files) {
    if (files.length === 0) return;
    if (this.gathering === null) {
      this.gathering = { id: `${Date.now().toString(36)}-${this.next++}`, files: [] };
    }
    for (const file of files) if (!this.gathering.files.includes(file)) this.gathering.files.push(file);
    if (this.timer !== null) this.timers.clearTimeout(this.timer);
    this.timer = this.timers.setTimeout(() => this.close(), this.gatherMillis);
  }

  close() {
    this.timer = null;
    const batch = this.gathering;
    this.gathering = null;
    if (batch === null) return;
    this.batches.set(batch.id, batch.files);
    this.ready(batch.id);
  }

  /**
   * The batch's files, read now: `{ name, type, bytes }` for each, and what was
   * left out by name with the reason. Null for an id that is not waiting.
   */
  take(id) {
    const files = this.batches.get(id);
    if (files === undefined) return null;
    this.batches.delete(id);
    const taken = [];
    const left = [];
    files.forEach((file, at) => {
      const name = path.basename(file);
      if (at >= this.mostFiles) {
        left.push({ name, reason: 'too many files at once' });
        return;
      }
      try {
        taken.push({ name, type: typeOf(file), bytes: fs.readFileSync(file) });
      } catch (failure) {
        left.push({ name, reason: failure.code === 'ENOENT' ? 'it is gone' : 'it could not be read' });
      }
    });
    return { files: taken, left };
  }
}

module.exports = { Opened, filesOf, typeOf, GATHER_MILLIS, MOST_FILES };
