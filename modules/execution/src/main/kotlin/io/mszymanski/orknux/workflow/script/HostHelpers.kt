package io.mszymanski.orknux.workflow.script

/**
 * The JavaScript both sandboxes hand their guests, written once.
 *
 * A plugin and a workflow function reach the server through the same door and
 * get the same helpers, but the helpers used to be written out twice - once in
 * [ScriptRunner] and once in [PluginRunner] - and the copies had already drifted:
 * when functions were given HTTP on 2026-09-06 the plugin side kept an older
 * shape with no `post` and no parsed `json`, so the same call written in the two
 * places answered differently. Two copies of an API is two APIs.
 *
 * What differs between them is one sentence - what to say when the door is not
 * there - and that is a parameter rather than a reason to write it all again.
 */
internal object HostHelpers {

    /**
     * The levels, as the guest compares them, and what a setting names.
     *
     * `off` is a number nothing reaches rather than a branch of its own: a
     * threshold is one comparison wherever it is written, and a special case
     * would be a second way for this to be wrong.
     */
    val LEVELS = mapOf("debug" to 10, "info" to 20, "warn" to 30, "error" to 40, "off" to 99)

    /** The number a named level compares as, or `info` for a name nobody has. */
    fun threshold(named: String): Int = LEVELS[named.trim().lowercase()] ?: LEVELS.getValue("info")

    /**
     * `orknux.log`, as both a plugin and a function see it.
     *
     * A sandbox with no `console` is a sandbox nobody can debug. `print` and
     * `load` are turned off by name and are staying off - they write to the
     * server's own streams and take whatever they are given - so this is the way
     * to say something: the line is built in the guest, crosses as text, and the
     * server decides where it goes.
     *
     * **The level is decided in here, before anything crosses.** A `debug` line
     * on an installation logging at `info` costs one comparison and is dropped
     * where it was written, so a function may leave its tracing in and pay for
     * it only when somebody turns the level down.
     *
     * Arguments are joined with a space, and anything that is not a string is
     * JSON - which is what somebody logging an object wants, and the alternative
     * is `[object Object]`.
     *
     * @param threshold the lowest level that is kept, as its number.
     */
    fun log(threshold: Int): String = """
        log: (function () {
          const levels = { debug: 10, info: 20, warn: 30, error: 40 };
          const kept = $threshold;

          function say(level, args) {
            if (levels[level] < kept) return;
            const line = Array.prototype.map
              .call(args, function (one) {
                if (typeof one === 'string') return one;
                try {
                  return JSON.stringify(one);
                } catch (ignored) {
                  // A cycle, or something JSON cannot hold. Saying what it was
                  // beats dropping the line somebody wrote to find a problem.
                  return String(one);
                }
              })
              .join(' ');
            globalThis.__orknuxLog(level, line);
          }

          return {
            debug: function () { say('debug', arguments); },
            info: function () { say('info', arguments); },
            warn: function () { say('warn', arguments); },
            error: function () { say('error', arguments); },
          };
        })(),
    """.trimIndent()

