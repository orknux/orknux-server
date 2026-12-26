/** What the bridge keeps on this computer: where it connects, what Codex may do, and which Codex thread each chat is. */
'use strict';

const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { refusal, ALLOW, ASK } = require('./rules');

const DEFAULT_DIR = path.join(os.homedir(), '.orknux', 'codex');

const FRESH = {
  server: '',
  credential: '',
  user: '',
  /** The folder Codex works in; asked for before the first start and never guessed as somebody's home. */
  folder: '',
  /** `read`: read files, ask before anything else. `write`: may also change files in the folder. */
  may: 'read',
  /** `ask`: the person, in the chat. `auto`: Codex's own reviewer, which these rules never reach. */
  approves: 'ask',
  rules: [],
  threads: {},
};

class State {
  constructor(dir = process.env.ORKNUX_CODEX_DIR ?? DEFAULT_DIR) {
    this.dir = dir;
    this.file = path.join(dir, 'config.json');
    let held = {};
    try {
      held = JSON.parse(fs.readFileSync(this.file, 'utf8'));
    } catch (failed) {
      // A file that is there and cannot be read holds rules and a credential: say so rather than write over it.
      if (failed.code !== 'ENOENT') throw new Error(`${this.file} could not be read: ${failed.message}`);
    }
    this.held = { ...structuredClone(FRESH), ...held };
  }

  get(name) { return this.held[name]; }

  set(changes) {
    if (changes.may !== undefined && !['read', 'write'].includes(changes.may)) throw new Error('Unknown choice of what Codex may do.');
    if (changes.approves !== undefined && !['ask', 'auto'].includes(changes.approves)) throw new Error('Unknown choice of who approves.');
    if (changes.rules !== undefined) {
      for (const rule of changes.rules) {
        const why = refusal(rule.pattern) ?? ([ALLOW, ASK].includes(rule.then) ? null : 'A rule allows or asks.');
        if (why !== null) throw new Error(why);
      }
    }
    Object.assign(this.held, changes);
    fs.mkdirSync(this.dir, { recursive: true, mode: 0o700 });
    const next = `${this.file}.new`;
    fs.writeFileSync(next, JSON.stringify(this.held, null, 2), { mode: 0o600 });
    fs.renameSync(next, this.file);
  }

  allow(pattern) {
    if (!this.held.rules.some((rule) => rule.pattern === pattern && rule.then === ALLOW)) this.set({ rules: [...this.held.rules, { pattern, then: ALLOW }] });
  }

  thread(chat) { return this.held.threads[chat] ?? null; }

  keepThread(chat, thread) { this.set({ threads: { ...this.held.threads, [chat]: thread } }); }
}

module.exports = { State };
