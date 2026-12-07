/**
 * The news the Feeds chapter is photographed reading (group G).
 *
 * Feeds read the web, and a documentation run must not: so this is a small news
 * site at `/news/` on the stand-in, three RSS feeds and their articles, which the
 * seed adds as sources and the server reads down its real path - fetched,
 * parsed, kept - as it would any publisher's. Each entry is published a fixed
 * time before the feed is asked for, so the list's ages read as a morning's
 * news (31min, 2h, 3d) whenever the pictures are taken. `extra.xml` is a fourth
 * feed nobody has added, for the Add a source dialog to preview.
 *
 * And what the model says about them: an article's summary and the list's
 * digest, told apart by the instruction `FeedSummaries` writes.
 */

/** Each feed: its title, what it says it is, and its entries, newest first, each `minutes` old. */
const FEEDS = {
  engineering: {
    title: 'Northwind Engineering',
    about: 'How the Northwind support platform is built and run.',
    items: [
      {
        slug: 'first-replies-on-chat',
        minutes: 31,
        author: 'Priya Natarajan',
        title: 'How we cut first-reply times on chat by a third',
        line: 'Routing by language and plan, not by who is free, took the median first reply on chat from 1m48s to 1m09s.',
        body: [
          'For most of last year a chat went to whichever agent had been idle longest. It is a fair rule and a slow one: a Pro plan customer writing in German waited while the queue found somebody who could answer in German, and the clock ran the whole time.',
          'Since September a chat is routed by its language and its plan first, and only then by who has been idle. The change took two weeks to build and a month to tune, mostly by moving the threshold at which a chat stops waiting for the best match and takes the first free agent.',
          'The median first reply on chat went from 1m48s to 1m09s, and the share of chats answered inside the two-minute target from 88% to 96%. Weekends moved least, because weekends have the fewest agents to choose between - which is the next thing we are working on.',
          'The routing rules are in the support handbook, with the thresholds and the reasoning behind each.',
        ],
      },
      {
        slug: 'august-email-backlog',
        minutes: 60 * 26,
        author: 'Tomasz Wiśniewski',
        title: 'What we learned from the August email backlog',
        line: 'A price-page change doubled email volume for nine days. Here is what held, and what did not.',
        body: [
          'On 4 August the price page changed, and by the next morning email volume had doubled. It stayed there for nine days, and first replies on email met their four-hour target on 71% of tickets that month.',
          'What held: the macros for billing questions, which answered a third of the backlog with one edit each. What did not: the rota, which had no way to move chat agents to email for a day without a manager rewriting it by hand.',
        ],
      },
      {
        slug: 'retiring-the-billing-webhook',
        minutes: 60 * 24 * 4,
        author: 'Priya Natarajan',
        title: 'Retiring the legacy billing webhook',
        line: 'The v1 webhook stops on 31 January. Every integration still calling it has been told, and most have moved.',
        body: [
          'The v1 billing webhook has been deprecated for a year and stops on 31 January. Forty-one integrations still called it in November; nine do now.',
          'Each of the nine has an owner and a date. The v2 webhook sends the same events with a signature, which is the reason for the move.',
        ],
      },
    ],
  },
  status: {
    title: 'Northwind Status',
    about: 'Incidents and maintenance on the Northwind platform.',
    items: [
      {
        slug: 'delayed-email-notifications',
        minutes: 95,
        title: 'Resolved: delayed email notifications',
        line: 'Ticket notifications were delayed by up to 40 minutes between 06:10 and 07:25 UTC. All have been delivered.',
        body: [
          'Between 06:10 and 07:25 UTC, notifications of new replies were delayed by up to 40 minutes. A mail relay was refusing connections after a certificate renewal; it was restarted, and the queued notifications were delivered by 07:40.',
          'No notification was lost. A check on the relay\'s certificate now runs before a renewal is applied.',
        ],
      },
      {
        slug: 'billing-export-maintenance',
        minutes: 60 * 9,
        title: 'Scheduled maintenance: billing export, Sunday 02:00 UTC',
        line: 'The nightly billing export will run two hours late on Sunday while its database is upgraded.',
        body: [
          'On Sunday the billing export\'s database is upgraded between 02:00 and 03:30 UTC. The nightly export runs after the upgrade, at about 04:00, instead of at 02:00.',
          'Nothing else is affected, and nobody needs to do anything.',
        ],
      },
      {
        slug: 'sso-login-failures',
        minutes: 60 * 24 * 2 + 40,
        title: 'Resolved: login failures for SSO customers',
        line: 'Some customers signing in through their own identity provider were refused for 25 minutes.',
        body: [
          'For 25 minutes, customers signing in through their own identity provider were refused with "invalid assertion". A clock on one sign-in server had drifted by four minutes; it was corrected and the server now refuses to start out of step.',
        ],
      },
    ],
  },
  weekly: {
    title: 'Support Operations Weekly',
    about: 'A weekly letter for people who run support teams.',
    items: [
      {
        slug: 'weekend-cover',
        minutes: 60 * 3 + 15,
        author: 'Hannah Okafor',
        title: 'Why weekend cover fails quietly',
        line: 'Weekend targets are missed less often than weekday ones are measured - which is why nobody notices.',
        body: [
          'Most teams report first-reply times as a monthly figure, and a month is twenty-two weekdays and eight weekend days. A weekend that misses its target by half moves the month by a few points, and the month still looks fine.',
          'Report weekends on their own line. The teams that do find the same thing: the weekend rota was written for the volume of two years ago.',
        ],
      },
      {
        slug: 'five-metrics',
        minutes: 60 * 30,
        author: 'Hannah Okafor',
        title: 'Five metrics support leads actually read',
        line: 'First reply, resolution time, reopen rate, backlog age and one nobody tracks: how often a customer had to repeat themselves.',
        body: [
          'Dashboards carry thirty numbers and people read five: first-reply time, time to resolution, how often a ticket is reopened, how old the backlog is, and - the one nobody measures - how often a customer had to say the same thing twice.',
        ],
      },
      {
        slug: 'ai-drafts-in-the-queue',
        minutes: 60 * 24 * 5,
        author: 'Marco Bellini',
        title: 'AI drafts in the queue: what changes for agents',
        line: 'A drafted reply saves the typing, not the reading. Three teams on what changed after six months.',
        body: [
          'Three support teams that have drafted replies with a model for six months say the same thing: the time saved is the typing, and the reading takes as long as it did. What changed most was the work nobody planned for - checking the draft against the customer\'s history.',
        ],
      },
    ],
  },
  extra: {
    title: 'Customer Experience Digest',
    about: 'What customers say, and what teams did about it.',
    items: [
      {
        slug: 'the-second-reply',
        minutes: 50,
        title: 'The second reply matters more than the first',
        line: 'Customers forgive a slow first reply. They do not forgive a second one that asks what the first already knew.',
        body: ['Customers forgive a slow first reply far more readily than a second reply that asks them something they already said.'],
      },
      {
        slug: 'self-service-that-works',
        minutes: 60 * 20,
        title: 'Self-service that works, and why most does not',
        line: 'A help centre is read when it answers the question asked, not the question the product team wishes was asked.',
        body: ['A help centre is read when it answers the question customers ask.'],
      },
      {
        slug: 'quiet-churn',
        minutes: 60 * 24 * 3,
        title: 'Quiet churn starts in the support queue',
        line: 'The customers who leave without complaining wrote to support first.',
        body: ['Most customers who leave without complaining wrote to support at least once in their last three months.'],
      },
    ],
  },
};

