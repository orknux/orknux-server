#!/usr/bin/env node
/** `npx @orknux/codex [pairing link]`, run in the folder Codex should work in. */
'use strict';

const path = require('node:path');
const { Bridge, State, PAIRING_LINK, VERSION } = require('../lib/bridge');

const USAGE = `My GPT in Orknux, answered by the Codex on this computer.

  orknux-codex <pairing link>   connect this computer, and start
  orknux-codex                  start again

Run it in the folder Codex should work in.

  --write        Codex may change files in the folder; otherwise it reads, and asks for the rest
  --auto-review  Codex's own reviewer decides what to allow, instead of you
  --ask          you decide, in the chat (as at first)
  --read         back to reading only (as at first)
`;

async function main() {
  const args = process.argv.slice(2);
  if (args.includes('--help') || args.includes('-h')) { console.log(USAGE); return; }
  if (args.includes('--version')) { console.log(VERSION); return; }
  const known = { '--write': { may: 'write' }, '--read': { may: 'read' }, '--auto-review': { approves: 'auto' }, '--ask': { approves: 'ask' } };
  const link = args.find((one) => PAIRING_LINK.test(one));
  const strange = args.find((one) => one !== link && known[one] === undefined);
  if (strange !== undefined) throw new Error(`I do not know "${strange}".\n\n${USAGE}`);

  const state = new State();
  const bridge = new Bridge({ state, log: (line) => { if (process.env.ORKNUX_CODEX_DEBUG) console.error(line); } });
  if (link !== undefined) await bridge.pair(link);
  if (state.get('server') === '') throw new Error(`Give it a pairing link first: in Orknux, Preferences › Connected clients › Connect a client.\n\n${USAGE}`);
  state.set(Object.assign({ folder: path.resolve(process.cwd()) }, ...args.map((one) => known[one] ?? {})));

  const { signedIn, email } = await bridge.account();
  if (!signedIn) { await bridge.codex.stop(); throw new Error('Codex isn\'t signed in. Run: codex login'); }

  bridge.on('status', ({ connected, error }) => console.log(connected ? `Connected to ${state.get('server')} as ${state.get('user')}. Pick My GPT in a chat.` : error ?? 'Disconnected.'));
  bridge.start();
  console.log(`Codex${email ? ` (${email})` : ''} works in ${state.get('folder')}. ${state.get('may') === 'write' ? 'It may change files there.' : 'It reads, and asks before anything else.'} Ctrl+C to stop.`);

  const leave = () => { bridge.stop().finally(() => process.exit(0)); };
  process.on('SIGINT', leave);
  process.on('SIGTERM', leave);
  await bridge.polling;
  await bridge.stop();
  process.exitCode = 1;
}

main().catch((failed) => { console.error(failed.message); process.exit(1); });
