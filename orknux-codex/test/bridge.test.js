/**
 * The bridge between a stand-in Orknux and the real Codex, whose model is a script on this machine: nobody's
 * account is used. Skipped where Codex is not installed (ORKNUX_CODEX_COMMAND names another).
 */
'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { spawnSync } = require('node:child_process');
const { Bridge, State } = require('../lib/bridge');
const { Codex } = require('../lib/codex');
const { orknux, eventually } = require('./stand-ins/orknux');
const { model, text } = require('./stand-ins/model');

const command = process.env.ORKNUX_CODEX_COMMAND ?? 'codex';
const installed = spawnSync(command, ['--version'], { shell: process.platform === 'win32' }).status === 0;
if (process.env.ORKNUX_CODEX_REQUIRED === 'true') assert.ok(installed, 'Codex is required here and is not installed');
const real = { skip: installed ? false : 'Codex is not installed', timeout: 90_000 };

const run = (cmd) => ({ type: 'function_call', id: `fc_${Math.random()}`, call_id: `call_${Math.random()}`, name: 'exec_command', arguments: JSON.stringify({ cmd, sandbox_permissions: 'require_escalated', justification: 'I need it' }) });
const lastWords = (asked) => JSON.stringify(asked.input.at(-1));
const outputOf = (asked) => asked.input.filter((one) => one.type === 'function_call_output').at(-1);

/** Everything a test needs, put away when it ends: a paired bridge on a real Codex whose model answers `script`. */
async function stage(t, script, { may, approves, rules, server: serving } = {}) {
  // Not the system's temporary directory: Codex refuses a home there.
  const base = fs.mkdtempSync(path.join(process.env.ORKNUX_CODEX_TEST_DIR ?? path.join(__dirname, '..'), '.test-'));
  const server = await orknux(serving);
  const brain = await model(script);
  const home = path.join(base, 'home');
  const folder = path.join(base, 'work');
  fs.mkdirSync(home); fs.mkdirSync(folder);
  fs.writeFileSync(path.join(home, 'config.toml'), `model = "gpt-5"\nmodel_provider = "stub"\n[model_providers.stub]\nname = "stub"\nbase_url = "${brain.url}"\nwire_api = "responses"\nrequires_openai_auth = false\n`);
  const lines = [];
  const make = () => new Bridge({
    state: new State(path.join(base, 'state')),
    codex: new Codex({ command, version: 'test', env: { ...process.env, CODEX_HOME: home }, log: (line) => lines.push(line) }),
    log: (line) => lines.push(line),
    retryMs: 50,
  });
  const held = { server, brain, folder, base, lines, bridge: make() };
  held.again = async () => { await held.bridge.stop(); held.bridge = make(); held.bridge.start(); };
  await held.bridge.pair(`${server.url}/pair/K7P-4QX`);
  held.bridge.state.set({ folder, ...(may && { may }), ...(approves && { approves }), ...(rules && { rules }) });
  held.bridge.start();
  t.after(async () => {
    await held.bridge.stop();
    await server.close();
    await brain.close();
    fs.rmSync(base, { recursive: true, force: true, maxRetries: 20, retryDelay: 200 });
  });
  return held;
}

test('a message is answered by Codex, in one thread per chat, kept across a restart', real, async (t) => {
  const on = await stage(t, (asked, count) => text(`answer ${count}`));
  on.server.message('1', 'first');
  await eventually('the first reply', () => on.server.seen.replies.length === 1);
  assert.deepEqual(on.server.seen.replies[0], { chat_id: '1', text: 'answer 1' });

  on.server.message('2', 'elsewhere');
  await eventually('the second reply', () => on.server.seen.replies.length === 2);
  assert.doesNotMatch(JSON.stringify(on.brain.asked[1].input), /"first"/);

  await on.again();
  on.server.message('1', 'second');
  await eventually('the third reply', () => on.server.seen.replies.length === 3);
  const heard = JSON.stringify(on.brain.asked[2].input);
  assert.match(heard, /"first"/);
  assert.match(heard, /answer 1/);
  assert.ok(on.server.seen.byes >= 1);
});

