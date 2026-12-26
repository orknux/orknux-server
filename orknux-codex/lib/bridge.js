/**
 * My GPT's half on the person's computer (#99).
 *
 * Asks the person's Orknux for their messages (GET /api/codex/next, a long poll), hands each to the Codex
 * running here, and posts what Codex says back. Codex does every model call under its own sign-in; Orknux
 * never sees a ChatGPT credential, and Codex never sees Orknux's. Nothing listens on this computer.
 *
 * One Codex thread per Orknux chat, kept across restarts. What Codex may not do without a word is put in the
 * chat as a card and waits there, unless a rule of the person's allows it (rules.js).
 */
'use strict';

const { EventEmitter } = require('node:events');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { Codex } = require('./codex');
const { State } = require('./state');
const rules = require('./rules');

const { version: VERSION } = require('../package.json');
const WAIT_SECONDS = 25;
const RETRY_MS = 3_000;
const WORKING_MS = 45_000;
const POST_TRIES = 6;
const KEPT_MS = 7 * 24 * 60 * 60 * 1000;
const TOLD = 'You are answering in a chat in Orknux: the person reads your messages there, not in a terminal. '
  + 'Write Markdown. They are the person who runs you on this computer. When you want to change something you may not, ask for the approval; '
  + 'they are shown it in the chat with the command.';

const CODE = '[A-HJ-NP-Za-hj-np-z2-9]{3}-?[A-HJ-NP-Za-hj-np-z2-9]{3}';
const PAIRING_LINK = new RegExp(`^\\s*(https?://.+)/pair/(${CODE})/?\\s*$`);

/** Not to be tried again: Orknux no longer takes this computer's credential. */
class Disconnected extends Error {}

class Bridge extends EventEmitter {
  /** `fetch` is how Orknux is reached: the desktop app hands its own, which knows the system's proxy and certificates. */
  constructor({ state = new State(), codex, log = () => undefined, retryMs = RETRY_MS, fetch = globalThis.fetch } = {}) {
    super();
    Object.assign(this, { state, log, retryMs, fetch });
    this.codex = codex ?? new Codex({ version: VERSION, log });
    this.running = false;
    this.status = { connected: false, error: null };
    /** By Orknux chat: the turn Codex is on for it. */
    this.turns = new Map();
    this.chats = new Map();
    /** By Orknux's id for the card: what Codex is waiting to hear. */
    this.approvals = new Map();
    this.loaded = new Set();
    this.order = new Map();
    /** The last turns that ended: one can end before the answer that says it began. */
    this.finished = new Set();
    this.codex.on('notification', (said) => this.#notified(said));
    this.codex.on('request', (asked) => this.#asked(asked).catch((failed) => this.log(`a request of Codex's failed: ${failed.message}`)));
    this.codex.on('ended', (error) => this.#codexEnded(error));
  }

  /** Trades a pairing link Orknux shows for this computer's own credential. */
  async pair(link) {
    const found = PAIRING_LINK.exec(link);
    if (found === null) throw new Error('That is not a pairing link. Make one in Orknux: Preferences › Connected clients › Connect a client.');
    const [, server, code] = found;
    const answer = await this.fetch(`${server}/api/clients/pair`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ code, client: 'Codex', name: `Codex on ${os.hostname()}` }),
    });
    const said = await answer.json().catch(() => ({}));
    if (!answer.ok || !said.credential) throw new Error(said.error ?? `Orknux answered ${answer.status} to the pairing link.`);
    this.state.set({ server, credential: said.credential, user: said.user ?? '' });
  }

  /** Whether somebody is signed in to Codex, and as what: `{ signedIn, email, plan }`. */
  async account() {
    const { account, requiresOpenaiAuth } = await this.codex.ask('account/read', {});
    return { signedIn: account !== null || !requiresOpenaiAuth, email: account?.email ?? null, plan: account?.planType ?? null };
  }

