/** A stand-in for the model behind a real Codex: the Responses API over SSE, answering what `script` says to each request. */
'use strict';
const http = require('node:http');

async function model(script) {
  const asked = [];
  const server = http.createServer(async (request, answer) => {
    let body = '';
    for await (const part of request) body += part;
    if (!request.url.endsWith('/responses')) { answer.writeHead(404); answer.end(); return; }
    const said = JSON.parse(body);
    asked.push(said);
    const item = await script(said, asked.length);
    if (answer.destroyed) return;
    answer.writeHead(200, { 'Content-Type': 'text/event-stream' });
    const event = (type, more) => answer.write(`event: ${type}\ndata: ${JSON.stringify({ type, ...more })}\n\n`);
    const id = `resp_${asked.length}`;
    event('response.created', { response: { id } });
    event('response.output_item.done', { output_index: 0, item });
    event('response.completed', { response: { id, usage: { input_tokens: 1, input_tokens_details: null, output_tokens: 1, output_tokens_details: null, total_tokens: 2 } } });
    answer.end();
  });
  await new Promise((done) => server.listen(0, '127.0.0.1', done));
  return { url: `http://127.0.0.1:${server.address().port}/v1`, asked, close: () => { server.closeAllConnections(); return new Promise((done) => server.close(done)); } };
}

const text = (said) => ({ type: 'message', role: 'assistant', id: `msg_${Math.random()}`, content: [{ type: 'output_text', text: said, annotations: [] }] });

module.exports = { model, text };