/** What the model writes about an article, by its title, at the length asked (Brief where nothing better fits). */
const SUMMARIES = {
  'How we cut first-reply times on chat by a third': [
    '- **Chats are now routed by language and plan first**, and only then by who has been idle longest.',
    '- The **median first reply on chat fell from 1m48s to 1m09s**, and chats answered inside the two-minute target rose from 88% to 96%.',
    '- **Weekends improved least**, because there are fewest agents to choose between - that is the next piece of work.',
  ].join('\n'),
};

const DIGEST = [
  'Mostly about **first-reply times**, and where they slip:',
  '',
  '- **Chat got faster**: routing by language and plan cut the median first reply to 1m09s (Northwind Engineering).',
  '- **Weekends are the weak spot** - in Northwind\'s own numbers and in Support Operations Weekly\'s piece on why weekend misses go unnoticed.',
  '- **Two incidents resolved** on Northwind Status - delayed email notifications this morning and SSO sign-in failures on Tuesday - and the billing export runs late on Sunday for maintenance.',
].join('\n');

const escape = (text) => String(text).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');

function feed(origin, key) {
  const { title, about, items } = FEEDS[key];
  const now = Date.now();
  const entries = items.map((item) => {
    const link = `${origin}/news/${key}/${item.slug}`;
    const content = item.body.map((paragraph) => `<p>${escape(paragraph)}</p>`).join('');
    return [
      '<item>',
      `<title>${escape(item.title)}</title>`,
      `<link>${link}</link>`,
      `<guid isPermaLink="true">${link}</guid>`,
      `<pubDate>${new Date(now - item.minutes * 60_000).toUTCString()}</pubDate>`,
      item.author ? `<dc:creator>${escape(item.author)}</dc:creator>` : '',
      `<description>${escape(item.line)}</description>`,
      `<content:encoded><![CDATA[${content}]]></content:encoded>`,
      '</item>',
    ].join('');
  });
  return [
    '<?xml version="1.0" encoding="UTF-8"?>',
    '<rss version="2.0" xmlns:content="http://purl.org/rss/1.0/modules/content/" xmlns:dc="http://purl.org/dc/elements/1.1/">',
    `<channel><title>${escape(title)}</title><link>${origin}/news/${key}/</link><description>${escape(about)}</description>`,
    ...entries,
    '</channel></rss>',
  ].join('\n');
}