  /** The page of OpenAI's to sign in on; Codex itself hears when it is done, and `account` is emitted. */
  async signIn() {
    const answer = await this.codex.ask('account/login/start', { type: 'chatgpt' });
    return answer.authUrl;
  }

  async signOut() {
    await this.codex.ask('account/logout', undefined);
  }

  start() {
    if (this.running) return;
    if (this.state.get('server') === '' || this.state.get('credential') === '') throw new Error('Not connected to an Orknux yet: give it a pairing link.');
    const folder = this.state.get('folder');
    if (folder === '' || !fs.statSync(folder, { throwIfNoEntry: false })?.isDirectory()) throw new Error('Choose the folder Codex works in.');
    this.#tidy();
    this.running = true;
    this.aborter = new AbortController();
    this.polling = this.#poll();
  }

  async stop() {
    if (this.running) {
      this.running = false;
      this.aborter.abort();
      await this.#post('/api/codex/bye?client=Codex', {}, 1).catch(() => undefined);
      await this.polling;
    }
    for (const id of [...this.approvals.keys()]) await this.#settle(id, 'Codex was disconnected');
    await this.codex.stop();
    this.#say({ connected: false, error: null });
  }

  #say(status) {
    if (status.connected === this.status.connected && status.error === this.status.error) return;
    this.status = status;
    this.emit('status', status);
  }

  #headers() { return { Authorization: `Bearer ${this.state.get('credential')}` }; }

  async #poll() {
    const query = new URLSearchParams({ wait: String(WAIT_SECONDS), client: 'Codex', version: VERSION, capabilities: 'files' });
    while (this.running) {
      try {
        // A poll says nothing for as long as there is nothing to say, so whether Orknux is there is asked first.
        const door = this.status.connected ? `next?${query}` : 'hello';
        const answer = await this.fetch(`${this.state.get('server')}/api/codex/${door}`, { headers: this.#headers(), signal: this.aborter.signal });
        if (answer.status === 401 || answer.status === 403) throw new Disconnected('Orknux no longer knows this computer. Connect it again with a new pairing link.');
        if (answer.status === 404) throw new Error('This Orknux is too old for My GPT.');
        if (!answer.ok) throw new Error(`Orknux answered ${answer.status}.`);
        const greeted = !this.status.connected;
        this.#say({ connected: true, error: null });
        if (greeted) await answer.arrayBuffer();
        else if (answer.status === 200) this.#take(await answer.json());
      } catch (failed) {
        if (!this.running) return;
        this.#say({ connected: false, error: failed instanceof Disconnected ? failed.message : `Orknux could not be reached: ${failed.message}` });
        if (failed instanceof Disconnected) { this.running = false; return; }
        await new Promise((done) => setTimeout(done, this.retryMs));
      }
    }
  }

  async #post(where, body, tries = POST_TRIES) {
    for (let attempt = 1; ; attempt += 1) {
      try {
        const answer = await this.fetch(`${this.state.get('server')}${where}`, {
          method: 'POST', headers: { ...this.#headers(), 'Content-Type': 'application/json' }, body: JSON.stringify(body),
        });
        if (answer.status < 500) return answer;
        throw new Error(`Orknux answered ${answer.status}.`);
      } catch (failed) {
        if (attempt >= tries) throw failed;
        await new Promise((done) => setTimeout(done, Math.min(this.retryMs * attempt, 15_000)));
      }
    }
  }

  /** One command of Orknux's; a chat's are taken in the order they came, and one chat never waits on another. */
  #take({ action, arguments: said }) {
    if (action === 'approval') { this.#decided(said); return; }
    const chat = String(said?.chat_id ?? '');
    if (chat === '') return;
    const work = action === 'message' ? () => this.#message(chat, said) : action === 'stop' ? () => this.#interrupt(chat) : null;
    if (work === null) return;
    const before = this.order.get(chat) ?? Promise.resolve();
    const after = before.then(work).catch(async (failed) => {
      this.log(`chat ${chat}: ${failed.message}`);
      if (action === 'message') await this.#reply(chat, `Codex could not take this: ${failed.message}`);
    }).catch((failed) => this.log(`chat ${chat}: ${failed.message}`));
    this.order.set(chat, after);
    after.then(() => { if (this.order.get(chat) === after) this.order.delete(chat); });
  }

  #reply(chat, text) { return this.#post('/api/codex/replies', { chat_id: chat, text }); }

  /** What Codex may do, said with every turn, so a change holds for chats already open. */
  #may() {
    const folder = this.state.get('folder');
    return {
      cwd: folder,
      approvalPolicy: 'on-request',
      approvalsReviewer: this.state.get('approves') === 'auto' ? 'auto_review' : 'user',
      sandboxPolicy: this.state.get('may') === 'write'
        ? { type: 'workspaceWrite', writableRoots: [folder], networkAccess: false, excludeTmpdirEnvVar: false, excludeSlashTmp: false }
        : { type: 'readOnly', networkAccess: false },
    };
  }

  /** The Codex thread of `chat`: the one it had, or a new one. Says whether it is new, and so has none of the chat's past. */
  async #thread(chat) {
    const { cwd, approvalPolicy, approvalsReviewer } = this.#may();
    const settings = { cwd, approvalPolicy, approvalsReviewer, sandbox: this.state.get('may') === 'write' ? 'workspace-write' : 'read-only', developerInstructions: TOLD };
    const kept = this.state.thread(chat);
    if (kept !== null) {
      if (this.loaded.has(kept)) return { id: kept, fresh: false };
      try {
        await this.codex.ask('thread/resume', { threadId: kept, ...settings, excludeTurns: true });
        this.#hold(chat, kept);
        return { id: kept, fresh: false };
      } catch (failed) {
        this.log(`chat ${chat}'s Codex thread could not be opened again, so it starts a new one: ${failed.message}`);
      }
    }
    const { thread } = await this.codex.ask('thread/start', settings);
    this.state.keepThread(chat, thread.id);
    this.#hold(chat, thread.id);
    return { id: thread.id, fresh: true };
  }

  #hold(chat, thread) { this.loaded.add(thread); this.chats.set(thread, chat); }

  async #message(chat, said) {
    const { signedIn } = await this.account();
    if (!signedIn) {
      await this.#reply(chat, 'Codex isn\'t signed in on your computer. Sign in with ChatGPT in the Orknux app under Preferences › My GPT, or run `codex login`, then send this again.');
      return;
    }
    const thread = await this.#thread(chat);
    const input = [];
    if (thread.fresh && Number(said.earlier ?? 0) > 0) {
      const past = await this.#past(chat, String(said.text ?? ''));
      if (past !== '') input.push({ type: 'text', text: past, text_elements: [] });
    }
    const files = await this.#files(chat, said.files);
    const named = files.map((file) => (file.error ? `\n\n(${file.name} could not be fetched: ${file.error})` : `\n\nAttached: ${file.path}`)).join('');
    input.push({ type: 'text', text: `${said.text ?? ''}${named}`, text_elements: [] });
    for (const file of files) if (file.path && /^image\/(png|jpeg|gif|webp)$/.test(file.type)) input.push({ type: 'localImage', path: file.path });

    const running = this.turns.get(chat);
    if (running !== undefined) {
      try {
        await this.codex.ask('turn/steer', { threadId: thread.id, expectedTurnId: running.id, input });
        return;
      } catch (failed) {
        // It ended in between: then this is the next turn's.
        this.log(`chat ${chat}: ${failed.message}`);
      }
    }
    const { turn } = await this.codex.ask('turn/start', { threadId: thread.id, input, ...this.#may() });
    this.#open(chat, turn.id);
  }

  /** Turn `id` is on in `chat`. Heard of from the answer and from `turn/started`, in either order, and possibly after its end. */
  #open(chat, id) {
    const held = this.turns.get(chat);
    if (held?.id === id || this.finished.has(id)) return;
    if (held !== undefined) clearInterval(held.working);
    const working = setInterval(() => { this.#activity(chat, 'working'); }, WORKING_MS);
    working.unref();
    this.turns.set(chat, { id, said: [], working, stopped: false });
  }

  async #interrupt(chat) {
    const turn = this.turns.get(chat);
    const thread = this.state.thread(chat);
    if (turn === undefined || thread === null) return;
    turn.stopped = true;
    for (const [id, held] of this.approvals) {
      if (held.chat !== chat) continue;
      this.codex.answer(held.request, held.answers.refuse);
      await this.#settle(id, 'Stopped');
    }
    await this.codex.ask('turn/interrupt', { threadId: thread, turnId: turn.id });
  }

  #activity(chat, phase, more = {}) {
    this.#post('/api/codex/activity', { chat_id: chat, phase, ...more }, 1).catch(() => undefined);
  }

  #notified({ method, params }) {
    if (method === 'account/login/completed' || method === 'account/updated') { this.emit('account', params); return; }
    if (method === 'serverRequest/resolved') { this.#resolved(params); return; }
    const chat = this.chats.get(params?.threadId);
    if (chat === undefined) return;
    if (method === 'turn/started') { this.#open(chat, params.turn.id); return; }
    const turn = this.turns.get(chat);
    if (method === 'item/started' || method === 'item/completed') {
      const { item } = params;
      if (item.type === 'agentMessage') {
        if (method === 'item/completed' && turn !== undefined && item.text.trim() !== '') turn.said.push(item);
        return;
      }
      const seen = describe(item);
      if (seen === null) return;
      const failed = ['failed', 'declined'].includes(item.status);
      this.#activity(chat, method === 'item/started' ? 'start' : failed ? 'failed' : 'end', {
        id: item.id, tool: seen.tool, summary: (method === 'item/started' ? seen.asked : seen.came).slice(0, 500),
      });
      return;
    }
    if (method === 'item/autoApprovalReview/completed') {
      const { review, reviewId, action } = params;
      const verdict = review.status === 'approved' ? 'Allowed' : review.status === 'denied' ? 'Refused' : `Not decided (${review.status})`;
      const about = action?.command ?? action?.host ?? '';
      this.#activity(chat, 'start', { id: reviewId, tool: 'Automatic review', summary: String(about).slice(0, 500) });
      this.#activity(chat, review.status === 'approved' ? 'end' : 'failed', {
        id: reviewId, tool: 'Automatic review', summary: [verdict, review.riskLevel && `${review.riskLevel} risk`, review.rationale].filter(Boolean).join(' · ').slice(0, 500),
      });
      return;
    }
    if (method === 'turn/completed') this.#finished(chat, params.turn).catch((error) => this.log(`chat ${chat}: the reply was not delivered: ${error.message}`));
  }

  async #finished(chat, ended) {
    const turn = this.turns.get(chat);
    this.finished.add(ended.id);
    if (this.finished.size > 100) this.finished.delete(this.finished.values().next().value);
    if (turn === undefined || turn.id !== ended.id) return;
    clearInterval(turn.working);
    this.turns.delete(chat);
    for (const [id, held] of this.approvals) if (held.chat === chat) await this.#settle(id, 'No longer needed');
    // What it said on the way is working; the answer is what it calls its final one, or everything where it calls nothing that.
    const final = turn.said.filter((one) => one.phase === 'final_answer');
    const text = (final.length > 0 ? final : turn.said).map((one) => one.text.trim()).join('\n\n');
    if (ended.status === 'failed') {
      const why = `Codex stopped: ${ended.error?.message ?? 'it gave no reason.'}`;
      await this.#reply(chat, text === '' ? why : `${text}\n\n${why}`);
      return;
    }
    if (turn.stopped) return;
    if (text !== '') await this.#reply(chat, text); else await this.#post('/api/codex/activity', { chat_id: chat, phase: 'stop' });
  }

  #codexEnded(error) {
    this.loaded.clear();
    for (const [chat, turn] of this.turns) {
      clearInterval(turn.working);
      this.#reply(chat, `Codex stopped before it finished: ${error.message}`).catch((failed) => this.log(`chat ${chat}: ${failed.message}`));
    }
    this.turns.clear();
    for (const id of [...this.approvals.keys()]) this.#settle(id, 'Codex stopped');
  }

  async #asked({ id, method, params }) {
    const chat = this.chats.get(params?.threadId);
    const wanted = approvalOf(method, params, this.state);
    if (wanted === null) {
      // Questions and forms are not carried: answered with nothing, and Codex asks in its reply instead.
      if (method === 'item/tool/requestUserInput') this.codex.answer(id, { answers: {} });
      else if (method === 'mcpServer/elicitation/request') this.codex.answer(id, { action: 'decline', content: null, _meta: null });
      else this.codex.refuse(id, 'Not something Orknux can answer.');
      return;
    }
    if (chat === undefined) { this.codex.answer(id, wanted.answers.refuse); return; }
    if (wanted.command !== null && rules.decide(this.state.get('rules'), wanted.command) === rules.ALLOW) {
      this.codex.answer(id, wanted.answers.allow);
      return;
    }
    let asked = null;
    try {
      const answer = await this.#post('/api/codex/approvals', { chat_id: chat, ...wanted.card });
      if (answer.status === 201) asked = (await answer.json()).approval_id;
    } catch (failed) {
      this.log(`an approval could not be shown: ${failed.message}`);
    }
    // Nobody can be asked, so the answer is no.
    if (asked === null) { this.codex.answer(id, wanted.answers.refuse); return; }
    this.approvals.set(asked, { chat, request: id, answers: wanted.answers });
  }

  #decided({ approval_id: id, decision, rule }) {
    const held = this.approvals.get(id);
    if (held === undefined) { this.log(`a decision on approval ${id} came after Codex stopped waiting for it`); return; }
    this.approvals.delete(id);
    if (decision === 'allow-always') {
      const why = rules.refusal(rule);
      // The command they were looking at is allowed either way; a rule that cannot be kept is said, not guessed at.
      if (why === null) this.state.allow(rule); else this.#reply(held.chat, `The rule was not kept: ${why}`).catch(() => undefined);
    }
    this.codex.answer(held.request, decision === 'allow' || decision === 'allow-always' ? held.answers.allow : decision === 'allow-in-chat' ? held.answers.allowInChat : held.answers.refuse);
  }

  #resolved({ requestId }) {
    for (const [id, held] of this.approvals) if (held.request === requestId) this.#settle(id, 'No longer needed');
  }

  async #settle(id, outcome) {
    if (!this.approvals.delete(id)) return;
    await this.#post(`/api/codex/approvals/${id}/settled`, { outcome }, 2).catch((failed) => this.log(`approval ${id}: ${failed.message}`));
  }

  /** Files fetched for a chat are kept a week. */
  #tidy() {
    const kept = path.join(this.state.dir, 'files');
    try {
      for (const chat of fs.readdirSync(kept)) {
        for (const at of fs.readdirSync(path.join(kept, chat))) {
          if (Number(at) < Date.now() - KEPT_MS) fs.rmSync(path.join(kept, chat, at), { recursive: true, force: true });
        }
      }
    } catch (failed) {
      if (failed.code !== 'ENOENT') this.log(`old files could not be removed: ${failed.message}`);
    }
  }

  /** What was said in the chat before this Codex thread, as the start of its first message. */
  async #past(chat, sending) {
    try {
      const answer = await this.fetch(`${this.state.get('server')}/api/codex/chats/${chat}/messages`, { headers: this.#headers() });
      if (!answer.ok) return '';
      const { messages } = await answer.json();
      if (messages.at(-1)?.role === 'user' && messages.at(-1).text.trim() === sending.trim()) messages.pop();
      if (messages.length === 0) return '';
      return `Earlier in this chat, before you joined it:\n\n${messages.map((one) => `${one.role === 'user' ? 'Person' : 'Assistant'}: ${one.text}`).join('\n\n')}\n\nThe message to answer follows.`;
    } catch (failed) {
      this.log(`chat ${chat}'s earlier messages could not be read: ${failed.message}`);
      return '';
    }
  }

  async #files(chat, files) {
    const fetched = [];
    for (const file of Array.isArray(files) ? files : []) {
      try {
        const answer = await this.fetch(new URL(file.url, `${this.state.get('server')}/`), { headers: this.#headers() });
        if (!answer.ok) throw new Error(answer.status === 410 ? 'the link ran out' : `Orknux answered ${answer.status}`);
        const folder = path.join(this.state.dir, 'files', chat.replace(/\W/g, '_'), String(Date.now()));
        fs.mkdirSync(folder, { recursive: true, mode: 0o700 });
        // The name is whatever somebody called it: never a path, and never one Windows reads as a device.
        const name = path.basename(String(file.name).replace(/[\\/:*?"<>|\u0000-\u001f]/g, '_')).replace(/^\.+/, '_').slice(-120) || 'file';
        const where = path.join(folder, `${fetched.length + 1}-${name}`);
        fs.writeFileSync(where, Buffer.from(await answer.arrayBuffer()), { mode: 0o600 });
        fetched.push({ name: file.name, type: file.contentType, path: where });
      } catch (failed) {
        fetched.push({ name: file.name, error: failed.message });
      }
    }
    return fetched;
  }
}

/** How an item of Codex's work is drawn in the chat: what it is, what it was asked and what came of it. Null for one that is not work. */
function describe(item) {
  switch (item.type) {
    case 'commandExecution': return { tool: 'Command', asked: item.command, came: (item.aggregatedOutput ?? '').trim() || (item.exitCode === null ? item.status : `Exit code ${item.exitCode}`) };
    case 'fileChange': { const paths = item.changes.map((one) => one.path).join(', '); return { tool: 'Change files', asked: paths, came: paths }; }
    case 'mcpToolCall': return { tool: `${item.server} · ${item.tool}`, asked: JSON.stringify(item.arguments ?? {}), came: item.error?.message ?? item.status };
    case 'webSearch': return { tool: 'Web search', asked: item.query ?? '', came: 'Done' };
    default: return null;
  }
}

/** The card for something Codex asks to be allowed, and what each answer to it is in Codex's words; null for a request that is not one. */
function approvalOf(method, params, state) {
  if (method === 'item/commandExecution/requestApproval') {
    const answers = { allow: { decision: 'accept' }, allowInChat: { decision: 'acceptForSession' }, refuse: { decision: 'decline' } };
    const network = params.networkApprovalContext;
    if (network) return { command: null, answers, card: { question: 'Codex wants to use the network', subject: network.host ?? params.command ?? '', detail: params.reason ?? '' } };
    const command = params.command ?? '';
    const where = params.cwd && params.cwd !== state.get('folder') ? `In ${params.cwd}` : '';
    const rule = rules.suggest(command);
    return {
      command,
      answers,
      card: { question: 'Codex wants to run a command', subject: rules.shown(command), detail: [params.reason, where].filter(Boolean).join('\n'), ...(rule === null ? {} : { rule }) },
    };
  }
  if (method === 'item/fileChange/requestApproval') {
    return {
      command: null,
      answers: { allow: { decision: 'accept' }, allowInChat: { decision: 'acceptForSession' }, refuse: { decision: 'decline' } },
      card: { question: 'Codex wants to change files', subject: params.grantRoot ?? state.get('folder'), detail: params.reason ?? '' },
    };
  }
  if (method === 'item/permissions/requestApproval') {
    return {
      command: null,
      answers: {
        allow: { permissions: params.permissions, scope: 'turn' },
        allowInChat: { permissions: params.permissions, scope: 'session' },
        refuse: { permissions: {}, scope: 'turn' },
      },
      card: { question: 'Codex wants more access', subject: JSON.stringify(params.permissions, null, 2), detail: params.reason ?? '' },
    };
  }
  return null;
}

module.exports = { Bridge, State, PAIRING_LINK, VERSION };
