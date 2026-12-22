/**
 * What the Issues chapter's group has the model say (#97): the handover task and the page's own chat, which the
 * drawing script answered with "There is nothing here I can draw".
 */

const HANDOVER = [
  '**Handover for tonight**',
  '',
  '- **Still waiting:** two customers, both on the export outage. They have been told the fix ships at 15:30 tomorrow.',
  '- **Mail relay:** restarted at 18:40 and delivering since. Look at its queue once before midnight.',
  '- **Slack:** reauthorised this afternoon; nothing to do.',
].join('\n');

export function answer(asked, { textOf }) {
  const tools = (asked.tools ?? []).map((tool) => tool.function?.name ?? tool.name).filter(Boolean);
  const messages = asked.messages ?? [];
  const people = messages.filter((one) => one.role === 'user').map((one) => textOf(one.content ?? ''));

  if (people.some((said) => /write the handover note for tonight/i.test(said))) {
    if (!tools.includes('task_done')) return { text: HANDOVER };
    // What time it is, first: a note says when it was written, and the log has a call to show.
    const looked = messages.some((one) => (one.tool_calls ?? []).some((call) => call.function?.name === 'current_time'));
    if (tools.includes('current_time') && !looked) return { call: { name: 'current_time', arguments: {} } };
    return { call: { name: 'task_done', arguments: { summary: HANDOVER } } };
  }

  if (/which of these runs took the longest/i.test(people.at(-1) ?? '')) {
    return { text: 'The three runs of **Overnight triage** took the longest, 3 seconds each. They are also the ones that failed: the model they ask could not be reached.' };
  }
  return null;
}