    /**
     * `orknux.slack`, as both a plugin and a function see it.
     *
     * Read a thread, post a message, add a reaction - each hands the host a
     * connection and gets an answer back as data, the connection read out of an
     * object or taken as a bare id so `trigger.connection` and a number both
     * work. Written here once for the reason http and log are: the two runners
     * had their own copy of the thread reader and were one edit from disagreeing.
     *
     * Each door says its own thing when it is not wired, because the reason
     * differs: a plugin was not granted the capability, a function is on an
     * installation that answers none. Both are data, like every refusal here.
     */
    fun slack(
        readAbsent: String,
        postAbsent: String,
        reactAbsent: String,
        messageAbsent: String,
        userAbsent: String,
        mentionAbsent: String,
        searchAbsent: String,
        suggestAbsent: String,
        uploadAbsent: String,
        apiAbsent: String,
    ): String = """
        slack: {
          thread(connection, channel, threadTs, limit) {
            const host = globalThis.__orknuxHost;
            if (host === undefined || host.slack_read_thread === undefined) {
              return { error: '$readAbsent' };
            }
            const id = connection === null || typeof connection !== 'object' ? connection : connection.id;
            return JSON.parse(host.slack_read_thread(JSON.stringify([id, channel, threadTs, limit ?? null])));
          },
          post(connection, channel, text, threadTs) {
            const host = globalThis.__orknuxHost;
            if (host === undefined || host.slack_post_message === undefined) {
              return { error: '$postAbsent' };
            }
            const id = connection === null || typeof connection !== 'object' ? connection : connection.id;
            return JSON.parse(host.slack_post_message(JSON.stringify([id, channel, text, threadTs ?? null])));
          },
          react(connection, channel, ts, emoji) {
            const host = globalThis.__orknuxHost;
            if (host === undefined || host.slack_add_reaction === undefined) {
              return { error: '$reactAbsent' };
            }
            const id = connection === null || typeof connection !== 'object' ? connection : connection.id;
            return JSON.parse(host.slack_add_reaction(JSON.stringify([id, channel, ts, emoji])));
          },
          message(connection, link) {
            const host = globalThis.__orknuxHost;
            if (host === undefined || host.slack_read_message === undefined) {
              return { error: '$messageAbsent' };
            }
            const id = connection === null || typeof connection !== 'object' ? connection : connection.id;
            return JSON.parse(host.slack_read_message(JSON.stringify([id, link])));
          },
          user(connection, userId) {
            const host = globalThis.__orknuxHost;
            if (host === undefined || host.slack_read_user === undefined) {
              return { error: '$userAbsent' };
            }
            const id = connection === null || typeof connection !== 'object' ? connection : connection.id;
            return JSON.parse(host.slack_read_user(JSON.stringify([id, userId])));
          },
          mention(connection, name) {
            const host = globalThis.__orknuxHost;
            if (host === undefined || host.slack_mention === undefined) {
              return { error: '$mentionAbsent' };
            }
            const id = connection === null || typeof connection !== 'object' ? connection : connection.id;
            return JSON.parse(host.slack_mention(JSON.stringify([id, name])));
          },
          search(connection, query, limit) {
            const host = globalThis.__orknuxHost;
            if (host === undefined || host.slack_search === undefined) {
              return { error: '$searchAbsent' };
            }
            const id = connection === null || typeof connection !== 'object' ? connection : connection.id;
            return JSON.parse(host.slack_search(JSON.stringify([id, query, limit ?? null])));
          },
          suggest(connection, typed, kind, limit) {
            const host = globalThis.__orknuxHost;
            if (host === undefined || host.slack_suggest === undefined) {
              return { error: '$suggestAbsent' };
            }
            const id = connection === null || typeof connection !== 'object' ? connection : connection.id;
            return JSON.parse(host.slack_suggest(JSON.stringify([id, typed, kind ?? null, limit ?? null])));
          },
          /*
           * A file, as text or as base64, put on Slack for it to host. Only the
           * keys this knows are copied across, for the reason the connections
           * query copies its filter: an object with a getter or a cycle in it
           * sends the strings it meant and nothing else.
           */
          upload(connection, file) {
            const host = globalThis.__orknuxHost;
            if (host === undefined || host.slack_upload_file === undefined) {
              return { error: '$uploadAbsent' };
            }
            if (file === null || typeof file !== 'object' || Array.isArray(file)) {
              return { error: 'slack.upload takes { filename, content or base64, title, channel, comment, threadTs }' };
            }
            const id = connection === null || typeof connection !== 'object' ? connection : connection.id;
            const asked = { op: 'upload' };
            ['filename', 'content', 'base64', 'title', 'channel', 'comment', 'threadTs'].forEach(function (key) {
              if (file[key] !== undefined && file[key] !== null) asked[key] = String(file[key]);
            });
            return JSON.parse(host.slack_upload_file(JSON.stringify([id, asked])));
          },
          /* A url Slack keeps a pointer to rather than a copy of; the same grant. */
          remoteFile(connection, file) {
            const host = globalThis.__orknuxHost;
            if (host === undefined || host.slack_upload_file === undefined) {
              return { error: '$uploadAbsent' };
            }
            if (file === null || typeof file !== 'object' || Array.isArray(file)) {
              return { error: 'slack.remoteFile takes { url, title, filetype, channel }' };
            }
            const id = connection === null || typeof connection !== 'object' ? connection : connection.id;
            const asked = { op: 'remote' };
            ['url', 'title', 'filetype', 'channel'].forEach(function (key) {
              if (file[key] !== undefined && file[key] !== null) asked[key] = String(file[key]);
            });
            return JSON.parse(host.slack_upload_file(JSON.stringify([id, asked])));
          },
          /*
           * One of Slack's read methods, with the connection's bot token or,
           * for { as: 'user' }, its user token. Arguments cross as strings, the
           * way Slack's form takes them; anything that is not a string, a
           * number or a boolean is refused here rather than sent as
           * [object Object]. Which methods are read is the server's list.
           */
          api(connection, method, args, options) {
            const host = globalThis.__orknuxHost;
            if (host === undefined || host.slack_web_api_read === undefined) {
              return { error: '$apiAbsent' };
            }
            const given = args === undefined || args === null ? {} : args;
            if (typeof given !== 'object' || Array.isArray(given)) {
              return { error: 'slack.api takes its arguments as an object, as Slack names them' };
            }
            const sent = {};
            for (const key of Object.keys(given)) {
              const value = given[key];
              if (value === undefined || value === null) continue;
              if (typeof value !== 'string' && typeof value !== 'number' && typeof value !== 'boolean') {
                return { error: 'slack.api sends strings, numbers and booleans, and ' + key + ' is none of them' };
              }
              sent[key] = String(value);
            }
            const as = options !== undefined && options !== null && options.as === 'user' ? 'user' : 'bot';
            const id = connection === null || typeof connection !== 'object' ? connection : connection.id;
            return JSON.parse(host.slack_web_api_read(JSON.stringify([id, { op: 'api', method: String(method), args: sent, as: as }])));
          },
          /* A file's bytes by its id, with the bot token; the same grant. */
          download(connection, fileId) {
            const host = globalThis.__orknuxHost;
            if (host === undefined || host.slack_web_api_read === undefined) {
              return { error: '$apiAbsent' };
            }
            const id = connection === null || typeof connection !== 'object' ? connection : connection.id;
            return JSON.parse(host.slack_web_api_read(JSON.stringify([id, { op: 'download', file: String(fileId) }])));
          },
        },
    """.trimIndent()

