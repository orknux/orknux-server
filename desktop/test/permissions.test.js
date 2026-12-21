'use strict';

const test = require('node:test');
const assert = require('node:assert');
const { plainOrigin, needsRestart, permitted } = require('../src/permissions');

const SERVER = 'http://192.168.0.190:8070';

test('only the plain-http server connected to is named as secure', () => {
  assert.strictEqual(plainOrigin(`${SERVER}/chat?x=1`), SERVER);
  assert.strictEqual(plainOrigin('https://orknux.example.com'), null);
  assert.strictEqual(plainOrigin(null), null);
  assert.strictEqual(plainOrigin('not an address'), null);
});

test('the first connection to a plain-http server starts the app again, once', () => {
  assert.strictEqual(needsRestart(SERVER, null, false), true);
  assert.strictEqual(needsRestart(SERVER, SERVER, false), false);
  assert.strictEqual(needsRestart('http://192.168.0.191:8070', SERVER, false), true);
  assert.strictEqual(needsRestart('https://orknux.example.com', null, false), false);
  // A server that sends the app on to another address must not have it start again for ever.
  assert.strictEqual(needsRestart('http://192.168.0.191:8070', SERVER, true), false);
});

test('the server\'s own page may record sound, and nothing else may', () => {
  assert.strictEqual(permitted('media', SERVER, SERVER, ['audio']), true);
  assert.strictEqual(permitted('media', SERVER, SERVER, ['audio', 'video']), false);
  assert.strictEqual(permitted('media', 'https://elsewhere.example.com', SERVER, ['audio']), false);
  assert.strictEqual(permitted('geolocation', SERVER, SERVER), false);
  assert.strictEqual(permitted('notifications', SERVER, SERVER), true);
  assert.strictEqual(permitted('media', '', SERVER, ['audio']), false);
});
