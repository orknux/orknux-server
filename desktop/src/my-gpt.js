'use strict';

/*
 * My GPT in this app: the person's own Codex on this computer, answering their
 * chats in the Orknux this app shows. The work is orknux-codex's, which also runs
 * on its own; this holds the one bridge the app runs, and what a page may ask of
 * it. No Electron in here, so `node --test` covers it (my-gpt.test.js).
 *
 * A page may only ask. Which computer is connected to which server, and the
 * folder Codex works in, are confirmed in a dialog of the app's, so no page can
 * put Codex to work here behind anybody's back. Neither the credential nor
 * anything of the ChatGPT sign-in ever reaches a page.
 */

const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { EventEmitter } = require('node:events');

/** Beside this app's own source in a checkout, and beside its resources in a package. */
function library(packaged, resourcesPath) {
  return packaged ? path.join(resourcesPath, 'orknux-codex') : path.join(__dirname, '..', '..', 'orknux-codex');
}

/** Where Codex is often installed and a program started from a desktop, not a terminal, does not look. */
function searchPath(env = process.env, home = os.homedir()) {
  const more = process.platform === 'win32'
    ? [env.APPDATA && path.join(env.APPDATA, 'npm')]
    : [path.join(home, '.local', 'bin'), path.join(home, '.npm-global', 'bin'), '/usr/local/bin', '/opt/homebrew/bin'];
  const name = Object.keys(env).find((one) => one.toUpperCase() === 'PATH') ?? 'PATH';
  return { ...env, [name]: [env[name], ...more].filter(Boolean).join(path.delimiter) };
}

class MyGpt extends EventEmitter {
  /**
   * @param {object} given
   * @param {string} given.from the directory of orknux-codex
   * @param {string} given.dir where the bridge keeps its settings and credential
   * @param {() => string|null} given.server the address of the server this app shows
   * @param {(server: string) => Promise<string|null>} given.askFolder the app's dialog: the folder, or null where the person changed their mind
   * @param {(url: string) => void} given.browse opens a page in the browser
   */
  constructor({ from, dir, server, askFolder, browse, fetch, log = () => undefined, command, env = searchPath() }) {
    super();
    const { Bridge, State, VERSION, PAIRING_LINK } = require(path.join(from, 'lib', 'bridge.js'));
    const { Codex } = require(path.join(from, 'lib', 'codex.js'));
    Object.assign(this, { server, askFolder, browse, pairingLink: PAIRING_LINK });
    this.held = new State(dir);
    this.bridge = new Bridge({ state: this.held, fetch, log, codex: new Codex({ version: VERSION, env, log, ...(command && { command }) }) });
    this.account = null;
    this.installed = null;
    this.error = null;
    this.bridge.on('status', () => this.#moved());
    this.bridge.on('account', (said) => {
      this.error = said?.success === false ? said.error ?? 'Signing in did not work.' : null;
      this.look().catch(() => undefined);
    });
  }

  /** What a page is told: never the credential. */
  get state() {
    const paired = this.#paired();
    return {
      installed: this.installed,
      account: this.account,
      paired,
      connected: paired && this.bridge.status.connected,
      user: paired ? this.held.get('user') : '',
      folder: this.held.get('folder'),
      may: this.held.get('may'),
      approves: this.held.get('approves'),
      rules: this.held.get('rules'),
      error: this.error ?? this.bridge.status.error,
    };
  }

  #moved() { this.emit('state', this.state); return this.state; }

  /** Connected to the server this app shows, and not to one it showed before. */
  #paired() { return this.held.get('credential') !== '' && this.held.get('server') === this.server(); }

  /** Asks Codex whether it is there and who it is signed in as. */
  async look() {
    try {
      this.account = await this.bridge.account();
      this.installed = true;
    } catch (failed) {
      this.account = null;
      this.installed = failed.missing === true ? false : this.installed;
      if (failed.missing !== true) this.error = failed.message;
    }
    return this.#moved();
  }

  /** At the app's start: goes on where the last one stopped, where this computer is connected to this server. */
  resume() {
    if (!this.#paired()) return;
    try {
      this.bridge.start();
    } catch (failed) {
      this.error = failed.message;
      this.#moved();
    }
  }

  async connect(link) {
    const found = this.pairingLink.exec(String(link));
    if (found === null || found[1] !== this.server()) throw new Error('That is not a pairing link of this server\'s.');
    const folder = await this.askFolder(this.server());
    if (folder === null) return this.state;
    await this.bridge.stop();
    this.error = null;
    await this.bridge.pair(String(link));
    this.held.set({ folder });
    this.bridge.start();
    return this.look();
  }

  async disconnect() {
    await this.bridge.stop();
    // Which Codex thread each chat was belongs to the server being left; the rules and the folder are the person's.
    this.held.set({ server: '', credential: '', user: '', threads: {} });
    this.error = null;
    return this.#moved();
  }

  async chooseFolder() {
    const folder = await this.askFolder(this.server());
    if (folder !== null) this.held.set({ folder });
    this.error = null;
    if (folder !== null && this.#paired()) this.bridge.start();
    return this.#moved();
  }

  /** Codex's own sign-in, in the browser; it hears by itself when it is done. */
  async signIn() {
    this.error = null;
    const url = await this.bridge.signIn();
    if (!/^https:\/\/([\w-]+\.)*openai\.com\//.test(url)) throw new Error('Codex named a sign-in page that is not OpenAI\'s.');
    this.browse(url);
    return this.#moved();
  }

  async signOut() {
    await this.bridge.signOut();
    return this.look();
  }

  /** The person's choices from the page; anything else named is refused by leaving it out, and a wrong value by State. */
  set(changes) {
    const taken = {};
    for (const name of ['may', 'approves']) if (typeof changes?.[name] === 'string') taken[name] = changes[name];
    if (Array.isArray(changes?.rules)) taken.rules = changes.rules.slice(0, 200).map((rule) => ({ pattern: String(rule?.pattern ?? '').trim(), then: rule?.then }));
    this.held.set(taken);
    return this.#moved();
  }

  stop() { return this.bridge.stop(); }
}

/** Whether orknux-codex came with this copy of the app. */
function present(from) { return fs.existsSync(path.join(from, 'lib', 'bridge.js')); }

module.exports = { MyGpt, library, present, searchPath };