    /**
     * `orknux.kafka`, as both a plugin and a function see it.
     *
     * `metadata(connection, what, args)` answers what the cluster says, or
     * `{ error }`. `what` is one of `cluster`, `topics`, `topic`, `groups` and
     * `group`; only the arguments those take are copied across, as strings,
     * numbers and booleans, so nothing else a guest hands over crosses.
     *
     * `produce(connection, topic, records)` writes records - each `{ value, key?,
     * headers?, partition? }`, or a bare string as the value - and answers
     * `{ topic, written, records: [{ partition, offset, timestamp }] }` or
     * `{ error }`. Its own grant, `KAFKA_PRODUCE`; only those four fields of a
     * record cross, as text.
     *
     * @param absent what to say when this door is not wired.
     * @param produceAbsent what to say when writing is not.
     */
    fun kafka(absent: String, produceAbsent: String = absent): String = """
        kafka: {
          metadata(connection, what, args) {
            const host = globalThis.__orknuxHost;
            if (host === undefined || host.kafka_read_metadata === undefined) {
              return { error: '$absent' };
            }
            // A saved connection crosses as its id; one the Add dialog is testing has none, and crosses as its draft's token.
            const id = connection === null || typeof connection !== 'object' ? connection
              : connection.id !== undefined && connection.id !== null ? connection.id
              : typeof connection.draft === 'string' ? { draft: connection.draft } : undefined;
            const given = args === undefined || args === null || typeof args !== 'object' ? {} : args;
            const asked = { what: String(what ?? '') };
            if (given.name !== undefined && given.name !== null) asked.name = String(given.name);
            if (given.query !== undefined && given.query !== null) asked.query = String(given.query);
            if (given.limit !== undefined && given.limit !== null) asked.limit = Number(given.limit);
            if (given.internal !== undefined && given.internal !== null) asked.internal = given.internal === true;
            return JSON.parse(host.kafka_read_metadata(JSON.stringify([id, asked])));
          },
          produce(connection, topic, records) {
            const host = globalThis.__orknuxHost;
            if (host === undefined || host.kafka_produce === undefined) {
              return { error: '$produceAbsent' };
            }
            const id = connection === null || typeof connection !== 'object' ? connection
              : connection.id !== undefined && connection.id !== null ? connection.id
              : typeof connection.draft === 'string' ? { draft: connection.draft } : undefined;
            const text = function (value) {
              if (value === undefined || value === null) return null;
              return typeof value === 'string' ? value : JSON.stringify(value);
            };
            const listed = Array.isArray(records) ? records : records === undefined || records === null ? [] : [records];
            const sent = listed.map(function (one) {
              if (one === null || typeof one !== 'object') return { value: text(one) };
              const out = { value: text(one.value) };
              if (one.key !== undefined && one.key !== null) out.key = String(one.key);
              if (one.partition !== undefined && one.partition !== null) out.partition = Number(one.partition);
              if (one.headers !== undefined && one.headers !== null && typeof one.headers === 'object') {
                out.headers = {};
                Object.keys(one.headers).forEach(function (name) { out.headers[String(name)] = String(one.headers[name]); });
              }
              return out;
            });
            return JSON.parse(host.kafka_produce(JSON.stringify([id, { topic: String(topic ?? ''), records: sent }])));
          },
        },
    """.trimIndent()

    /**
     * `orknux.mail`, as both a plugin and a function see it.
     *
     * `send(connection, message)` sends one mail through an SMTP connection and
     * answers `{ messageId, to, cc, bcc, subject }` or `{ error }`. Only the
     * keys the door reads cross, each as the type it takes: addresses as lists
     * of text - a string is one entry, which may itself name several, since
     * splitting `"Doe, Jane" <jane@example.com>` on its comma is the server's
     * parser's job and not a regex's - and a file as `{ filename, contentType,
     * base64 }` or `{ filename, contentType, text }`.
     *
     * @param absent what to say when this door is not wired.
     */
    fun mail(absent: String): String = """
        mail: {
          send(connection, message) {
            const host = globalThis.__orknuxHost;
            if (host === undefined || host.mail_send === undefined) {
              return { error: '$absent' };
            }
            const id = connection === null || typeof connection !== 'object' ? connection : connection.id;
            const given = message === undefined || message === null || typeof message !== 'object' ? {} : message;
            const list = function (value) {
              if (value === undefined || value === null || value === '') return [];
              return (Array.isArray(value) ? value : [value])
                .filter(function (one) { return one !== undefined && one !== null; })
                .map(function (one) { return String(one); });
            };
            const asked = { to: list(given.to), cc: list(given.cc), bcc: list(given.bcc), subject: String(given.subject ?? '') };
            ['text', 'html', 'replyTo', 'inReplyTo', 'fromName'].forEach(function (name) {
              if (given[name] !== undefined && given[name] !== null) asked[name] = String(given[name]);
            });
            asked.references = list(given.references);
            asked.attachments = (Array.isArray(given.attachments) ? given.attachments : [])
              .filter(function (one) { return one !== null && typeof one === 'object'; })
              .map(function (one) {
                const file = { filename: String(one.filename ?? '') };
                if (one.contentType !== undefined && one.contentType !== null) file.contentType = String(one.contentType);
                if (typeof one.base64 === 'string') file.base64 = one.base64;
                else if (one.text !== undefined && one.text !== null) file.text = String(one.text);
                return file;
              });
            return JSON.parse(host.mail_send(JSON.stringify([id, asked])));
          },
        },
    """.trimIndent()

    /**
     * `orknux.granted()`: the capabilities this guest was given, by name, sorted.
     *
     * Read off the door itself rather than told separately, so it cannot say a
     * capability is there that a call would then be refused - each name is a
     * member the host bound, and nothing else. It reads nothing and reaches
     * nothing, which is why it needs no grant of its own: a plugin checking
     * what it may do before it tries - and saying so to a person - is the use.
     */
    fun granted(): String = """
        granted() {
          const host = globalThis.__orknuxHost;
          if (host === undefined || host === null) return [];
          return Object.keys(host).map(function (name) { return String(name).toUpperCase(); }).sort();
        },
    """.trimIndent()

