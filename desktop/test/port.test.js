/*
 * The window is the interface at http://127.0.0.1:<port>, and what a page
 * remembers - a list's page size, a pane's width - is kept per address. So the
 * port a start chose is the one the next start takes, while it is free.
 */
const test = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const net = require('node:net');
const os = require('node:os');
const path = require('node:path');
const { choosePort } = require('../src/server');

function dataDir() {
  return fs.mkdtempSync(path.join(os.tmpdir(), 'orknux-port-'));
}

/** Holds a port until let go, as another program on the machine would. */
function hold(port = 0) {
  return new Promise((resolve, reject) => {
    const held = net.createServer();
    held.once('error', reject);
    held.listen(port, '0.0.0.0', () => resolve(held));
  });
}

test('the port of the last start is taken again while it is free', async () => {
  const data = dataDir();
  // A port nothing will reach for: asked of the system, then let go.
  const spare = await hold();
  const port = spare.address().port;
  await new Promise((resolve) => spare.close(resolve));
  fs.writeFileSync(path.join(data, 'port.json'), JSON.stringify({ port }));

  assert.equal(await choosePort('0.0.0.0', data), port);
  assert.equal(await choosePort('0.0.0.0', data), port);
});

test('a port drawn because 8080 is taken is remembered, and drawn again only once it is taken too', async () => {
  const data = dataDir();
  const eighty = await hold(8080).catch(() => null);
  try {
    const first = await choosePort('0.0.0.0', data);
    if (eighty !== null) assert.notEqual(first, 8080);
    assert.deepEqual(JSON.parse(fs.readFileSync(path.join(data, 'port.json'), 'utf8')), { port: first });
    assert.equal(await choosePort('0.0.0.0', data), first);

    const taken = await hold(first);
    const second = await choosePort('0.0.0.0', data);
    assert.notEqual(second, first);
    assert.deepEqual(JSON.parse(fs.readFileSync(path.join(data, 'port.json'), 'utf8')), { port: second });
    await new Promise((resolve) => taken.close(resolve));
  } finally {
    if (eighty !== null) await new Promise((resolve) => eighty.close(resolve));
  }
});

test('without a data directory it chooses as it always did', async () => {
  const port = await choosePort('0.0.0.0');
  assert.ok(port > 0);
});