test('a chat Codex joins late is handed what was said before', real, async (t) => {
  const messages = [{ role: 'user', text: 'the plan is blue' }, { role: 'assistant', text: 'noted' }, { role: 'user', text: 'go on' }];
  const on = await stage(t, () => text('ok'), { server: { messages } });
  on.server.message('1', 'go on', { earlier: '2' });
  await eventually('the reply', () => on.server.seen.replies.length === 1);
  const heard = JSON.stringify(on.brain.asked[0].input);
  assert.match(heard, /Person: the plan is blue/);
  assert.doesNotMatch(heard, /Person: go on/);
});

test('a command waits for the person, and runs once allowed', real, async (t) => {
  const on = await stage(t, (asked, count) => (count === 1 ? run('touch made-it') : text('done')));
  on.server.message('1', 'make a file');
  await eventually('the card', () => on.server.seen.approvals.length === 1);
  const card = on.server.seen.approvals[0];
  assert.equal(card.chat_id, '1');
  assert.equal(card.subject, 'touch made-it');
  assert.match(card.detail, /I need it/);
  assert.equal(fs.existsSync(path.join(on.folder, 'made-it')), false);
  assert.equal(on.server.seen.replies.length, 0);

  on.server.send('approval', { approval_id: '1', decision: 'allow' });
  await eventually('the reply', () => on.server.seen.replies.length === 1);
  assert.equal(fs.existsSync(path.join(on.folder, 'made-it')), true);
  assert.ok(on.server.seen.activity.some((one) => one.phase === 'start' && one.tool === 'Command'));
  assert.ok(on.server.seen.activity.some((one) => one.phase === 'end' && one.tool === 'Command'));
});

test('a refused command does not run, and Codex is told', real, async (t) => {
  const on = await stage(t, (asked, count) => (count === 1 ? run('touch made-it') : text('fine')));
  on.server.message('1', 'make a file');
  await eventually('the card', () => on.server.seen.approvals.length === 1);
  on.server.send('approval', { approval_id: '1', decision: 'refuse' });
  await eventually('the reply', () => on.server.seen.replies.length === 1);
  assert.equal(fs.existsSync(path.join(on.folder, 'made-it')), false);
  assert.match(JSON.stringify(outputOf(on.brain.asked[1])), /reject|declin|denied/i);
});

test('a rule allows without asking, always allow keeps one, and a joined command is still asked about', real, async (t) => {
  const steps = [run('touch one'), run('touch two && rm one'), run('cp one three'), run('cp one four'), text('done')];
  const on = await stage(t, (asked, count) => steps[count - 1], { rules: [{ pattern: 'touch .*', then: 'allow' }] });
  on.server.message('1', 'go');
  await eventually('the first card', () => on.server.seen.approvals.length === 1);
  assert.match(on.server.seen.approvals[0].subject, /touch two && rm one/);
  assert.equal(on.server.seen.approvals[0].rule, undefined);
  assert.equal(fs.existsSync(path.join(on.folder, 'one')), true);
  on.server.send('approval', { approval_id: '1', decision: 'refuse' });

  await eventually('the second card', () => on.server.seen.approvals.length === 2);
  assert.ok(on.server.seen.approvals[1].rule);
  on.server.send('approval', { approval_id: '2', decision: 'allow-always', rule: 'cp one .*' });
  await eventually('the reply', () => on.server.seen.replies.length === 1);
  assert.equal(on.server.seen.approvals.length, 2);
  assert.equal(fs.existsSync(path.join(on.folder, 'four')), true);
  assert.deepEqual(new State(path.join(on.base, 'state')).get('rules').at(-1), { pattern: 'cp one .*', then: 'allow' });
});

test('Stop interrupts Codex, closes the card, and nothing more is said', real, async (t) => {
  const on = await stage(t, (asked, count) => (count === 1 ? run('touch made-it') : text(`said ${count}`)));
  on.server.message('1', 'make a file');
  await eventually('the card', () => on.server.seen.approvals.length === 1);
  on.server.send('stop', { chat_id: '1' });
  await eventually('the card closing', () => on.server.seen.settled.length === 1);
  assert.deepEqual(on.server.seen.settled[0], { id: '1', outcome: 'Stopped' });
  await eventually('the turn ending', () => on.bridge.turns.size === 0);
  assert.equal(fs.existsSync(path.join(on.folder, 'made-it')), false);
  assert.equal(on.server.seen.replies.length, 0);

  on.server.message('1', 'again');
  await eventually('the next reply', () => on.server.seen.replies.length === 1);
});