    /**
     * `orknux.connections`, as both a plugin and a function see it. Issue #597.
     *
     * `query(filter)` answers `{ connections: [...] }` - the workspace's own,
     * each a handle the Slack doors take as it is - or `{ error }`. The filter
     * is an object so that a later field is a new key rather than a new call,
     * and only the keys this knows are copied across: a guest handing over an
     * object with a getter or a cycle in it gets the two strings it meant and
     * nothing else crosses.
     *
     * @param absent what to say when this door is not wired: a plugin was not
     *   granted it, or a function is on an installation that answers none.
     */
    fun connections(absent: String): String = """
        connections: {
          query(filter) {
            const host = globalThis.__orknuxHost;
            if (host === undefined || host.connections_query === undefined) {
              return { error: '$absent' };
            }
            const given = filter === undefined || filter === null ? {} : filter;
            if (typeof given !== 'object' || Array.isArray(given)) {
              return { error: 'connections.query takes an object: { type, name }, both optional' };
            }
            const asked = {};
            if (given.type !== undefined && given.type !== null) asked.type = String(given.type);
            if (given.name !== undefined && given.name !== null) asked.name = String(given.name);
            return JSON.parse(host.connections_query(JSON.stringify(asked)));
          },
        },
    """.trimIndent()

    /**
     * `orknux.http`, as both a plugin and a function see it.
     *
     * The guest never holds a socket: it hands over a URL and gets an answer
     * back as data, which is what keeps this a door rather than a network.
     * Where it may get to is the installation's proxy rules - the same rules a
     * Slack call and an MCP call obey - which this cannot see and cannot argue
     * with.
     *
     * Answers `{ status, headers, body }` with `json` beside `body` where the
     * reply parsed, or `{ error }` saying why not. A refusal is data, like every
     * other answer here: a condition that cannot reach a service has to be able
     * to decide rather than throw and become undecidable.
     *
     * @param absent what to say when this installation has no door wired.
     */
    fun http(absent: String): String = """
        http: {
          request(what) {
            const host = globalThis.__orknuxHost;
            if (host === undefined || host.network_request === undefined) {
              return { error: '$absent' };
            }
            const asked = what === null || typeof what !== 'object' ? { url: what } : what;

            const headers = Object.assign({}, asked.headers ?? {});
            let body = asked.body ?? null;
            /*
             * An object body is JSON, and says so.
             *
             * Stringifying it by hand is the easy half; the header is the half
             * people forget, and a service answering 415 to a body that looks
             * perfectly good is a bad afternoon. A string body is passed through
             * untouched - somebody sending form-encoded text meant it.
             */
            if (body !== null && typeof body === 'object') {
              body = JSON.stringify(body);
              const named = Object.keys(headers).some((name) => name.toLowerCase() === 'content-type');
              if (!named) headers['content-type'] = 'application/json';
            }

            /*
             * Binary crosses as base64, because text is all that crosses.
             *
             * `bodyBase64` says the body is base64 and the bytes it decodes to
             * are what is sent; `binary` asks for the answer's bytes back the
             * same way, as `base64` beside `contentType` and `size`. Neither
             * set, everything is text, exactly as it always was.
             */
            const options = {};
            if (asked.bodyBase64 !== undefined && asked.bodyBase64 !== null) {
              body = asked.bodyBase64;
              options.sendBase64 = true;
            }
            if (asked.binary === true) options.wantBytes = true;

            const answer = JSON.parse(
              host.network_request(
                JSON.stringify([
                  asked.url ?? null,
                  (asked.method ?? 'GET').toUpperCase(),
                  headers,
                  body,
                  Object.keys(options).length === 0 ? null : options,
                ]),
              ),
            );

            /*
             * `json` beside `body`, never instead of it.
             *
             * Nearly every service answers JSON and nearly every caller wants it
             * parsed, so parsing it here saves the same three lines being written
             * every time - and a reply that is not JSON, or is JSON the service
             * got wrong, simply has no `json` rather than throwing. `body` is
             * always the text that arrived, so nothing is hidden by this.
             */
            if (answer.error === undefined && typeof answer.body === 'string') {
              try {
                answer.json = JSON.parse(answer.body);
              } catch (ignored) {
                // Not JSON. `body` still is what it is.
              }
            }
            return answer;
          },

          /** The two nearly everybody wants, spelled out. */
          get(url, headers) {
            return globalThis.orknux.http.request({ url, method: 'GET', headers });
          },

          post(url, body, headers) {
            return globalThis.orknux.http.request({ url, method: 'POST', body, headers });
          },

          /**
           * Sends bytes - a file - given as base64, which is the one shape
           * binary has on this side of the sandbox. The content type is a
           * parameter because a server receiving a file cares what it is;
           * left out, it is sent as an octet stream.
           */
          upload(url, base64, contentType, headers) {
            const named = Object.assign({}, headers ?? {});
            const has = Object.keys(named).some((name) => name.toLowerCase() === 'content-type');
            if (!has) named['content-type'] = contentType ?? 'application/octet-stream';
            return globalThis.orknux.http.request({ url, method: 'POST', bodyBase64: base64, headers: named });
          },

          /**
           * Fetches binary content - an image, a PDF - and answers it as
           * `base64` beside `contentType` and `size`, instead of a string
           * the bytes were never going to survive being read as.
           */
          download(url, headers) {
            return globalThis.orknux.http.request({ url, method: 'GET', headers, binary: true });
          },

          /**
           * Talks to a WebSocket: opens it, sends each message in turn and
           * waits for one text reply to each, then closes it - all inside
           * this one call, so the guest still never holds a socket.
           *
           * Under the request door's grant and rules, because the reach is
           * the same: an address this server can get to, through the proxy
           * rules, asked about first. An object message is sent as JSON.
           * Answers `{ replies, json }`, `json` holding each reply parsed or
           * null; or `{ error, replies }` with what arrived before it failed.
           */
          websocket(url, messages, options) {
            const host = globalThis.__orknuxHost;
            if (host === undefined || host.network_request === undefined) {
              return { error: '$absent', replies: [] };
            }
            const list = (Array.isArray(messages) ? messages : [messages])
              .map((message) => (typeof message === 'string' ? message : JSON.stringify(message)));
            const asked = options === null || typeof options !== 'object' ? {} : options;
            const answer = JSON.parse(
              host.network_request(
                JSON.stringify({
                  op: 'websocket',
                  url: url ?? null,
                  messages: list,
                  headers: asked.headers ?? {},
                  timeoutMs: asked.timeoutMs ?? null,
                }),
              ),
            );
            if (!Array.isArray(answer.replies)) answer.replies = [];
            answer.json = answer.replies.map((reply) => {
              try {
                return JSON.parse(reply);
              } catch (ignored) {
                return null;
              }
            });
            return answer;
          },
        },
    """.trimIndent()

