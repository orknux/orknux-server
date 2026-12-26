/** A stand-in for the Orknux server's half: the doors the bridge uses, and what came through them. */
'use strict';
const http = require('node:http');

async function orknux({ messages = [], files = {} } = {}) {
  const queue = [];
  const seen = { replies: [], approvals: [], settled: [], activity: [], byes: 0, unsigned: 0 };
  let hungry = null;
  let refused = false;
  const feed = () => { if (hungry !== null && queue.length > 0) { const answer = hungry; hungry = null; json(answer, 200, queue.shift()); } };
  const json = (answer, status, body) => { answer.writeHead(status, { 'Content-Type': 'application/json' }); answer.end(body === undefined ? '' : JSON.stringify(body)); };
  const server = http.createServer(async (asked, answer) => {
    let body = '';
    for await (const part of asked) body += part;
    const said = body === '' ? {} : JSON.parse(body);
    const where = asked.url.split('?')[0];
    if (where === '/api/clients/pair') { json(answer, said.code === 'K7P-4QX' ? 200 : 400, said.code === 'K7P-4QX' ? { credential: 'orkxc_x', user: 'alice' } : { error: 'That code is not valid.' }); return; }
    if (refused || asked.headers.authorization !== 'Bearer orkxc_x') { seen.unsigned += 1; json(answer, 401); return; }
    if (where === '/api/codex/hello') { json(answer, 200, { user: 'alice' }); return; }
    if (where === '/api/codex/next') { hungry = answer; answer.on('close', () => { if (hungry === answer) hungry = null; }); feed(); return; }
    if (where === '/api/codex/replies') { seen.replies.push(said); json(answer, 204); return; }
    if (where === '/api/codex/activity') { seen.activity.push(said); json(answer, 204); return; }
    if (where === '/api/codex/bye') { seen.byes += 1; json(answer, 204); return; }
    if (where === '/api/codex/approvals') { seen.approvals.push(said); json(answer, 201, { approval_id: String(seen.approvals.length) }); return; }
    if (/^\/api\/codex\/approvals\/\d+\/settled$/.test(where)) { seen.settled.push({ id: where.split('/')[4], ...said }); json(answer, 204); return; }
    if (/^\/api\/codex\/chats\/\d+\/messages$/.test(where)) { json(answer, 200, { messages, more: false, total: messages.length }); return; }
    if (files[where] !== undefined) { answer.writeHead(200); answer.end(files[where]); return; }
    json(answer, 404);
  });
  await new Promise((done) => server.listen(0, '127.0.0.1', done));
  return {
    url: `http://127.0.0.1:${server.address().port}`,
    seen,
    send(action, body) { queue.push({ id: String(Date.now()), action, arguments: body }); feed(); },
    message(chat, text, more = {}) { this.send('message', { chat_id: chat, text, ...more }); },
    refuse() { refused = true; if (hungry !== null) { const answer = hungry; hungry = null; json(answer, 401); } },
    close() { server.closeAllConnections(); return new Promise((done) => server.close(done)); },
  };
}

async function eventually(what, check, ms = 20_000) {
  const until = Date.now() + ms;
  for (;;) {
    const found = await check();
    if (found) return found;
    if (Date.now() > until) throw new Error(`${what} never happened`);
    await new Promise((done) => setTimeout(done, 20));
  }
}

module.exports = { orknux, eventually };
