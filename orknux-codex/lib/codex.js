/**
 * The Codex on this computer, spoken to over `codex app-server`: JSON-RPC, a line each way.
 *
 * Codex keeps its own sign-in. Nothing here reads, asks for or sends on a ChatGPT credential: `account/read`
 * says whether somebody is signed in, and signing in is a page of OpenAI's that Codex opens.
 */
'use strict';

const { spawn, spawnSync } = require('node:child_process');
const { EventEmitter } = require('node:events');
const readline = require('node:readline');

const ANSWER_MS = 60_000;

/** Codex is not on this computer, which a caller tells apart from its having failed. */
function notInstalled() {
  return Object.assign(new Error('Codex is not installed on this computer. Install it with: npm install -g @openai/codex'), { missing: true });
}

class Codex extends EventEmitter {
  constructor({ command = 'codex', args = ['app-server'], version, cwd, env = process.env, log = () => undefined }) {
    super();
    Object.assign(this, { command, args, version, cwd, env, log });
    this.next = 1;
    this.waiting = new Map();
    this.child = null;
    this.ready = null;
    this.stopping = false;
  }

  /** Started and greeted; once, however many ask at once, and again after it stopped. */
  start() {
    this.ready ??= this.#start().catch((failed) => {
      this.ready = null;
      this.#ended(failed);
      throw failed;
    });
    return this.ready;
  }

  async #start() {
    this.stopping = false;
    // npm puts a .cmd on Windows, which only a shell runs; the command and its arguments are ours, never a message's.
    const child = spawn(this.command, this.args, { cwd: this.cwd, env: this.env, stdio: ['pipe', 'pipe', 'pipe'], shell: process.platform === 'win32', windowsHide: true });
    this.child = child;
    const failed = new Promise((_, reject) => {
      child.once('error', (error) => reject(error.code === 'ENOENT' ? notInstalled() : error));
      child.once('exit', (code) => reject(this.#absent() ? notInstalled() : new Error(`Codex stopped${code === null ? '' : ` with code ${code}`}.`)));
    });
    failed.catch((error) => { if (this.child === child) this.#ended(error); });
    child.stdin.on('error', () => undefined);
    readline.createInterface({ input: child.stdout }).on('line', (line) => this.#heard(line));
    readline.createInterface({ input: child.stderr }).on('line', (line) => this.log(`codex: ${line.replace(/\u001b\[[0-9;]*m/g, '')}`));
    await Promise.race([failed, this.#ask('initialize', { clientInfo: { name: 'orknux', title: 'Orknux', version: this.version }, capabilities: null })]);
    this.#send({ method: 'initialized' });
  }

  /** On Windows the shell that runs it is what fails where it is missing, so it is looked for by name. */
  #absent() {
    return process.platform === 'win32' && spawnSync('where', [this.command], { env: this.env, windowsHide: true }).status !== 0;
  }

  #ended(error) {
    this.child = null;
    this.ready = null;
    for (const one of this.waiting.values()) { clearTimeout(one.timer); one.reject(error); }
    this.waiting.clear();
    if (!this.stopping) this.emit('ended', error);
  }

  #heard(line) {
    let said;
    try { said = JSON.parse(line); } catch { return; }
    if (said.method !== undefined && said.id !== undefined) this.emit('request', said);
    else if (said.method !== undefined) this.emit('notification', said);
    else {
      const one = this.waiting.get(said.id);
      if (one === undefined) return;
      this.waiting.delete(said.id);
      clearTimeout(one.timer);
      if (said.error) one.reject(new Error(said.error.message ?? 'Codex refused.')); else one.resolve(said.result);
    }
  }

  #send(message) {
    this.child?.stdin.write(`${JSON.stringify(message)}\n`);
  }

  #ask(method, params) {
    const id = this.next++;
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => { this.waiting.delete(id); reject(new Error(`Codex did not answer ${method}.`)); }, ANSWER_MS);
      this.waiting.set(id, { resolve, reject, timer });
      this.#send({ id, method, params });
    });
  }

  async ask(method, params) {
    await this.start();
    return this.#ask(method, params);
  }

  answer(id, result) {
    this.#send({ id, result });
  }

  refuse(id, message) {
    this.#send({ id, error: { code: -32601, message } });
  }

  /** Stopped, and gone: what it writes on its way out is written when this resolves. */
  async stop() {
    const { child } = this;
    if (child === null) return;
    const gone = new Promise((done) => { child.once('close', done); setTimeout(done, 3_000).unref(); });
    this.stopping = true;
    this.#ended(new Error('Codex was stopped.'));
    child.stdin.end();
    child.kill();
    await gone;
  }
}

module.exports = { Codex };