    /**
     * `orknux.session.store`, the AI session's own scratchpad.
     *
     * What one tool call puts, a later one gets, for as long as the session
     * lives - and no other session ever sees it; see [SessionScratch]. The
     * doors are only bound where the call belongs to a session, so a function
     * tried from its editor page or a webhook script says so in a sentence
     * instead of quietly writing into nowhere.
     */
    /**
     * What a plugin can compute, since the engine cannot.
     *
     * Ungranted, beside the log and the store: a digest reaches nothing, sends
     * nothing and learns nothing. Everything crosses as base64 because only
     * text crosses, and every call takes `{ base64 }`, `{ text }` or a bare
     * string - so a plugin holding a string need not ask for TEXT_ENCODING
     * just to hash it.
     *
     * Every call answers an object: `{ base64 }`, `{ equal }` or `{ error }`,
     * the way the other helpers do. A refusal is data a plugin can act on
     * rather than a throw it has to catch.
     *
     * What crosses the doors is not JSON. Each answers `ok:<base64>` or
     * `no:<sentence>` - two shapes, split on the first colon - because the
     * alternative was a JSON parser on the far side of a boundary that exists
     * to keep things simple.
     */
    fun crypto(): String = """
        crypto: {
          /** Whichever shape was handed over, as the pair a door takes. */
          __bytes(given) {
            if (given === null || given === undefined) return null;
            if (typeof given === 'string') return ['text', given];
            if (typeof given !== 'object') return null;
            if (typeof given.base64 === 'string') return ['base64', given.base64];
            if (typeof given.text === 'string') return ['text', given.text];
            return null;
          },

          /** `ok:...` or `no:...`, as the object a plugin reads. */
          __read(answer, key) {
            if (typeof answer !== 'string') return { error: 'the crypto helper said nothing' };
            const at = answer.indexOf(':');
            const said = answer.slice(0, at);
            const rest = answer.slice(at + 1);
            if (said === 'no') return { error: rest };
            if (key === 'equal') return { equal: rest === 'true' };
            if (key === 'text') return { text: rest };
            return { base64: rest };
          },

          hash(algorithm, input) {
            const door = globalThis.__orknuxCryptoHash;
            if (door === undefined) return { error: 'this server has no crypto helper' };
            const held = this.__bytes(input);
            if (held === null) return { error: 'input has to be { base64 }, { text } or a string' };
            return this.__read(door(String(algorithm), held[0], held[1]));
          },

          hmac(algorithm, key, input) {
            const door = globalThis.__orknuxCryptoHmac;
            if (door === undefined) return { error: 'this server has no crypto helper' };
            const theKey = this.__bytes(key);
            const held = this.__bytes(input);
            if (theKey === null) return { error: 'key has to be { base64 }, { text } or a string' };
            if (held === null) return { error: 'input has to be { base64 }, { text } or a string' };
            return this.__read(door(String(algorithm), theKey[0], theKey[1], held[0], held[1]));
          },

          pbkdf2(algorithm, password, salt, iterations, length) {
            const door = globalThis.__orknuxCryptoPbkdf2;
            if (door === undefined) return { error: 'this server has no crypto helper' };
            const pw = this.__bytes(password);
            const theSalt = this.__bytes(salt);
            if (pw === null) return { error: 'password has to be { base64 }, { text } or a string' };
            if (theSalt === null) return { error: 'salt has to be { base64 }, { text } or a string' };
            return this.__read(
              door(String(algorithm), pw[0], pw[1], theSalt[0], theSalt[1], Number(iterations), Number(length)),
            );
          },

          random(bytes) {
            const door = globalThis.__orknuxCryptoRandom;
            if (door === undefined) return { error: 'this server has no crypto helper' };
            return this.__read(door(Number(bytes)));
          },

          /**
           * Whether two byte strings are equal, in time that does not depend
           * on where they differ. Comparing a signature with === leaks its
           * prefix through how long the comparison took, and a constant-time
           * comparison written here stops being one once a JIT has seen it.
           */
          timingSafeEqual(a, b) {
            const door = globalThis.__orknuxCryptoEqual;
            if (door === undefined) return { error: 'this server has no crypto helper' };
            const left = this.__bytes(a);
            const right = this.__bytes(b);
            if (left === null || right === null) {
              return { error: 'both sides have to be { base64 }, { text } or a string' };
            }
            return this.__read(door(left[0], left[1], right[0], right[1]), 'equal');
          },
        },
    """.trimIndent()