function article(key, slug) {
  const item = FEEDS[key]?.items.find((one) => one.slug === slug);
  if (!item) return null;
  return `<!doctype html><html><head><meta charset="utf-8"><title>${escape(item.title)}</title></head><body><article><h1>${escape(item.title)}</h1>${item.body.map((p) => `<p>${escape(p)}</p>`).join('')}</article></body></html>`;
}

export async function serve({ request, response, path }) {
  if (request.method !== 'GET' || !path.startsWith('/news/')) return false;
  const origin = `http://${request.headers.host}`;
  const [, , key, slug] = path.split('/');
  const xml = /^(\w+)\.xml$/.exec(key ?? '');
  let body = null;
  let type = 'text/html; charset=utf-8';
  if (xml && FEEDS[xml[1]]) {
    body = feed(origin, xml[1]);
    type = 'application/rss+xml; charset=utf-8';
  } else if (key && slug) {
    body = article(key, slug);
  }
  if (body === null) {
    response.writeHead(404, { 'content-type': 'text/plain' });
    response.end('No such page.');
    return true;
  }
  const payload = Buffer.from(body);
  response.writeHead(200, { 'content-type': type, 'content-length': payload.length });
  response.end(payload);
  return true;
}

export function answer(asked, { textOf }) {
  const messages = asked.messages ?? [];
  const system = textOf(messages.find((one) => one.role === 'system')?.content ?? '');
  const user = textOf(messages.find((one) => one.role === 'user')?.content ?? '');
  if (system.startsWith('Summarize the article that follows')) {
    const title = /^Title:\s*(.+)$/m.exec(user)?.[1]?.trim() ?? '';
    const known = SUMMARIES[title];
    if (known) return { text: known };
    const first = user.split('\n').map((line) => line.trim()).filter((line) => line && !line.startsWith('Title:'))[0] ?? '';
    return { text: first.split(/(?<=\.)\s/).slice(0, 2).join(' ') || 'There is little in it beyond the title.' };
  }
  if (system.startsWith('Below is a list of news items')) return { text: DIGEST };
  return null;
}