test('a message written while Codex works joins the turn it is on', real, async (t) => {
  let release;
  const gate = new Promise((done) => { release = done; });
  const on = await stage(t, async (asked, count) => { if (count === 1) { await gate; return run('touch one'); } return text('both heard'); }, { rules: [{ pattern: 'touch .*', then: 'allow' }] });
  on.server.message('1', 'start');
  await eventually('the turn', () => on.brain.asked.length === 1);
  on.server.message('1', 'and also this');
  await new Promise((done) => setTimeout(done, 500));
  release();
  await eventually('the reply', () => on.server.seen.replies.length === 1);
  assert.match(JSON.stringify(on.brain.asked[1].input), /and also this/);
  assert.equal(on.server.seen.replies.length, 1);
});

test('a file comes with its message, under a name that stays in its folder', real, async (t) => {
  const on = await stage(t, () => text('read'), { server: { files: { '/api/codex/files/t1': 'contents' } } });
  on.server.message('1', 'look', { files: [{ name: '../../evil.txt', contentType: 'text/plain', size: 8, url: '/api/codex/files/t1' }] });
  await eventually('the reply', () => on.server.seen.replies.length === 1);
  const said = lastWords(on.brain.asked[0]);
  const where = /Attached: (\S+evil\.txt)/.exec(said)[1];
  assert.ok(path.resolve(where).startsWith(path.join(on.base, 'state', 'files')));
  assert.equal(fs.readFileSync(where, 'utf8'), 'contents');

  const old = path.join(on.base, 'state', 'files', '1', String(Date.now() - 8 * 24 * 60 * 60 * 1000));
  fs.mkdirSync(old);
  await on.again();
  assert.equal(fs.existsSync(old), false);
  assert.equal(fs.existsSync(where), true);
});

test('Codex stopping in the middle is said, and the next message starts it again', real, async (t) => {
  const on = await stage(t, async (asked, count) => (count === 1 ? new Promise(() => undefined) : text('back')));
  on.server.message('1', 'hello');
  await eventually('the turn', () => on.brain.asked.length === 1 && on.bridge.turns.size === 1);
  on.bridge.codex.child.kill('SIGKILL');
  await eventually('word of it', () => on.server.seen.replies.length === 1);
  assert.match(on.server.seen.replies[0].text, /Codex stopped before it finished/);
  on.server.message('1', 'again');
  await eventually('the reply', () => on.server.seen.replies.at(-1).text === 'back');
});

test('a computer Orknux no longer knows stops asking, and says so', real, async (t) => {
  const on = await stage(t, () => text('x'));
  await eventually('connecting', () => on.bridge.status.connected);
  on.server.refuse();
  await eventually('stopping', () => !on.bridge.running);
  assert.match(on.bridge.status.error, /no longer knows this computer/);
});

test('without Codex on the computer, the chat is told how to install it', { timeout: 20_000 }, async (t) => {
  const base = fs.mkdtempSync(path.join(os.tmpdir(), 'orknux-codex-'));
  const server = await orknux();
  const bridge = new Bridge({ state: new State(path.join(base, 'state')), codex: new Codex({ command: 'no-such-codex', version: 'test' }), retryMs: 50 });
  t.after(async () => { await bridge.stop(); await server.close(); fs.rmSync(base, { recursive: true, force: true }); });
  await assert.rejects(bridge.pair(`${server.url}/pair/ABC-DEF`), /not valid/);
  await assert.rejects(bridge.pair('hello'), /not a pairing link/);
  await bridge.pair(`${server.url}/pair/K7P-4QX`);
  assert.throws(() => bridge.start(), /Choose the folder/);
  bridge.state.set({ folder: base });
  bridge.start();
  server.message('1', 'hi');
  await eventually('the reply', () => server.seen.replies.length === 1);
  assert.match(server.seen.replies[0].text, /Codex is not installed on this computer/);
  if (process.platform !== 'win32') assert.equal(fs.statSync(bridge.state.file).mode & 0o777, 0o600);
});