    /**
     * Turning bytes into text and back, which is not cryptography.
     *
     * It lived under `crypto` while that was the only helper that needed it,
     * which put base64 - a way of writing bytes down - beside digests and key
     * derivation. A plugin encoding a payload is not doing cryptography, and a
     * name is where somebody looks first.
     *
     * Here at all because without it the sandbox cannot do this: there is no
     * `TextEncoder` unless somebody granted TEXT_ENCODING, so a plugin holding
     * a string has no way to make bytes of it and no way to read bytes back.
     */
    /**
     * Drawing an SVG, which the sandbox cannot do for itself.
     *
     * There is no WebAssembly in this engine and no rasteriser in the language,
     * so a plugin holding a diagram has no way to turn it into a picture - the
     * work is the server's, and this is how it is asked for.
     *
     * The answer is base64 because bytes are not JSON and JSON is all that
     * crosses a door. That is not the failure the model kept hitting: this
     * base64 is handed straight to whatever takes bytes, inside the sandbox,
     * and never passes through anything that has to retype it.
     */
    fun render(absent: String, absentPdf: String): String = """
        render: {
          /**
           * An SVG drawn as a PNG.
           *
           * @param svg the markup itself, not base64 and not a url.
           * @param width how wide the picture should be in pixels, or left out
           *   for the size the document declares.
           * @returns `{ base64, bytes }`, or `{ error }` saying what was wrong.
           */
          pngFromSvg(svg, width) {
            const host = globalThis.__orknuxHost;
            if (host === undefined || host.render_png === undefined) {
              return { error: '$absent' };
            }
            if (typeof svg !== 'string') return { error: 'the svg has to be the markup, as a string' };

            return JSON.parse(host.render_png(JSON.stringify([svg, width ?? null])));
          },

          /**
           * One page of a PDF, drawn as a PNG.
           *
           * What a plugin that just made a document uses to look at what it
           * actually produced - and what lets an agent check its own work
           * rather than describing what it meant to write.
           *
           * @param pdf the document as base64, which is the shape a plugin
           *   already holds it in.
           * @param page which page, counting from one. Left out for the first.
           * @param width how wide the picture should be in pixels, or left out
           *   for something a screen can read.
           * @returns `{ base64, bytes, width, height, pages }`, or `{ error }`
           *   saying what was wrong.
           */
          pngFromPdf(pdf, page, width) {
            const host = globalThis.__orknuxHost;
            if (host === undefined || host.render_pdf === undefined) {
              return { error: '$absentPdf' };
            }
            if (typeof pdf !== 'string') return { error: 'the pdf has to be base64, as a string' };

            return JSON.parse(host.render_pdf(JSON.stringify([pdf, page ?? null, width ?? null])));
          },

          /**
           * What a PDF *says*, as HTML.
           *
           * The other question about a document: `pngFromPdf` is for looking
           * at a page - is the table cut in half, did the diagram land - and
           * this is for reading it. Reading a thousand words back out of a
           * picture costs a vision model a thousand words of tokens and some
           * guessing; the text is already in the file.
           *
           * Text in reading order, a paragraph per block and a `<section>` per
           * page. Not the page's design: columns and tables are flattened into
           * the order they are read in. Where the layout is the question, draw
           * the page.
           *
           * @param pdf the document as base64.
           * @param from the first page to read, counting from one. Left out
           *   starts at the beginning.
           * @param to the last page to read. Left out reads to the end - and a
           *   long document is refused by size, with the number in the
           *   sentence, so a range is the answer to that.
           * @returns `{ html, pages, from, to, characters }`, or `{ error }`
           *   saying what was wrong.
           */
          htmlFromPdf(pdf, from, to) {
            const host = globalThis.__orknuxHost;
            if (host === undefined || host.render_pdf === undefined) {
              return { error: '$absentPdf' };
            }
            if (typeof pdf !== 'string') return { error: 'the pdf has to be base64, as a string' };

            // An object rather than a third positional array, so the door can
            // tell the two calls apart: they share one grant because they share
            // one parser, which is what the grant is about.
            return JSON.parse(
              host.render_pdf(JSON.stringify({ op: 'html', pdf: pdf, from: from ?? null, to: to ?? null })),
            );
          },
        },
    """.trimIndent()

    fun encoding(): String = """
        encoding: {
          /** Whichever shape was handed over, as the pair a door takes. */
          __bytes(given) {
            if (given === null || given === undefined) return null;
            if (typeof given === 'string') return ['text', given];
            if (typeof given !== 'object') return null;
            if (typeof given.base64 === 'string') return ['base64', given.base64];
            if (typeof given.text === 'string') return ['text', given.text];
            return null;
          },

          /** Text, or bytes, as the base64 that writes them down. */
          encodeBase64(input) {
            const door = globalThis.__orknuxCryptoEncode;
            if (door === undefined) return { error: 'this server has no encoding helper' };
            const held = this.__bytes(input);
            if (held === null) return { error: 'input has to be { base64 }, { text } or a string' };
            const answer = door(held[0], held[1]);
            const at = answer.indexOf(':');
            return answer.slice(0, at) === 'no'
              ? { error: answer.slice(at + 1) }
              : { base64: answer.slice(at + 1) };
          },

          /** Base64 as the text it spells; a refusal where it spells none. */
          decodeBase64(base64) {
            const door = globalThis.__orknuxCryptoDecode;
            if (door === undefined) return { error: 'this server has no encoding helper' };
            if (typeof base64 !== 'string') return { error: 'base64 has to be a string' };
            const answer = door(base64);
            const at = answer.indexOf(':');
            return answer.slice(0, at) === 'no'
              ? { error: answer.slice(at + 1) }
              : { text: answer.slice(at + 1) };
          },
        },
    """.trimIndent()

