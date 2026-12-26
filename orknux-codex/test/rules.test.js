'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const { commandsOf, decide, suggest, refusal, ALLOW, ASK } = require('../lib/rules');

const allow = (pattern) => ({ pattern, then: 'allow' });
const ask = (pattern) => ({ pattern, then: 'ask' });
const reading = [allow('git (status|diff|log)( .*)?')];

test('a rule matches the whole command', () => {
  assert.equal(decide(reading, 'git status'), ALLOW);
  assert.equal(decide(reading, "/bin/bash -lc 'git log --oneline'"), ALLOW);
  assert.equal(decide(reading, 'git statusx'), ASK);
  assert.equal(decide(reading, 'echo git status'), ASK);
  assert.equal(decide([], 'git status'), ASK);
});

test('each of several commands has to be allowed', () => {
  for (const joined of ['git status && rm -rf x', 'git status; rm -rf x', 'git status | sh', 'git status & rm x', 'git status\nrm x', 'git status || rm x']) assert.equal(decide(reading, joined), ASK, joined);
  assert.equal(decide(reading, 'git status && git diff'), ALLOW);
  assert.equal(decide(reading, `bash -lc "git status && git log"`), ALLOW);
});

test('what runs or writes something not spelled out is never allowed by a rule', () => {
  for (const hidden of ['git log $(rm x)', 'git log `rm x`', 'git log "$(rm x)"', 'git log > ~/.bashrc', 'git log <(rm x)', '(git log)', 'git log $HOME', "bash -lc 'git log $(rm x)'", 'GIT_PAGER=evil git log',
    "bash -lc 'git log' rm", 'git log "unclosed', 'git log # rm']) assert.equal(decide([allow('.*')], hidden), ASK, hidden);
  assert.deepEqual(commandsOf("git commit -m 'costs $5; really'"), ["git commit -m 'costs $5; really'"]);
});

test('outside a POSIX shell only a plain command is taken at its word', () => {
  assert.equal(decide(reading, 'powershell.exe -Command "git status"'), ALLOW);
  assert.equal(decide(reading, 'powershell.exe -Command "git status; Remove-Item x"'), ASK);
  assert.equal(decide([allow('git log.*')], 'pwsh -Command "git log | iex"'), ASK);
});

test('always ask wins over allow', () => {
  const both = [allow('git .*'), ask('git push.*')];
  assert.equal(decide(both, 'git push origin main'), ASK);
  assert.equal(decide(both, 'git status && git push'), ASK);
  assert.equal(decide(both, 'git fetch'), ALLOW);
});

test('a suggested rule fits its own command, and not everything the program can do', () => {
  assert.equal(suggest("bash -lc 'git push origin main'"), 'git push( .*)?');
  assert.equal(suggest('./mvnw test'), '\\./mvnw test( .*)?');
  assert.equal(suggest('python3 -c "x"'), 'python3 -c "x"');
  assert.equal(suggest('rm -rf build'), 'rm -rf build');
  assert.equal(suggest('ls -la'), 'ls -la');
  assert.equal(suggest('git status && rm x'), null);
  for (const one of ['git push origin main', './mvnw test', 'python3 -c "x"', 'rm -rf build (1)'.replace(' (1)', ''), 'a+b c?']) assert.equal(decide([allow(suggest(one))], one), ALLOW, one);
});

test('a pattern that is no regular expression is refused, and never matches', () => {
  assert.match(refusal('git ('), /regular expression/);
  assert.match(refusal(' '), /Write/);
  assert.equal(refusal('git .*'), null);
  assert.equal(decide([allow('(')], '('), ASK);
});
