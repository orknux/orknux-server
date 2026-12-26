'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { MyGpt, library, present, searchPath } = require('../src/my-gpt');
const { orknux, eventually } = require('../../orknux-codex/test/stand-ins/orknux');

/** A stand-in Codex: a program that speaks enough of `codex app-server` to say who is signed in. */
const CODEX = `
const lines = require('node:readline').createInterface({ input: process.stdin });
let signedIn = false;
const say = (it) => process.stdout.write(JSON.stringify(it) + '\\n');
lines.on('line', (line) => {
  const { id, method } = JSON.parse(line);
  if (method === 'initialize') say({ id, result: {} });
  if (method === 'account/read') say({ id, result: { account: signedIn ? { type: 'chatgpt', email: 'a@example.com', planType: 'plus' } : null, requiresOpenaiAuth: true } });
  if (method === 'account/login/start') { say({ id, result: { type: 'chatgpt', loginId: '1', authUrl: process.env.SIGN_IN_AT } }); signedIn = true; say({ method: 'account/login/completed', params: { loginId: '1', success: true, error: null } }); }
  if (method === 'account/logout') { signedIn = false; say({ id, result: {} }); }
});`;

async function stage(t, { command, signInAt = 'https://auth.openai.com/oauth/authorize?x=1' } = {}) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'my-gpt-'));
  const server = await orknux();
  const program = path.join(dir, 'codex');
  fs.writeFileSync(program, `#!${process.execPath}\n${CODEX}`, { mode: 0o755 });
  const on = { server, dir, shown: server.url, folder: dir, asked: [], browsed: [] };
  on.make = () => new MyGpt({
    from: library(false), dir: path.join(dir, 'held'), command: command ?? program, env: { ...process.env, SIGN_IN_AT: signInAt },
    server: () => on.shown, askFolder: async (where) => { on.asked.push(where); return on.folder; }, browse: (url) => on.browsed.push(url),
  });
  on.mine = on.make();
  t.after(async () => { await on.mine.stop(); await server.close(); fs.rmSync(dir, { recursive: true, force: true }); });
  return on;
}

const real = { skip: process.platform === 'win32' ? 'the stand-in is a script with a #! line' : false, timeout: 20_000 };

test('the bridge comes from the checkout, and from the resources of a package', () => {
  assert.ok(present(library(false)));
  assert.equal(library(true, '/opt/Orknux/resources'), path.join('/opt/Orknux/resources', 'orknux-codex'));
  assert.equal(present('/nowhere'), false);
});

test('Codex is looked for where a terminal would find it', () => {
  const env = searchPath({ PATH: '/bin', APPDATA: '/roaming' }, '/home/alice');
  assert.ok(env.PATH.startsWith(`/bin${path.delimiter}`));
  assert.ok(env.PATH.split(path.delimiter).length > 1);
});

test('connecting asks for the folder, and what a page is told holds no credential', real, async (t) => {
  const on = await stage(t);
  assert.equal(on.mine.state.paired, false);
  const state = await on.mine.connect(`${on.server.url}/pair/K7P-4QX`);
  assert.deepEqual(on.asked, [on.server.url]);
  assert.equal(state.paired, true);
  assert.equal(state.folder, on.dir);
  assert.equal(state.installed, true);
  await eventually('connecting', () => on.mine.state.connected);
  const credential = on.mine.held.get('credential');
  assert.ok(credential);
  assert.doesNotMatch(JSON.stringify(on.mine.state), new RegExp(credential));
});

test('nothing is connected where the person cancels, or the link is another server\'s', real, async (t) => {
  const on = await stage(t);
  on.folder = null;
  assert.equal((await on.mine.connect(`${on.server.url}/pair/K7P-4QX`)).paired, false);
  await assert.rejects(on.mine.connect('http://elsewhere.example/pair/K7P-4QX'), /not a pairing link of this server/);
  assert.equal(on.asked.length, 1);
  assert.equal(on.mine.held.get('credential'), '');
});

test('the next start goes on by itself, but never to a server the app no longer shows', real, async (t) => {
  const on = await stage(t);
  await on.mine.connect(`${on.server.url}/pair/K7P-4QX`);
  await on.mine.stop();
  on.mine = on.make();
  on.mine.resume();
  await eventually('connecting again', () => on.mine.state.connected);
  await on.mine.stop();
  on.mine = on.make();
  on.shown = 'http://elsewhere.example';
  on.mine.resume();
  assert.equal(on.mine.state.paired, false);
  assert.equal(on.mine.bridge.running, false);
});

test('signing in opens OpenAI\'s page and no other', real, async (t) => {
  const on = await stage(t);
  assert.equal((await on.mine.look()).account.signedIn, false);
  await on.mine.signIn();
  assert.deepEqual(on.browsed, ['https://auth.openai.com/oauth/authorize?x=1']);
  await eventually('being signed in', () => on.mine.state.account?.signedIn);
  assert.equal(on.mine.state.account.plan, 'plus');
  assert.equal((await on.mine.signOut()).account.signedIn, false);

  const other = await stage(t, { signInAt: 'https://openai.com.example.net/' });
  await assert.rejects(other.mine.signIn(), /not OpenAI's/);
  assert.deepEqual(other.browsed, []);
});

test('the choices are kept, a wrong one refused, and the credential cannot be set', real, async (t) => {
  const on = await stage(t);
  const state = on.mine.set({ may: 'write', approves: 'auto', rules: [{ pattern: ' git status ', then: 'allow' }], credential: 'x', server: 'http://x' });
  assert.equal(state.may, 'write');
  assert.equal(state.approves, 'auto');
  assert.deepEqual(state.rules, [{ pattern: 'git status', then: 'allow' }]);
  assert.equal(on.mine.held.get('credential'), '');
  assert.throws(() => on.mine.set({ rules: [{ pattern: '(', then: 'allow' }] }), /not a regular expression/);
  assert.throws(() => on.mine.set({ may: 'everything' }), /Unknown choice/);
});

test('disconnecting forgets the server and keeps the person\'s rules, and it can be connected again', real, async (t) => {
  const on = await stage(t);
  await on.mine.connect(`${on.server.url}/pair/K7P-4QX`);
  on.mine.set({ rules: [{ pattern: 'ls', then: 'allow' }] });
  const state = await on.mine.disconnect();
  assert.equal(state.paired, false);
  assert.equal(on.mine.held.get('credential'), '');
  assert.equal(state.rules.length, 1);
  assert.equal((await on.mine.connect(`${on.server.url}/pair/K7P-4QX`)).account.signedIn, false);
  await eventually('connecting again', () => on.mine.state.connected);
});

test('a computer without Codex says so', real, async (t) => {
  const on = await stage(t, { command: 'no-such-codex' });
  const state = await on.mine.look();
  assert.equal(state.installed, false);
  assert.equal(state.error, null);
});