    fun sessionStore(): String = """
        session: {
          /**
           * Where this conversation came from, as far as anything can answer
           * back to it: for a Slack-started one { source: 'slack', connection,
           * channel, threadTs, user, direct }. Null for a conversation started
           * anywhere else, or a call made inside none.
           */
          origin() {
            const door = globalThis.__orknuxSessionOrigin;
            if (door === undefined) return null;
            const said = door();
            return said === null || said === undefined ? null : JSON.parse(said);
          },

          store: {
            /**
             * Stores one value under a key, replacing what was there. The value
             * makes the trip as JSON, so what comes back out is a copy - and
             * anything JSON cannot say (a function, undefined) does not survive.
             */
            put(key, value, kind) {
              const door = globalThis.__orknuxStorePut;
              if (door === undefined) {
                return { error: 'there is no session store here: only a call made inside an AI session carries one' };
              }
              const type = kind && typeof kind.contentType === 'string' ? kind.contentType : '';
              const binary = kind && typeof kind.binary === 'boolean' ? (kind.binary ? '1' : '0') : null;
              const refused = door(String(key), JSON.stringify(value === undefined ? null : value), type, binary);
              return refused === null ? { ok: true } : { error: refused };
            },

            /**
             * What the key was recorded as holding: { contentType, binary },
             * where binary means the value is base64 bytes. Null where nothing
             * was said, or nothing is kept - an older server says nothing at
             * all. Issue #559.
             */
            kind(key) {
              const door = globalThis.__orknuxStoreKind;
              if (door === undefined) return null;
              const said = door(String(key));
              if (said === null || said === undefined) return null;
              const at = String(said).lastIndexOf('\n');
              const type = String(said).slice(0, at);
              return { contentType: type === '' ? null : type, binary: String(said).slice(at + 1) === '1' };
            },

            /** What the key holds, parsed, or null where nothing does. */
            get(key) {
              const door = globalThis.__orknuxStoreGet;
              if (door === undefined) return null;
              const held = door(String(key));
              if (held === null) return null;
              const value = JSON.parse(held);
              /*
               * Without the byte-order mark a spreadsheet export starts with.
               * Kept, a CSV read with csv.DictReader names its first column
               * '\ufeffid', and the program's first lookup of 'id' fails -
               * which is what the first program an agent wrote over an
               * attached CSV did. The mark says nothing about the text.
               */
              return typeof value === 'string' && value.charCodeAt(0) === 0xfeff ? value.slice(1) : value;
            },

            /**
             * Removes what the key holds, if anything. Idempotent - a key that
             * holds nothing is left as it was. Answers { ok: true }, or an error
             * where there is no store here. Issue #418.
             */
            unset(key) {
              const door = globalThis.__orknuxStoreUnset;
              if (door === undefined) {
                return { error: 'there is no session store here: only a call made inside an AI session carries one' };
              }
              door(String(key));
              return { ok: true };
            },
          },
        },
    """.trimIndent()

    /**
     * `orknux.store`, a plugin's own data kept between calls, in each workspace
     * it runs in. Every value makes the trip as JSON. [absent] is what is said
     * where the door is not bound: the plugin was not granted PLUGIN_STORE, or
     * the call belongs to no workspace.
     */
    fun pluginStore(absent: String): String = """
        store: {
          /** What [key] holds, parsed; null where it holds nothing. */
          get(key) {
            const door = globalThis.__orknuxPluginStore;
            if (door === undefined) return null;
            const said = JSON.parse(door(JSON.stringify({ op: 'get', key: String(key) })));
            return said.value === undefined ? null : said.value;
          },
          /** Keeps [value] under [key], replacing what was there: { ok: true } or { error }. */
          put(key, value) {
            const door = globalThis.__orknuxPluginStore;
            if (door === undefined) return { error: '$absent' };
            return JSON.parse(door(JSON.stringify({ op: 'put', key: String(key), value: value === undefined ? null : value })));
          },
          /** Removes [key], if it held anything: { ok: true } or { error }. */
          delete(key) {
            const door = globalThis.__orknuxPluginStore;
            if (door === undefined) return { error: '$absent' };
            return JSON.parse(door(JSON.stringify({ op: 'delete', key: String(key) })));
          },
          /** The keys starting with [prefix], in order, with their values: { entries: [{ key, value }] } or { error }. */
          list(prefix, limit) {
            const door = globalThis.__orknuxPluginStore;
            if (door === undefined) return { error: '$absent' };
            return JSON.parse(door(JSON.stringify({ op: 'list', prefix: prefix === undefined || prefix === null ? '' : String(prefix), limit: limit === undefined ? 100 : Number(limit) })));
          },
        },
    """.trimIndent()

    /**
     * `orknux.scratchpad`, the AI session's working files.
     *
     * A scratchpad is a document kept for the life of the session - the same
     * files the session's own agent reaches through its tools, so a plugin or a
     * function running inside a session works on the very same ones. One door
     * carries every operation as JSON in and JSON out, for the reason the store
     * keeps its doors few; the named methods here are what a script actually
     * calls. Every one answers an object - `{ ok: ... }` or `{ error: '...' }` -
     * the way the other helpers do, so a refusal is data rather than a throw.
     *
     * Bound only where the call belongs to a session; elsewhere every method
     * says there are no scratchpads here instead of writing into nowhere.
     */
    /**
     * `orknux.validate`: whether a document is the thing it claims to be.
     * Issue #416.
     *
     * Four named functions rather than one `check(format, text)`, because the
     * format is a fact about the call and not an argument somebody should be
     * able to misspell: `orknux.validate.json(text)` cannot be asked for a
     * format that does not exist.
     */
    fun validation(): String = """
        validate: {
          __call(format, text) {
            const door = globalThis.__orknuxValidate;
            if (door === undefined) {
              return { error: 'validation is not available here' };
            }
            const answer = door(JSON.stringify({ format: format, text: String(text ?? '') }));
            try {
              return JSON.parse(answer);
            } catch (error) {
              return { error: 'the validator said nothing' };
            }
          },
          /** True or false, for the common case: `if (!orknux.validate.isJson(text))`. */
          isJson(text) { return this.json(text).valid === true; },
          isYaml(text) { return this.yaml(text).valid === true; },
          isHtml(text) { return this.html(text).valid === true; },
          isMarkdown(text) { return this.markdown(text).valid === true; },
          /** `{ valid }`, or `{ valid: false, problems: [{ line, column, message }] }`. */
          json(text) { return this.__call('json', text); },
          yaml(text) { return this.__call('yaml', text); },
          html(text) { return this.__call('html', text); },
          markdown(text) { return this.__call('markdown', text); },
        },
    """.trimIndent()

