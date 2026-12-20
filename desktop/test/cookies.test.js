// Keeping Orknux Client signed in across restarts, without Electron: `node --test`.
const test = require('node:test');
const assert = require('node:assert/strict');
const { PERSIST_SECONDS, persistSetCookie, persistResponseHeaders, keepSignedIn } = require('../src/cookies');

test('adds Max-Age to a session cookie from Spring Session', () => {
  assert.equal(
    persistSetCookie('SESSION=abc123; Path=/; HttpOnly; SameSite=Lax'),
    `SESSION=abc123; Path=/; HttpOnly; SameSite=Lax; Max-Age=${PERSIST_SECONDS}`,
  );
  assert.equal(
    persistSetCookie('ORKNUX_CUSTOM=xyz==; Path=/; Secure; HttpOnly; SameSite=None', 3600),
    'ORKNUX_CUSTOM=xyz==; Path=/; Secure; HttpOnly; SameSite=None; Max-Age=3600',
  );
});

test('does not leave a double semicolon when trailing punctuation is present', () => {
  assert.equal(
    persistSetCookie('SESSION=abc123; Path=/; ', 60),
    'SESSION=abc123; Path=/; Max-Age=60',
  );
});

test('leaves sign-out deletions and explicit lifetimes untouched', () => {
  const deletions = [
    'SESSION=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/; HttpOnly; SameSite=Lax',
    'SESSION=; Path=/; HttpOnly',
    'SESSION=""; Path=/',
    'SESSION=abc; Path=/; max-age=3600',
    'SESSION=abc; Path=/; Expires=Wed, 21 Oct 2027 07:28:00 GMT',
    'SESSION=abc; Path=/; expires=Thu, 01 Jan 1970 00:00:00 GMT',
    'malformed-no-equals',
    '=missing-name',
    '',
  ];
  for (const header of deletions) {
    assert.equal(persistSetCookie(header), header, header);
  }
});

test('matches cookie attributes rather than the cookie name or value', () => {
  assert.equal(
    persistSetCookie('my_max-age=expires=1; Path=/; HttpOnly', 120),
    'my_max-age=expires=1; Path=/; HttpOnly; Max-Age=120',
  );
});

test('rewrites only Set-Cookie headers for the connected origin and handles any casing', () => {
  const origin = 'http://192.168.0.5:8080';
  const headers = {
    'content-type': ['application/json'],
    'set-cookie': [
      'SESSION=tok; Path=/; HttpOnly; SameSite=Lax',
      'OLD=; Path=/; Max-Age=0',
    ],
  };

  const updated = persistResponseHeaders(`${origin}/api/session`, headers, origin, 900);
  assert.deepEqual(updated, {
    'content-type': ['application/json'],
    'set-cookie': [
      'SESSION=tok; Path=/; HttpOnly; SameSite=Lax; Max-Age=900',
      'OLD=; Path=/; Max-Age=0',
    ],
  });
  // Original header array is not mutated.
  assert.equal(headers['set-cookie'][0], 'SESSION=tok; Path=/; HttpOnly; SameSite=Lax');

  // HTTP/1.1 title-case header works too.
  const titleUpdated = persistResponseHeaders(`${origin}/`, { 'Set-Cookie': ['SESSION=tok; Path=/'] }, origin, 900);
  assert.deepEqual(titleUpdated, { 'Set-Cookie': ['SESSION=tok; Path=/; Max-Age=900'] });
});

test('ignores third-party origins, other ports, other schemes, and responses without session cookies', () => {
  const origin = 'https://orknux.example.com:8443';
  const headers = { 'Set-Cookie': ['SESSION=tok; Path=/; HttpOnly'] };

  assert.equal(persistResponseHeaders('https://accounts.google.com/o/oauth2/auth', headers, origin), null);
  assert.equal(persistResponseHeaders('https://orknux.example.com:9443/api/session', headers, origin), null);
  assert.equal(persistResponseHeaders('http://orknux.example.com:8443/api/session', headers, origin), null);
  assert.equal(persistResponseHeaders('not-a-url', headers, origin), null);
  assert.equal(persistResponseHeaders(`${origin}/api/session`, headers, 'not-a-url'), null);
  assert.equal(persistResponseHeaders(`${origin}/api/session`, { 'content-type': ['application/json'] }, origin), null);
  assert.equal(persistResponseHeaders(`${origin}/api/session`, { 'Set-Cookie': ['SESSION=; Max-Age=0; Path=/'] }, origin), null);
  assert.equal(persistResponseHeaders(`${origin}/api/session`, undefined, origin), null);
});

test('keepSignedIn installs an unfiltered onHeadersReceived listener that persists only matching cookies', () => {
  let registered = null;
  const fakeSession = {
    webRequest: {
      onHeadersReceived(...args) {
        registered = args;
      },
    },
  };

  keepSignedIn(fakeSession, 'http://192.168.0.5:8080/', { maxAgeSeconds: 300 });
  // No URL filter object so Chromium cannot drop or reject non-default ports.
  assert.equal(registered.length, 1);
  const [listener] = registered;

  let result;
  listener(
    {
      url: 'http://192.168.0.5:8080/api/session',
      responseHeaders: { 'Set-Cookie': ['SESSION=abc; Path=/; HttpOnly; SameSite=Lax'] },
    },
    (answer) => { result = answer; },
  );
  assert.deepEqual(result, {
    responseHeaders: { 'Set-Cookie': ['SESSION=abc; Path=/; HttpOnly; SameSite=Lax; Max-Age=300'] },
  });

  // Unrelated origin: empty answer leaves headers untouched.
  listener(
    {
      url: 'https://login.microsoftonline.com/common/oauth2',
      responseHeaders: { 'Set-Cookie': ['esctx=abc; Path=/; HttpOnly'] },
    },
    (answer) => { result = answer; },
  );
  assert.deepEqual(result, {});

  // Sign-out: empty answer leaves deletion untouched.
  listener(
    {
      url: 'http://192.168.0.5:8080/api/session',
      responseHeaders: { 'Set-Cookie': ['SESSION=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/'] },
    },
    (answer) => { result = answer; },
  );
  assert.deepEqual(result, {});
});