    /**
     * `orknux.tools`, the asking agent's own tools, for a program an agent wrote
     * and runs with `code_run`: a hundred calls in a loop rather than a hundred
     * turns. Absent everywhere else, and said so - a function, a tool or a
     * plugin has no agent behind it.
     */
    fun agentTools(): String = """
        tools: {
          /**
           * Calls one of the agent's tools by name, as the agent would, and
           * answers what it answered - parsed where it is JSON, its text where
           * it is not. A refusal comes back as { error }, not thrown.
           */
          call(name, args) {
            const door = globalThis.__orknuxTool;
            if (door === undefined) {
              throw new Error('there are no agent tools here: only a program an agent runs with code_run can call them');
            }
            const answer = door(String(name), JSON.stringify(args === undefined || args === null ? {} : args));
            try {
              return JSON.parse(answer);
            } catch (error) {
              return answer;
            }
          },
        },
    """.trimIndent()

    fun scratchpads(): String = """
        scratchpad: {
          /** The one door, request and answer both JSON. */
          __call(request) {
            const door = globalThis.__orknuxScratchpad;
            if (door === undefined) {
              return { error: 'there are no scratchpads here: only a call made inside an AI session carries them' };
            }
            const answer = door(JSON.stringify(request));
            try {
              return JSON.parse(answer);
            } catch (error) {
              return { error: 'the scratchpad helper said nothing' };
            }
          },

          /** The session's scratchpads: name, what each is for, its size, whether it is shared. */
          list() {
            return this.__call({ op: 'list' });
          },

          /** A scratchpad's content, or a fragment when from and length are given. */
          read(name, from, length) {
            return this.__call({ op: 'read', name: String(name), from: from, length: length });
          },

          /** A scratchpad's whole text, or a thrown error where there is none to read. */
          text(name) {
            const answer = this.read(name);
            if (answer.error !== undefined) throw new Error(answer.error);
            // Without a leading byte-order mark, for the reason the store's get gives.
            const content = answer.ok.content;
            return typeof content === 'string' && content.charCodeAt(0) === 0xfeff ? content.slice(1) : content;
          },

          /**
           * Creates a scratchpad or replaces the whole of one. The third argument is
           * its description, or an options object { description, contentType } -
           * which is what Python's keyword arguments arrive as. With a contentType
           * that is not text, the content is base64 and the pad holds the file it
           * stands for: dropped, a program's xlsx was kept as a page of base64 text
           * and attached as that, six times (session 115).
           */
          write(name, content, description, options) {
            const given = description !== null && typeof description === 'object' ? description
              : options !== null && typeof options === 'object' ? options : {};
            const said = typeof description === 'string' ? description
              : typeof given.description === 'string' ? given.description : null;
            const request = {
              op: 'write',
              name: String(name),
              content: content === undefined || content === null ? '' : String(content),
              description: said,
            };
            if (typeof given.contentType === 'string' && given.contentType !== '') request.contentType = given.contentType;
            return this.__call(request);
          },

          /** Adds text to the end of a scratchpad. */
          append(name, text) {
            return this.__call({ op: 'append', name: String(name), text: String(text) });
          },

          /** Replaces one occurrence of a piece of text inside a scratchpad. */
          replace(name, oldText, newText) {
            return this.__call({ op: 'replace', name: String(name), old: String(oldText), new: String(newText) });
          },

          /** Sets what a scratchpad is for. */
          describe(name, description) {
            return this.__call({ op: 'describe', name: String(name), description: description === undefined ? null : description });
          },

          /** Lets the sessions started under this one read and add to a scratchpad, or stops them. */
          share(name, shared) {
            return this.__call({ op: 'share', name: String(name), shared: shared === undefined ? true : !!shared });
          },

          /** Where a piece of text appears across the session's scratchpads. */
          search(query) {
            return this.__call({ op: 'search', query: String(query) });
          },

          /** Removes a scratchpad. */
          remove(name) {
            return this.__call({ op: 'delete', name: String(name) });
          },
        },
    """.trimIndent()
}

/**
 * Which of this installation's things a script call belongs to, for the log.
 *
 * A line saying `isFirstSlackMessage: no thread` is the beginning of a question
 * rather than an answer: on a server running many workflows at once the next
 * thing anybody asks is *which run*, and matching on the clock is what this
 * exists to save. Everything here is optional because not every caller has it —
 * a function being test-run from the editor belongs to no execution, and a
 * webhook's authenticator to no workflow — and what is absent is left out
 * rather than printed as a question mark, so a line carries only what is true.
 */
data class ScriptOrigin(
    val functionId: Long? = null,
    val workflowId: Long? = null,
    val executionId: Long? = null,
) {

    /** `[workspace 9 function 448 execution 2682]`, with the workspace the run's. */
    fun said(workspace: Long?): String {
        val parts = buildList {
            workspace?.let { add("workspace $it") }
            functionId?.let { add("function $it") }
            workflowId?.let { add("workflow $it") }
            executionId?.let { add("execution $it") }
        }
        return if (parts.isEmpty()) "[script]" else parts.joinToString(" ", "[", "]")
    }
}
