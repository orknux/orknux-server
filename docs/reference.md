# Orknux reference

How Orknux is run, built, tested and put together, and why each part works the
way it does. The front page is the [README](../README.md); the manual for people
using the product is at [orknux.io/docs](https://orknux.io/docs).

A Kotlin/Spring Boot GraphQL API over Postgres or SQLite, signed in against a
directory or an OIDC provider. One deployable, built from modules that cannot
reach into each other:

```
orknux-ui ──▶ app ──┬──▶ connection ──▶ Slack, SMTP, HTTP endpoints
                    └──▶ execution  ──▶ Temporal
```

| module               | owns                                                         |
|----------------------|--------------------------------------------------------------|
| `app`                | Workspaces, workflow definitions, agents, sign-in, the issue tracker, the audit log, and the GraphQL API the browser talks to |
| `modules/connection` | Connections, MCP servers, LLM providers, and every credential |
| `modules/execution`  | Runs: the engine, the Temporal worker, and what each run did  |

The modules are separate Maven artifacts, so the compiler enforces the boundary:
neither may depend on `app`. Where one needs something the app owns, it declares
an interface and the app implements it — `WorkspaceDirectory` for the workspaces a backfill
reaches, `WorkflowGraphSource` for the graph a run is given. That is also the
seam to pull on if one of them ever has to become its own service.

[orknux-ui](https://github.com/orknux/orknux-ui) is the React front
end, and talks only to this service. Its bundle is built into the server's jar
and served by the server itself, so the published image is the whole product on
one port.

## Running

Two things go by that name here, and neither is a smaller version of the other.

### To run Orknux

One file, the published images, nothing built from source. It brings up the
server, the interface, Postgres, a directory to sign in against and Temporal:

```
curl -O https://raw.githubusercontent.com/michjak-szymanski/orknux-server/main/deploy/compose.yaml
export ORKNUX_SECRET_KEY="$(openssl rand -base64 32)"
docker compose up -d                 # http://localhost:8080, sign in as alice / password
```

[deploy/README.md](../deploy/README.md) is the whole of it: what each service is
for and whether it is genuinely required, which image tags to pin to, where the
data lives, and what to change before it is anything more than a demonstration.
Read the part about `ORKNUX_SECRET_KEY` before you save a credential rather than
after.

The same deployment is written as Kubernetes objects in
[deploy/kubernetes/](../deploy/kubernetes/) — one manifest, the same four services
and the same images. [Its README](../deploy/kubernetes/README.md) covers only what
differs there: the secret key as a Secret the manifest deliberately does not
carry, probes that can ask for a URL because kubelet is the one asking, why the
server is one replica, and what an Ingress in front of it has to be told.

### To look at Orknux

One container, no file to copy and nothing to configure. The interface, the
server and a SQLite file, with a key and an administrator generated on the first
start and the password printed in the log:

```
docker run -d --name orknux -p 8080:8080 -v orknux-data:/var/lib/orknux orknux/orknux-one
docker logs orknux                   # http://localhost:8080, and the password to use
```

**It is not a deployment.** There is no Temporal, so a run is not durable, is not
retried and does not resume; a wait longer than five minutes fails by design;
there is no directory and no OIDC; and SQLite means one writer, one process and
one machine. [DOCKERHUB-ONE.md](../DOCKERHUB-ONE.md) is the full list, and
[deploy/README.md](../deploy/README.md) says where the line between this and a
deployment is. It is built from [Dockerfile.one](../Dockerfile.one), which builds
the same jar as this repository's `Dockerfile`, interface included, and adds
SQLite and a first start that invents what it is not given.

### To work on Orknux

The compose file at the root of this repository is a different one. It brings up
only the dependencies, because the server itself is expected to be running from
Maven on the host, and it publishes their ports so that it can:

```
docker compose up -d                 # postgres, openldap and temporal
./mvnw spring-boot:run -pl app -am   # http://localhost:8080
```

The first build has to be online. `-am` is what builds the modules alongside
the app: without it they are resolved from the local repository instead, so a
change in one of them is invisible until something installs it — and the build
fails on a symbol that is plainly there in the source.
Temporal's own UI is on http://localhost:8233, for looking at a run that went
wrong.

**`ORKNUX_SECRET_KEY` has to be in the environment it is started in** — 32 bytes,
base64, from `openssl rand -base64 32`, and the same one every time or the
credentials already stored cannot be read. There is deliberately no default. It
is read on first use rather than at startup, so a server without it starts
perfectly, reports itself healthy, and fails the first time anything reads or
writes a credential; the Doctor page under Admin is what says so before somebody
trips over it.

### The front end

That serves the API. The app you sign in to is
[orknux-ui](https://github.com/michjak-szymanski/orknux-ui), its own repository,
carried here as a submodule so a clone pins the front end this server was
built against:

```
git clone --recurse-submodules https://github.com/michjak-szymanski/orknux-server
cd orknux-ui
docker compose up dev             # http://localhost:5173
```

An existing clone that predates it wants `git submodule update --init`. The
submodule tracks `main`, so `git submodule update --remote orknux-ui` moves the
pin forward, and the move is a commit here like any other.

Node is not needed on the machine — the toolchain runs in the container. The dev
server proxies `/api` and `/graphql` to this service on 8080 (override with
`ORKNUX_SERVER_URL`), so the browser stays on one origin and the session cookie
is first-party. Open http://localhost:5173 and sign in with a directory user
from the table below; going to 8080 directly gets you the API, not the app.
`spring-boot:run` builds the jar without `-Pwith-ui`, so it serves no interface;
the images build with it, after `npm run build` in the submodule, and serve the
bundle from the jar on the same port as the API.

### Checking the image

```
scripts/verify-image.sh           # builds it, starts it, asserts it works
scripts/verify-one-image.sh       # the same for orknux-one, started with nothing
```

The suite says the code behaves; this says the artefact runs. It builds the
image, brings it up against a real Postgres, and checks that it boots and
serves, that Flyway migrated, that anonymous callers are refused, that the
interface is served from the jar — the page, its hashed assets, a deep link —
to somebody not yet signed in, that it runs
as `orknux` rather than root, that the JVM is PID 1, and that `docker stop`
reaches it rather than killing it. CI runs it between the suite and the publish,
so nothing reaches the registry unstarted.

It starts the image with `ORKNUX_TEMPORAL_ENABLED=false`, because whether a
separate service is reachable is not a property of this image. Worth knowing
while reading a green run: with the default configuration the application
**refuses to start** when Temporal is not up, which is deliberate — so a
deployment brought up before its Temporal restarts until that service answers.

`verify-one-image.sh` asks a different set of questions of `orknux-one`, because
that image's claim is that it needs nothing: it is started with no environment
and no configuration at all, and the script then checks that it generated an
encryption key and kept it, that the administrator it made up and printed can
actually sign in, that a signed-in call reads and writes, and that a restart is
the same installation rather than a new one — same key, same account, same data.
That last one is the failure worth a test: a second start that generated a second
key would boot, look healthy, and make every stored credential unreadable.

Flyway migrates the schema on start; JPA runs with `ddl-auto: validate`, so the
migrations are the only thing that changes the database. One process means one
database and one migration history, in
`app/src/main/resources/db/migration/postgresql`. **The database** below says what
the other one is.

Sign in with a directory user from `docker/ldap/bootstrap.ldif`: 

| user    | password   | groups                          |
|---------|------------|---------------------------------|
| `alice` | `password` | `admins`, `users`               |
| `bob`   | `password` | `users`, `backend`              |

These are development fixtures. The LDAP admin is `cn=admin,dc=orknux,dc=io` /
`admin`, and Postgres is `orknux` / `orknux`.

## The database

Postgres or SQLite, chosen by the connection URL and nothing else:

```
ORKNUX_DB_URL=jdbc:postgresql://localhost:5432/orknux     # a server
ORKNUX_DB_URL=jdbc:sqlite:/var/lib/orknux/orknux.db       # a file
```

Everything downstream follows from that one line - the driver, the Hibernate
dialect, and which migrations Flyway reads. Under SQLite the username and
password are ignored, since a file has nobody to authenticate to.

**Postgres is what a deployment should use.** It takes more than one writer, it
is what the tests run against by default, and it is where any behaviour under
load has actually been watched. SQLite is there for the installation of one or a
few: a single file, nothing else to run, nothing to back up but that file.

The schema is Flyway's either way, and JPA runs with `ddl-auto: validate`, so
migrations are the only thing that ever changes it. The two are not two spellings
of one history. Postgres has every migration since the first release, under
`db/migration/postgresql`. SQLite has a single baseline saying what they all add
up to, under `db/migration/sqlite`, because a third of the history is `ALTER`
statements SQLite has no equivalent for and there is no SQLite installation old
enough to need replaying onto. **A change to the schema has to be written twice**
- a numbered migration for Postgres, the same change folded into the baseline for
SQLite - and `SqliteSchemaTest` is what notices when only one of them was, with
`SqliteCheckConstraintTest` covering the `CHECK` constraints that schema
validation looks straight through.

### What is different on SQLite

Everything the test suite covers works: signing in, workspaces, issues, agents,
workflows, executions, chat and its history, the MCP endpoint, attachments,
sessions, password resets and proxy rules.
The same suite runs against both, switched by a property rather than written
twice — **Tests** below says what that run is worth at the moment. What differs
is underneath.

**One writer at a time.** This is the whole of it, and everything below is a
consequence. SQLite takes a single write lock for the database, so two requests
that both write are serialised rather than run together. WAL journalling is
turned on so readers are not blocked by a writer, connections wait up to thirty
seconds for their turn rather than failing, and transactions take the write lock
when they open rather than discovering they need it later - without that last
one, a transaction that read before it wrote fails immediately and is not
retried. It is quick enough for a handful of people and it is not a database to
run a busy installation on.

**One machine.** The file is the installation. Two instances of the server
pointed at one file over a network share will corrupt it - WAL does not work
across a network filesystem - so SQLite means exactly one process, and with it no
rolling restart and no second node.

**No time zones.** SQLite has no zoned timestamp type, so a moment is stored as a
moment and read back in the server's own zone. Instants are preserved and
compare correctly; the original offset is not kept. Nothing in the interface
shows an offset, so this is invisible until something outside reads the file.

**Foreign keys are on because this turns them on.** SQLite has them off by
default per connection, which would make every `ON DELETE CASCADE` in the schema
a comment.

**The scheduler needs telling about it.** db-scheduler ships a dialect for every
database it supports and none for SQLite; left alone it writes an `OFFSET ...
FETCH FIRST` clause SQLite refuses, fails every poll and fires no schedule ever.
`SqliteJdbcCustomization` is what makes it work.

**Sessions join the caller's transaction.** Spring Session would keep its own,
independent of whatever asked - correct on Postgres, and on SQLite a deadlock
against the request that called it. So on SQLite a session write rolls back with
the request that made it.

**Backups are a file copy, and only when nothing is writing.** There is no
`pg_dump` equivalent here; copy the database and its `-wal` file together, or
stop the server first.

## Tests

```
./mvnw test                                  # every module, on Postgres
./mvnw test -Dtest=IntegrationAPITest        # one class
./mvnw test -Dorknux.test.database=sqlite    # the same suite, on SQLite
```

The tests are `@SpringBootTest` against **their own Postgres**, started as a
container for the run and thrown away with it, so a suite cannot touch the
database you are developing against. The fixtures clear the tables they use, and
`deleteAll()` cannot tell whose rows are whose — pointed at the development
database it takes the workspaces, models and chat history you were looking at.
`TestDatabase` starts the container before any Spring context exists; Docker has
to be running, LDAP still comes from compose.

`-Dorknux.test.database=sqlite` runs the same tests against a SQLite file in
`app/target` instead, and needs no Docker. It is a switch rather than a second
suite on purpose: a suite that only ever exercises one database will not notice
the day the other stops working.

**CI runs both, in parallel and both blocking**, so neither engine can go red
without somebody being told. That is new: for a long time CI ran Postgres only,
and SQLite — the engine `orknux-one` ships with, so the one most installations
run — went red twice without anybody noticing. Both are green now, which means a
failure on SQLite and not on Postgres is a real difference between the engines
and is worth reading rather than re-running.

They run with `orknux.temporal.enabled=false`, so a workflow runs on the calling
thread and no Temporal server is needed; the Temporal path has its own test,
which brings up an in-process environment. `orknux.model.check.enabled=false` and
`orknux.connection.check.enabled=false` keep the sweeps from calling anything
while a suite runs, and a fixed `orknux.security.secret-key` is set in the build
so the credentials a test stores can be read back — the test database is thrown
away, and a real key has no business in a build file.

## How it is put together

| package in `app` | what lives there                                                      |
|------------------|------------------------------------------------------------------------|
| `security`       | Session endpoint, roles, workspace visibility, and the OIDC configuration |
| `ldap`           | Bind authentication and the group-to-authority mapping                 |
| `user`           | Everybody this installation knows, internal and external, their passwords and their access tokens |
| `workspace`           | Workspaces and the audit log every other package writes to                  |
| `workflow`       | Workflow definitions, the editable graph, the publications, and the API over runs |
| `transfer`       | Moving components between installations: the JSON envelope, what it refuses to carry, and the templates an installation keeps |
| `revision`       | What a function, tool, skill or agent was before its last save, the restore that puts one back, and the sweep that ages them out |
| `agent`          | Agents, the MCP servers they may use, the tools they may call and the skills that guide them |
| `integration`    | The integration API over the connection module                         |
| `trigger`        | The trigger catalogue, the listener, and the clock that fires the scheduled ones |
| `action`         | The action catalogue, the workspace's JavaScript functions, and the runtime for an action node |
| `condition`      | The condition catalogue, what decides one, and the condition node |
| `obj`            | The shapes a workspace's workflows pass around, and the node that makes one |
| `variable`       | The workspace's own values and secrets, and how a function is handed them |
| `chat`           | Chats, and the Spring AI conversation each one is |
| `attachment`     | Files a chat or an issue carries, where the bytes go, and the installation switches over both |
| `issue`          | The workspace's issue tracker: issues, comments, mentions, and the feed a bell and an assistant read |
| `memory`         | Memory catalogs, the notes in them, and the tool an agent reads them through |
| `model`          | The API over the workspace's LLM providers, the models reached through them, and what they were used for |
| `llm`            | LLM sessions: a conversation an agent keeps across the runs that share its key, the transcript of what was said and called, and how much of it a turn carries back |
| `mcp`            | The MCP endpoint this server serves, and the tools an outside assistant calls through it |
| `mail`           | The installation's own relay, and the one thing it sends: a password reset link |
| `database`       | What SQLite needs and Postgres does not - the dialect, the pragmas, and the SQL the scheduler ships no dialect for |
| `plugin`         | Plugins loaded into the installation, the functions they declare, and the JavaScript they were granted |
| `library`        | Libraries loaded into the installation, what each exports, and which functions and tools import it |
| `monitoring`     | The health of the service and everything it needs to be up             |
| `admin`          | The Doctor: whether this installation is configured correctly, which is not the same question as whether it is up |

The GraphQL schema is `app/src/main/resources/graphql/schema.graphqls`;
controllers are `@Controller` classes with `@QueryMapping` / `@MutationMapping`.

### Rate limits

Two counters, both in memory, both forgotten on a restart, and neither of them locks anybody out: a success clears the record and so does going quiet. The defaults are right for almost every installation, which is why they are here rather than in the image description.

| Variable | What it does | Default |
| --- | --- | --- |
| `ORKNUX_SIGN_IN_PER_USERNAME` | Tries against one username that cost nothing; the next one waits. | `5` |
| `ORKNUX_SIGN_IN_PER_ADDRESS` | Tries from one address that cost nothing. Higher, since an office behind one router is one address. | `20` |
| `ORKNUX_SIGN_IN_FIRST_WAIT` | The pause on the first failure past the allowance. | `2s` |
| `ORKNUX_SIGN_IN_LONGEST_WAIT` | Where the doubling stops. | `5m` |
| `ORKNUX_SIGN_IN_FORGET_AFTER` | How long a quiet username or address is remembered for. | `15m` |
| `ORKNUX_PASSWORD_RESET_EXPIRY` | How long a mailed link works for. | `1h` |
| `ORKNUX_PASSWORD_RESET_PER_EMAIL` | Requests about one address that cost nothing; the next one waits. | `3` |
| `ORKNUX_PASSWORD_RESET_PER_ADDRESS` | Requests from one caller that cost nothing. Higher, for the same reason. | `20` |
| `ORKNUX_PASSWORD_RESET_FIRST_WAIT` | The pause on the first request past the allowance; it doubles after that. | `2s` |
| `ORKNUX_PASSWORD_RESET_LONGEST_WAIT` | Where that doubling stops. | `5m` |
| `ORKNUX_PASSWORD_RESET_FORGET_AFTER` | How long a quiet address is remembered for. Counted separately from sign-in. | `15m` |

`ORKNUX_REVISION_RETENTION_DAYS` (14), `ORKNUX_REVISION_SWEEP_ENABLED` (true) and `ORKNUX_REVISION_SWEEP_INTERVAL` (6h) govern how much of a component's history is kept. All three are on **Admin -> Settings** as well, and once set there that is what holds.

### More settings

Read on start. Most are also a setting an administrator can change on the
screen, where the screen's value wins, and then these are the defaults a fresh
installation starts from.

| Variable | What it sets | Default |
|---|---|---|
| `ORKNUX_CHAT_RUN_COMMANDS` | Whether a chat answer's shell blocks carry Run, which runs the command on this server's machine for an administrator. Where a fresh installation starts; Admin -> Settings holds what it is now. The desktop app sets it `true`. | `false` |
| `ORKNUX_CHAT_MAX_ROUNDS` | Tool rounds one chat answer may take. | `5000` |
| `ORKNUX_CHAT_MAX_SUBAGENTS` | Other agents one conversation may ask. | `25` |
| `ORKNUX_CHAT_TOOLS_NAMED_IN_SEARCH` | Findable tools `tool_find` names outright. | `40` |
| `ORKNUX_MUSIC_SOUNDFONT` | A SoundFont (`.sf2`) `midi_render` plays MIDI with: an absolute path on this machine, on a volume in a container. Read on every render. Empty uses the JDK's built-in bank, which is small and sounds it - a General MIDI SoundFont such as FluidR3_GM or GeneralUser GS is the difference between a demo and music. | empty |
| `ORKNUX_CHAT_COMPLETION_CONTEXT_TURNS` | Latest chat messages a sentence completion is shown. | `6` |
| `ORKNUX_CHAT_COMPLETION_MAX_TOKENS` | The most tokens one sentence completion may be. | `64` |
| `ORKNUX_CHAT_COMPLETION_TIMEOUT_MILLIS` | How long a sentence completion may take before it is dropped. | `4000` |
| `ORKNUX_CHAT_COMPLETION_PAUSE_MILLIS` | The pause in typing before a sentence completion is asked for. | `300` |
| `ORKNUX_CHAT_REPLY_SUGGESTIONS` | Replies suggested under a chat's latest answer; 0 suggests none. | `3` |
| `ORKNUX_CHAT_REPLY_SUGGESTIONS_MAX_TOKENS` | The most tokens an answer's suggested replies together may be. | `150` |
| `ORKNUX_CHAT_REPLY_SUGGESTIONS_TIMEOUT_MILLIS` | How long suggested replies may take before they are dropped. | `8000` |
| `ORKNUX_CHAT_VIDEO_MAX_MB` | The largest video, in MB, a chat message may send to a model that takes video; a larger one is refused before the model is asked. | `20` |
| `ORKNUX_ATTACHMENTS_MAX_FILE_SIZE_MB` | The largest file any upload may be, in MB (1 or more) - a chat's, an issue's, the Artifacts page's, a research's, a picture or document imported. A larger one is refused with its size, the limit and where it is raised. Where a fresh installation starts; Admin -> Settings -> Attachments holds what it is now. The desktop app sets it `500`. | `25` |
| `ORKNUX_UPLOAD_MAX_FILE_SIZE` | Spring's multipart cap on one file, fixed at start-up. Kept above the largest upload, because what it refuses Tomcat refuses before any code runs, and a browser reports that as "Failed to fetch". `-1` is no cap. | `-1` |
| `ORKNUX_UPLOAD_MAX_REQUEST_SIZE` | Spring's cap on one whole upload request; the interface sends one file per request. | `-1` |
| `ORKNUX_REDDIT_TOKEN_URL` | Where a Reddit connection asks Reddit for a token, with its app's client id and secret - its Test. | `https://www.reddit.com/api/v1/access_token` |
| `ORKNUX_REDDIT_API_URL` | Where a Reddit connection's API calls go with that token. | `https://oauth.reddit.com` |
| `ORKNUX_TEAMS_LOGIN_URL` | Where a Microsoft Teams bot connection asks its tenant for a token, with its app id and client secret - for its Test and for every answer it posts. | `https://login.microsoftonline.com` |
| `ORKNUX_CHROME_INSTALL_URL` | The link a person is given to install the Orknux extension for Chrome - in the corner and by an agent that finds no browser connected. Empty asks orknux.ai for its current link (the Chrome Web Store listing) at most hourly, falling back to `https://orknux.ai/install/chrome`; set, it is used as it is and nothing is asked - an internal store, a managed Chrome policy. | *empty* |
| `ORKNUX_SEARCH_TAVILY_URL` | Where a Tavily search is sent - its public API unless a gateway stands in front of it. The workspace's key goes with it. | `https://api.tavily.com/search` |
| `ORKNUX_FEED_HASHTAG_SERVER` | The Mastodon server whose public hashtag search a Pixelfed hashtag field also asks, since Pixelfed searches only for its members; empty asks nowhere. | `https://mastodon.social` |
| `ORKNUX_SEARCH_BRAVE_URL` | Where Brave's search API is asked, `/web/search`, `/news/search` and `/images/search` beneath it. | `https://api.search.brave.com/res/v1` |
| `ORKNUX_GRAMMAR_SERVER_URL` | A LanguageTool server the document editor's grammar check sends its text to, such as `http://languagetool:8010`; empty checks with the LanguageTool library inside the server, loading a language the first time it is checked. Admin Settings can set it too. | empty |
| `ORKNUX_CHAT_TITLE_SECONDS` | How long the workspace's companion model has to name a chat before the chat's own model is asked, in seconds. Admin -> Settings overrides it. | `30` |
| `ORKNUX_COMMAND_MARKER` | What marks a skill command in a message. | `!` |
| `ORKNUX_LDAP_GROUP_SEARCH_SUBTREE` | Search for groups below the group base too. | `false` |
| `ORKNUX_MODEL_CHECK_INITIAL_DELAY` | How long after start the first provider check waits. | `30s` |
| `ORKNUX_CONNECTION_CHECK_INITIAL_DELAY` | How long after start the first connection check waits. | `30s` |
| `ORKNUX_SCHEDULER_THREADS` | How many due schedules may be started at once. | `4` |
| `ORKNUX_REVISION_SWEEP_INTERVAL` | How often replaced versions past their retention are swept. | `6h` |
| `ORKNUX_DIAGRAM_PICTURES_INTERNAL` | Whether a diagram's picture from a web address on this machine or its own network is fetched for its exports; Admin -> Settings overrides. Link-local addresses (169.254.x.x, a cloud's metadata service) never are. | `true` |
| `ORKNUX_REVISION_SWEEP_ENABLED` | `false` keeps every replaced version for ever. | `true` |
| `ORKNUX_SCHEDULER_POLLING_INTERVAL` | How often the scheduler looks for due work. | `10s` |
| `ORKNUX_SESSIONS_ACTIVE_WINDOW_SECONDS` | How recent a session's last line is to count as active. | `60` |
| `ORKNUX_SESSIONS_DUE_SWEEP` | How often a reminder that came due after its agent finished is delivered. | `1s` |
| `ORKNUX_TASK_SWEEP_ENABLED` | Whether stuck tasks are picked up again. | `true` |
| `ORKNUX_TASK_SWEEP_INITIAL_DELAY` | How long after start the first sweep runs. | `1m` |
| `ORKNUX_WATCHER_MAX_SECONDS` | The longest a watcher may run. Admin -> Settings overrides it. | `604800` (a week) |
| `ORKNUX_WATCHER_MIN_INTERVAL_SECONDS` | The shortest interval between a watcher's checks. Admin -> Settings overrides it. | `15` |
| `ORKNUX_WATCHER_MAX_PER_AGENT` | How many watchers one agent may have running; `0` switches them off. Admin -> Settings overrides it. | `10` |
| `ORKNUX_WATCHER_MIN_AGENT_CHECK_SECONDS` | The shortest interval at which a watcher may wake its agent to look at the result itself; each look is a model turn. Admin -> Settings overrides it. | `300` |
| `ORKNUX_WATCHER_LOOK_INITIAL_SECONDS` | Where the agent gave no agent check, its own looks back off exponentially: this is the wait before the first. Admin -> Settings overrides all three. | `300` |
| `ORKNUX_WATCHER_LOOK_MULTIPLIER` | Each wait after that is the last one times this, from 1 (a fixed interval) to 10. | `2` |
| `ORKNUX_WATCHER_LOOK_MAX_SECONDS` | The longest a wait grows to. | `86400` |
| `ORKNUX_SCHEDULE_MIN_INTERVAL_SECONDS` | The shortest a schedule an agent sets may come round, by interval or by cron; each run is a model turn. Admin -> Settings overrides it. | `300` |
| `ORKNUX_SCHEDULE_MAX_PER_AGENT` | How many schedules one agent may have running; `0` switches them off. Admin -> Settings overrides it. | `10` |
| `ORKNUX_CONTENT_SECURITY_POLICY` | The whole Content-Security-Policy the interface is served with; empty is the built-in one, which loads only `https:` pictures, and `https:` audio for podcasts, from another origin. Set `img-src 'self' data: blob:` in yours to stop a model's answer fetching an image it names. | *empty* |
| `ORKNUX_HTTP_COMPRESSION` | Whether JSON answers and pages are sent gzip-compressed to a browser that accepts it. Server-sent events never are. `false` where a proxy in front already compresses. The interface's scripts are compressed when the image is built, either way. | `true` |
| `ORKNUX_LOG_MAX_FILE_SIZE` | When the log file rolls; only read when a file is written. | `10MB` |
| `ORKNUX_LOG_MAX_HISTORY` | How many rolled log files are kept. | `14` |
| `ORKNUX_LOG_TOTAL_SIZE_CAP` | The ceiling on all of them together. | `1GB` |

### The numbers the server behaves by

Each is a box on **Admin -> Settings**, where an administrator's choice wins;
the variable is where a fresh installation starts. Out of the range the screen
allows, the variable is ignored and the default applies.

| Variable | What it sets | Default |
|---|---|---|
| `ORKNUX_TUNING_MODEL_RETRY_AFTER_LONGEST_SECONDS` | The longest Retry-After a model call waits out, in seconds. | `120` |
| `ORKNUX_TUNING_MODEL_RETRY_AFTER_ATTEMPTS` | How many Retry-Afters one model call waits out, in times. | `2` |
| `ORKNUX_TUNING_MODEL_THROTTLE_LONGEST_DELAY_SECONDS` | The longest a throttled model call is held, in seconds. | `60` |
| `ORKNUX_TUNING_MODEL_IMAGE_FETCH_SECONDS` | How long fetching a drawn picture may take, in seconds. | `60` |
| `ORKNUX_TUNING_MODEL_SPEED_CALLS` | How many recent calls a model's speed is averaged over, in items. | `50` |
| `ORKNUX_TUNING_MODEL_SPEED_POINTS` | How many points a model's speed chart draws, in items. | `1000` |
| `ORKNUX_TUNING_AGENT_WAIT_DEFAULT_SECONDS` | How long agent_wait waits when not told, in seconds. | `30` |
| `ORKNUX_TUNING_AGENT_TEMPORARY_PER_CONVERSATION` | How many agents one conversation may create with agent_create, in items. | `5` |
| `ORKNUX_TUNING_AGENT_TEMPORARY_IDLE_HOURS` | How long a temporary agent outlives a quiet conversation, in hours. | `24` |
| `ORKNUX_TUNING_GOAL_ITERATIONS_DEFAULT` | How many turns a goal gets when not told, in times. | `5` |
| `ORKNUX_TUNING_GOAL_ITERATIONS_MOST` | The most turns one goal may take, in times. | `20` |
| `ORKNUX_TUNING_GOAL_REVIEW_CHARS` | How much of a goal's work its reviewer reads, in characters. | `20000` |
| `ORKNUX_TUNING_EMBEDDED_SKILLS_CHARACTERS` | How much of the skills marked Embedded one agent's system turn holds, in characters. | `20000` |
| `ORKNUX_TUNING_GROUP_CHAT_AGENT_REPLIES` | How many times agents in a group chat may answer each other, in times. | `3` |
| `ORKNUX_TUNING_GROUP_CHAT_ACK_SECONDS` | How long an agent works in a group chat before it is said to be on it, in seconds; `0` says nothing. | `0` |
| `ORKNUX_TUNING_GROUP_CHAT_CONTEXT_MESSAGES` | How much of a group chat an agent reads, in items. | `60` |
| `ORKNUX_TUNING_GROUP_CHAT_FOLLOW_WAITING` | How far a page following a group chat may fall behind, in items. | `5000` |
| `ORKNUX_TUNING_AGENT_WAIT_LONGEST_SECONDS` | The longest agent_wait may wait, in seconds. | `300` |
| `ORKNUX_TUNING_AGENT_ANSWER_DATED_AFTER_SECONDS` | How old an asked agent's answer is before it says when it was asked, in seconds. | `120` |
| `ORKNUX_TUNING_TOOLS_LOADED_AT_ONCE` | How many findable tools one search loads, in items. | `20` |
| `ORKNUX_TUNING_ADMIN_WORKSPACE_ROWS_DEFAULT` | How many rows an admin workspace's read answers when not told, in items. | `20` |
| `ORKNUX_TUNING_ADMIN_WORKSPACE_PAGE_ROWS_DEFAULT` | How many rows an admin page read answers when not told, in items. | `50` |
| `ORKNUX_TUNING_ADMIN_WORKSPACE_ROWS_MOST` | The most rows one admin workspace read answers, in items. | `100` |
| `ORKNUX_TUNING_SESSION_FLAGS_MOST` | The most flags one conversation may hold open, in items. | `10` |
| `ORKNUX_TUNING_SESSION_TRANSCRIPT_COPY_CHARACTERS` | How much of a transcript Copy to clipboard copies, in characters. | `20000000` |
| `ORKNUX_TUNING_SESSION_TRANSCRIPT_COPY_FIELD_CHARACTERS` | How much of one tool call or answer Copy to clipboard keeps, in characters. | `4000` |
| `ORKNUX_TUNING_TOOLS_SEARCHES_AT_ONCE` | How many names or searches one tool_find call may carry, in items. | `8` |
| `ORKNUX_TUNING_TOOL_RESULT_WINDOW_PERCENT` | How much of the model's window one tool result may take, in percent. | `10` |
| `ORKNUX_TUNING_TURN_WINDOW_CHARS_PER_TOKEN` | How many characters a token is counted as against the window, in characters. | `1` |
| `ORKNUX_TUNING_TURN_WINDOW_RESERVE_PERCENT` | How much of the model's window a shrunk turn leaves free, in percent. | `25` |
| `ORKNUX_TUNING_SCRATCHPAD_PADS` | How many scratchpads one session may open, in items. | `50` |
| `ORKNUX_TUNING_SHEET_ROWS_MOST` | How many rows one read of a CSV or a workbook answers, in items. | `200` |
| `ORKNUX_TUNING_SHEET_ANSWER_CHARACTERS` | How much of a sheet one read hands a model, in characters. | `60000` |
| `ORKNUX_TUNING_SHEET_UNPACKED_MB` | The most one part of a workbook may unpack to, in MB. | `100` |
| `ORKNUX_TUNING_XML_MATCHES_MOST` | How many matches one XML or SVG question lists, in items. | `50` |
| `ORKNUX_TUNING_LARGE_FILES_HEAP_PERCENT` | Large files' share of the heap, in percent. | `30` |
| `ORKNUX_TUNING_SCRIPT_TIMEOUT_MILLIS` | How long a function or tool may run, in ms. Starts from `ORKNUX_SCRIPT_TIMEOUT_MILLIS`. | `30000` |
| `ORKNUX_TUNING_SCRIPT_STATEMENT_LIMIT` | How many statements a function or tool may execute. Starts from `ORKNUX_SCRIPT_STATEMENT_LIMIT`. | `5000000` |
| `ORKNUX_TUNING_PLUGIN_STATEMENT_LIMIT` | How many statements a plugin call may execute. Starts from `ORKNUX_PLUGIN_STATEMENT_LIMIT`. | `10000000` |
| `ORKNUX_TUNING_LARGE_FILES_WAIT_SECONDS` | How long a large file waits for room in memory, in seconds. | `30` |
| `ORKNUX_TUNING_ZIP_MB` | ZIP archives: the most their files may come to, in MB. | `25` |
| `ORKNUX_TUNING_MEMORY_IMPORT_MB` | Memory imports: the most a file may hold, in MB. | `25` |
| `ORKNUX_TUNING_SKILL_IMPORT_MB` | Skill imports: the most a file may hold, in MB. | `25` |
| `ORKNUX_TUNING_ZIP_FILES_MOST` | ZIP archives: how many files one may hold, in items. | `50` |
| `ORKNUX_TUNING_SQLITE_ROWS_MOST` | How many rows one SQLite query answers, in items. | `100` |
| `ORKNUX_TUNING_SQLITE_ANSWER_CHARACTERS` | How much of a SQLite query's result one answer hands a model, in characters. | `60000` |
| `ORKNUX_TUNING_SQLITE_VALUE_CHARACTERS` | How much of one long value a SQLite query shows, in characters. | `500` |
| `ORKNUX_TUNING_SQLITE_QUERY_SECONDS` | How long one SQLite query may run, in seconds. | `30` |
| `ORKNUX_TUNING_XML_FILE_MB` | The largest XML or SVG file an agent may query or measure, in MB. | `20` |
| `ORKNUX_TUNING_XML_ATTRIBUTE_CHARACTERS` | How much of a long attribute or text an XML query shows, in characters. | `200` |
| `ORKNUX_TUNING_SVG_GROUP_GAP_PERCENT` | How close SVG shapes must be to be grouped, when the agent gives no gap, in percent. | `100` |
| `ORKNUX_TUNING_PDF_SNIPPET_CHARACTERS` | How much text around each PDF search match is shown, in characters. | `200` |
| `ORKNUX_TUNING_PDF_MATCHES_MOST` | How many matches one PDF search lists, in items. | `20` |
| `ORKNUX_TUNING_PDF_READ_CHARACTERS` | How much text one PDF read answers, in characters. | `200000` |
| `ORKNUX_TUNING_PDF_TEXT_DOCUMENTS` | How many PDFs' text is kept for searching again, in items. | `16` |
| `ORKNUX_TUNING_PDF_LONG_PAGES` | Pages from which an attached PDF is read a part at a time, in items. | `20` |
| `ORKNUX_TUNING_PDF_STEP_PAGES` | Pages in one part of a long attached PDF, in items. | `5` |
| `ORKNUX_TUNING_REGEX_MATCH_SECONDS` | How long one regular expression somebody wrote may take to match, in seconds. | `2` |
| `ORKNUX_TUNING_WATCHER_MATCH_CHARACTERS` | The longest result a watcher's regular expression is held against, in characters. | `1000000` |
| `ORKNUX_TUNING_WATCHER_RESULT_CHARACTERS` | How much of a watcher's result is kept and shown to its agent, in characters. | `10000` |
| `ORKNUX_TUNING_CODE_RUN_SECONDS` | How long a program an agent runs with code_run may take, in seconds. | `300` |
| `ORKNUX_TUNING_CODE_RUN_STATEMENTS` | How many statements a program an agent runs with code_run may execute, in millions; 0 is no count, and the time limit stops it. | `0` |
| `ORKNUX_TUNING_CODE_RUN_TOOL_CALLS` | How many of its tools one code_run program may call. | `500` |
| `ORKNUX_TUNING_HTTP_TIMEOUT_SECONDS` | How long one HTTP request from a tool may take, in seconds. | `30` |
| `ORKNUX_TUNING_HTTP_BODY_CHARACTERS` | How much of an HTTP answer a tool hands a model, in characters. | `200000` |
| `ORKNUX_TUNING_HTTP_DOWNLOAD_MB` | The largest file a tool may download, in MB. | `5` |
| `ORKNUX_TUNING_PICTURE_URL_MB` | The largest picture an agent may fetch from an address to look at, in MB. | `5` |
| `ORKNUX_TUNING_SEARCH_RESULTS_MOST` | The most results one web search may ask for, in items. | `20` |
| `ORKNUX_TUNING_SEARCH_TIMEOUT_SECONDS` | How long one web search may take, in seconds. | `20` |
| `ORKNUX_TUNING_SCRIPT_LOG_LINES` | How many lines one function call may log back, in lines. | `500` |
| `ORKNUX_TUNING_COMMAND_TIMEOUT_SECONDS` | How long a command run from the chat may take, in seconds. | `600` |
| `ORKNUX_TUNING_COMMAND_OUTPUT_CHARACTERS` | How much of a command's output is kept, in characters. | `200000` |
| `ORKNUX_TUNING_PICTURES_PER_RUN` | How many pictures one workflow run or task may draw, in items. | `20` |
| `ORKNUX_TUNING_SPEECHES_PER_RUN` | How many times one workflow run may speak, in items. | `20` |
| `ORKNUX_TUNING_SPEECH_SPEED_PERCENT` | How fast answers are read aloud, in percent. | `100` |
| `ORKNUX_TUNING_CHAT_AUDIO_MAX_MB` | The largest sound a chat message may send to a model, in MB. | `20` |
| `ORKNUX_TUNING_MIDI_READ_NOTES` | How many notes midi_read lists from one file, in items. | `2000` |
| `ORKNUX_TUNING_MIDI_RENDER_LONGEST_SECONDS` | The longest piece midi_render turns into sound, in seconds. | `300` |
| `ORKNUX_TUNING_MIDI_RENDER_SAMPLE_RATE` | The sample rate midi_render synthesises at, in Hz. | `44100` |
| `ORKNUX_TUNING_MIDI_RENDER_MP3_KBITS` | The bitrate of an MP3 midi_render encodes, in kbit/s. | `192` |
| `ORKNUX_TUNING_VIDEOS_AT_ONCE` | How many videos are made at once, in items. | `1` |
| `ORKNUX_TUNING_VIDEO_POLL_SECONDS` | How often a video being made is asked about, in seconds. | `5` |
| `ORKNUX_TUNING_VIDEO_LONGEST_MINUTES` | How long one video may take, in minutes. | `120` |
| `ORKNUX_TUNING_VIDEO_MAX_MB` | The largest video kept, in MB. | `200` |
| `ORKNUX_TUNING_VIDEO_UPSCALE_BATCH_FRAMES` | Most frames sent in one upscale call, in items. | `8` |
| `ORKNUX_TUNING_VIDEO_UPSCALE_MAX_PIXELS` | The longest side of an upscaled video, in pixels. | `3840` |
| `ORKNUX_TUNING_VIDEO_EXPORT_GIF_FPS` | Most frames a second in a GIF export, in items. | `15` |
| `ORKNUX_TUNING_VIDEO_EXPORT_GIF_WIDTH` | The widest a GIF export is, in pixels. | `480` |
| `ORKNUX_TUNING_VIDEO_EXPORT_MAX_MB` | The largest video export, in MB. | `200` |
| `ORKNUX_TUNING_VIDEO_EXPORT_SECONDS` | How long one video export may take, in seconds. | `300` |
| `ORKNUX_TUNING_VIDEO_EXPORT_KEPT` | How many video exports are kept to hand out again, in items. | `8` |
| `ORKNUX_TUNING_IMAGES_BRUSH_PIXELS` | How wide the image editor's brush starts, in pixels. | `12` |
| `ORKNUX_TUNING_IMAGES_BRUSH_OPACITY_PERCENT` | How opaque the image editor's brush starts, in percent. | `100` |
| `ORKNUX_TUNING_IMAGES_BRUSH_HARDNESS_PERCENT` | How hard the soft brush's and the eraser's edge starts, in percent. | `50` |
| `ORKNUX_TUNING_IMAGES_MARKER_OPACITY_PERCENT` | How opaque the image editor's marker starts, in percent. | `50` |
| `ORKNUX_TUNING_IMAGES_BLUR_PIXELS` | How strongly the image editor's blur starts, in pixels. | `12` |
| `ORKNUX_TUNING_IMAGES_BLUR_FALLOFF_PIXELS` | How far the image editor's blur fades out inside its selection's edge, in pixels; 0 is a hard edge. | `0` |
| `ORKNUX_TUNING_IMAGES_FEATHER_PIXELS` | How far a Magic edit's edge is feathered, in pixels. | `8` |
| `ORKNUX_TUNING_IMAGES_LAYERS_MOST` | How many layers a picture may keep in the image editor, in items. | `32` |
| `ORKNUX_TUNING_IMAGES_PROGRESS_POLL_SECONDS` | How often a picture being drawn is asked about by a Stable Diffusion WebUI's progress, in seconds. | `2` |
| `ORKNUX_TUNING_IMAGES_ESTIMATE_JOBS` | How many of a model's newest pictures a time left looks at, in items. | `10` |
| `ORKNUX_TUNING_IMAGES_ESTIMATE_LEAST` | How many timed pictures of the same kind a time left needs before one is said, in items. | `3` |
| `ORKNUX_TUNING_WIREFRAME_ELEMENTS_MOST` | How many elements one wireframe may hold, in items. | `2000` |
| `ORKNUX_TUNING_WIREFRAME_HTML_INLINE_CHARACTERS` | How long a wireframe's HTML may be and still be handed to a model, in characters. | `100000` |
| `ORKNUX_TUNING_WIREFRAME_PICTURE_PIXELS` | How wide the picture of a wireframe an agent drew may be, in pixels. | `1600` |
| `ORKNUX_TUNING_DOCUMENT_CHARACTERS_MOST` | How long one document's stored content may be, in characters. | `2000000` |
| `ORKNUX_TUNING_DOCUMENT_MARKDOWN_INLINE_CHARACTERS` | How much of a document's Markdown is handed to a model, in characters. | `100000` |
| `ORKNUX_TUNING_DOCUMENT_MARKS_CARRY_CHARACTERS` | How much rewritten text keeps its colours and highlights, in characters. | `20000` |
| `ORKNUX_TUNING_DOCUMENT_SVG_PIXELS` | How wide an SVG put in a document is drawn, in pixels. | `1600` |
| `ORKNUX_TUNING_DOCUMENT_IMPORT_MB` | How large a file a document imports, in MB. | `25` |
| `ORKNUX_TUNING_DOCUMENT_IMPORT_PICTURES_MOST` | How many pictures one import keeps, in items. | `200` |
| `ORKNUX_TUNING_GRAMMAR_SERVER_TIMEOUT_SECONDS` | How long a configured LanguageTool server has to check a paragraph, in seconds. | `15` |
| `ORKNUX_TUNING_DOCUMENT_IMPORT_TABLE_ROWS_LEAST` | How many rows a table read from a PDF has at least, in items; fewer, and its words come in as paragraphs. | `2` |
| `ORKNUX_TUNING_DOCUMENT_IMPORT_TABLE_COLUMNS_LEAST` | How many columns a table read from a PDF has at least, in items. | `2` |
| `ORKNUX_TUNING_DOCUMENT_IMPORT_TABLE_COLUMN_GAP_PERCENT` | How wide a gap between words in a PDF starts a column of a table with no ruling lines, in percent of their type size. | `150` |
| `ORKNUX_TUNING_DOCUMENT_IMPORT_TABLE_ROWS_FULL_PERCENT` | How many rows of an unruled table in a PDF must have a word in every column, in percent. | `75` |
| `ORKNUX_TUNING_DOCUMENT_IMPORT_TABLE_CELL_CHARACTERS` | How long the cells of an unruled table in a PDF may be on average, in characters; longer reads as columns of prose. | `30` |
| `ORKNUX_TUNING_DOCUMENT_IMPORT_LIST_ITEMS_LEAST` | How many items in a row a list read from a PDF has at least, in items; fewer, and a line opening with a dash or a number stays in its paragraph, unless its lines hang at its words or its bullet is drawn. | `2` |
| `ORKNUX_TUNING_DOCUMENT_COMPLETION_CONTEXT_CHARACTERS` | How much of a document the inline suggestion reads, in characters. | `2000` |
| `ORKNUX_TUNING_EDITOR_CHAT_FILE_CHARACTERS` | How much of the files on one editor chat message a model reads, in characters. | `100000` |
| `ORKNUX_TUNING_DOCUMENT_SELECTION_CHARACTERS` | How much selected text the document editor's Translate sends a model, in characters; a longer selection is refused. | `8000` |
| `ORKNUX_TUNING_DOCUMENT_SELECTION_CONTEXT_CHARACTERS` | How much text either side of a selection Translate sends with it, in characters. | `600` |
| `ORKNUX_TUNING_GRAMMAR_PAUSE_MILLIS` | How long the typing pauses before grammar is checked, in ms. | `800` |
| `ORKNUX_TUNING_GRAMMAR_TEXT_MOST` | How much text one grammar check takes, in characters. | `20000` |
| `ORKNUX_TUNING_DOCUMENT_SEARCH_RESULTS` | How many documents a search answers, in items. | `20` |
| `ORKNUX_TUNING_DOCUMENT_SNIPPET_CHARACTERS` | How much of a document a search shows around a match, in characters. | `160` |
| `ORKNUX_TUNING_DOCUMENT_VERSIONS_KEPT` | How many versions of each document its history keeps, in items; 0 keeps them all. | `50` |
| `ORKNUX_TUNING_DIAGRAM_NOTE_CHARACTERS` | How long a diagram node's notes may be, in characters. | `5000` |
| `ORKNUX_TUNING_DIAGRAM_LABEL_CHARACTERS` | How long a diagram shape's or line's text may be, in characters; a save keeps this much of a longer one. | `5000` |
| `ORKNUX_TUNING_DIAGRAM_SOURCE_CHARACTERS` | How much a diagram's code or Jira shape keeps of what it read, in characters. | `20000` |
| `ORKNUX_TUNING_DIAGRAM_DESCRIPTION_CHARACTERS` | How long a diagram's description may be, in characters. | `2000` |
| `ORKNUX_TUNING_DIAGRAM_ITEMS_MOST` | How many nodes and connections one diagram may hold, in items. | `2000` |
| `ORKNUX_TUNING_DIAGRAM_SEARCH_HITS` | How many hits a diagram search answers with, in items. | `20` |
| `ORKNUX_TUNING_DIAGRAM_NOTES_SHOWN_CHARACTERS` | How much of each node's notes a whole diagram read shows, in characters. | `200` |
| `ORKNUX_TUNING_DIAGRAM_PICTURE_PIXELS` | How wide the picture of a diagram may be, in pixels. | `1600` |
| `ORKNUX_TUNING_DIAGRAM_VERSIONS_KEPT` | How many versions of each diagram its history keeps, in items; 0 keeps them all. | `50` |
| `ORKNUX_TUNING_DIAGRAM_VERSION_MINUTES` | How often a diagram being edited keeps a version while the visit goes on, in minutes. | `5` |
| `ORKNUX_TUNING_FEED_FETCH_MINUTES` | How often an RSS or Atom source on the feeds page is fetched again, in minutes; Refresh reads it at once. | `30` |
| `ORKNUX_TUNING_FEED_FETCH_SECONDS` | How long fetching a feed or an article page may take, in seconds. | `20` |
| `ORKNUX_TUNING_FEED_PAGE_MB` | The largest feed or article page read, in MB. | `30` |
| `ORKNUX_TUNING_FEED_ITEMS_KEPT` | How many items each feed source keeps, in items; the oldest go first. | `500` |
| `ORKNUX_TUNING_FEED_SUMMARY_CHARACTERS` | How much of an article's readable text Summarize sends to the model or agent, in characters. | `12000` |
| `ORKNUX_TUNING_FEED_CATALOG_HOURS` | How long the Discover list of known feeds, asked of orknux.ai, is kept before it is asked again, in hours; where orknux.ai cannot be reached nothing is kept. | `24` |
| `ORKNUX_TUNING_FEED_OPML_FEEDS` | The most feeds one OPML file may import; a file listing more is refused whole. | `500` |
| `ORKNUX_TUNING_FEED_OPML_MB` | The largest OPML file read, in MB. | `2` |
| `ORKNUX_TUNING_FEED_FEDIVERSE_POSTS` | How many posts a Mastodon, Lemmy, Pixelfed or PeerTube source asks its server for at a time, in items; Mastodon gives at most 40, a Pixelfed account 24. | `40` |
| `ORKNUX_TUNING_FEED_FEDIVERSE_WAIT_SECONDS` | How long a Mastodon or Lemmy server that answered 429 without naming a time is left alone before any source on it is read again, in seconds. | `60` |
| `ORKNUX_TUNING_FEED_FEDIVERSE_SUGGESTIONS` | How many communities, hashtags or accounts the Add a source dialog asks a Mastodon or Lemmy server for as somebody types, in items; Mastodon gives at most 40. | `8` |
| `ORKNUX_TUNING_FEED_PIXELFED_TAG_PAGES` | How many pages of a Pixelfed hashtag one read of a source asks for, one request each; a page holds about nine posts. | `3` |
| `ORKNUX_TUNING_FEED_FEDIVERSE_TAGS_MINUTES` | How long the tags gathered from a Pixelfed server's trending posts or a PeerTube server's videos are kept for the Add a source dialog's tag field, in minutes. | `30` |
| `ORKNUX_TUNING_FEED_PEERTUBE_TAG_VIDEOS` | How many of a PeerTube server's videos the tag field reads, one request each, for the tags they carry; half trending, half newest. | `40` |
| `ORKNUX_TUNING_ACTION_RETRY_SECONDS` | How often a waiting action asks again, in seconds. | `30` |
| `ORKNUX_TUNING_ACTION_WAIT_SECONDS` | How long a waiting action waits when it does not say, in seconds. | `3600` |
| `ORKNUX_TUNING_TRIGGER_REMEMBER_MINUTES` | How long a trigger remembers an event it ran on, in minutes. | `10` |
| `ORKNUX_TUNING_TRIGGER_REMEMBERED` | How many events a trigger remembers, in items. | `5000` |
| `ORKNUX_TUNING_AUTOMATION_CHAIN_MOST` | How many automations may fire one after another, in times. | `3` |
| `ORKNUX_TUNING_AUTOMATION_SAME_ISSUE_PER_MINUTE` | How often one rule may fire for one issue in a minute, in times. | `10` |
| `ORKNUX_TUNING_NODE_REPEATS_MOST` | The most times one node may repeat in a run, in times. | `100` |
| `ORKNUX_TUNING_NODE_TIMEOUT_MOST_SECONDS` | The longest timeout a node may be given, in seconds. | `86400` |
| `ORKNUX_TUNING_SCHEDULES_PER_TICK` | How many runs one schedule may start in one tick, in items. | `60` |
| `ORKNUX_TUNING_RESEARCH_DOCUMENT_CHARACTERS` | How much of the chosen documents a research is handed, in characters. | `200000` |
| `ORKNUX_TUNING_RESEARCH_SOURCES_MOST` | The most sources one research may read, in items. | `100` |
| `ORKNUX_TUNING_RESEARCH_PAGE_CHARACTERS` | How much of one page a research reads, in characters. | `20000` |
| `ORKNUX_TUNING_RESEARCH_STEP_RETRIES` | How many times a research mode's step is tried again, in times. | `2` |
| `ORKNUX_TUNING_RESEARCH_STEP_RETRY_SECONDS` | How long a research mode's step waits before trying again, in seconds. | `10` |
| `ORKNUX_TUNING_RESEARCH_IMAGES_MOST` | The most images one research keeps, in items. | `6` |
| `ORKNUX_TUNING_RESEARCH_IMAGE_MB` | The largest image a research keeps, in MB. | `2` |
| `ORKNUX_TUNING_RESEARCH_RESUME_AFTER_RESTART` | How many times a research step a restart cut short is run again, in times. | `2` |
| `ORKNUX_TUNING_RESEARCH_REVIEW_ROUNDS` | How many rounds of review a research gets, in times; a workspace may set its own. | `1` |
| `ORKNUX_TUNING_RESEARCH_FOLLOWUPS` | How many follow-up questions a finished research suggests, in items; 0 suggests none, and a workspace may set its own. | `5` |
| `ORKNUX_TUNING_RESEARCH_FOLLOWUPS_TOKENS` | How long a research's follow-up questions may be in all, in tokens. | `400` |
| `ORKNUX_TUNING_RESEARCH_ESTIMATE_RUNS` | How many finished research a time left is measured from, in items. | `3` |
| `ORKNUX_TUNING_RESEARCH_ESTIMATE_LOOKBACK` | How many of the newest finished research a time left looks at, in items. | `20` |
| `ORKNUX_TUNING_RESEARCH_IMAGE_PIXELS` | The shortest side an image a research keeps may have, in pixels. | `120` |
| `ORKNUX_TUNING_PLUGIN_HTTP_BODY_MB` | The largest text answer a plugin's request may read, in MB. | `2` |
| `ORKNUX_TUNING_PLUGIN_DOWNLOAD_MB` | The largest binary answer a plugin's request may read, in MB. | `5` |
| `ORKNUX_TUNING_PLUGIN_UPLOAD_MB` | The largest file a plugin may upload, in MB. | `10` |
| `ORKNUX_TUNING_KAFKA_TIMEOUT_SECONDS` | How long a Kafka metadata read waits for the cluster, per step, in seconds. | `15` |
| `ORKNUX_TUNING_ISSUE_MERGE_WATCH_MINUTES` | How often an issue in Review is checked for merged pull requests, in minutes. | `10` |
| `ORKNUX_TUNING_TASK_PROGRESS_STEP` | Percentage points of progress between a task's updates after its first estimate. | `25` |
| `ORKNUX_TUNING_TASK_FAILURE_RETRY_SECONDS` | How long a task whose turn failed unexpectedly waits before it is tried again, in seconds. | `30` |
| `ORKNUX_TUNING_TASK_MODEL_RETRIES` | How many times a task tries its model again after it could not be reached, in times; 0 ends the task at the first. | `6` |
| `ORKNUX_TUNING_TASK_REPEAT_LIMIT` | How many identical plain-text turns without tool use, notes or human messages pause a task, in times; 0 disables the guard. | `3` |
| `ORKNUX_TUNING_TASK_MODEL_RETRY_LONGEST_SECONDS` | The longest a task waits before trying its model again, in seconds. | `300` |
| `ORKNUX_TUNING_TASK_TURN_HANDOVER_SECONDS` | How long a task's turn taken again waits for the one it replaces to stop, in seconds. | `60` |
| `ORKNUX_TUNING_TASKS_AT_ONCE` | How many tasks may be taking a turn at once, in items; 0 is no limit beyond Agent turns at once. A task past it waits as Queued. | `0` |
| `ORKNUX_TUNING_BOX_OPEN_WAIT_SECONDS` | How long opening a box session waits in line for a full box before the agent is told to try later, in seconds; 0 never waits. Keep it under `ORKNUX_TEMPORAL_STEP_TIMEOUT_SECONDS`. | `1200` |
| `ORKNUX_TUNING_BOX_OPEN_RETRY_SECONDS` | How often a full box is asked again for a session by whoever is first in line, in seconds. | `5` |
| `ORKNUX_TUNING_BOX_UNPUSHED_KEPT_SECONDS` | How long a box session holding unpushed work outlives the task that opened it, in seconds; 0 closes it with the task. | `3600` |
| `ORKNUX_TUNING_MODEL_RATE_LIMIT_RETRIES` | How many times an agent's turn waits out a rate limit, in times. | `5` |
| `ORKNUX_TUNING_MODEL_RATE_LIMIT_LONGEST_SECONDS` | The longest an agent waits out a rate limit before asking again, in seconds. | `120` |
| `ORKNUX_TUNING_ASK_MODEL_RETRIES` | How many times an asked agent is tried again after its model could not be reached, in times. | `4` |
| `ORKNUX_TUNING_ASK_MODEL_RETRY_LONGEST_SECONDS` | The longest an asked agent waits before its model is tried again, in seconds. | `120` |
| `ORKNUX_TUNING_PLUGIN_RATE_LIMIT_WAIT_SECONDS` | The longest an agent's plugin tool waits out a service's rate limit, in seconds; 0 never waits. | `90` |
| `ORKNUX_TUNING_PLUGIN_RATE_LIMIT_ATTEMPTS` | How many times a rate-limited plugin tool is run again, in times. | `2` |
| `ORKNUX_TUNING_VAULT_SYNC_MINUTES` | How often a catalog synced from Vault is synced again, in minutes. | `15` |
| `ORKNUX_TUNING_FILE_SECRETS_SYNC_MINUTES` | How often the secrets mounted as files are read again, in minutes. | `1` |
| `ORKNUX_TUNING_LIBRARY_MB` | The largest script library a workspace may add, in MB. | `4` |
| `ORKNUX_TUNING_NPM_ARCHIVE_MB` | The largest npm package fetched for a library, in MB. | `32` |
| `ORKNUX_TUNING_NPM_PACKAGES_MOST` | The most npm packages one library may pull in, in items. | `60` |
| `ORKNUX_TUNING_LIVE_LET_GO_SECONDS` | How long a browser tab is out of sight before it lets go of its live connection, in seconds. | `30` |
| `ORKNUX_TUNING_LIVE_AWAY_HOURS` | How long a person whose editor tab is in the background is still shown in it, as inactive, in hours. | `8` |
| `ORKNUX_TUNING_WORKSPACE_ONLINE_SECONDS` | How long since a person was last heard from they still count as online in a workspace, for `@online` in a channel, in seconds. | `90` |
| `ORKNUX_TUNING_MARKETPLACE_ICON_HOURS` | How long a marketplace icon is kept before it is fetched again, in hours. | `6` |
| `ORKNUX_TUNING_TEMPORARY_FILE_MB` | The largest temporary file - a file an MCP client or an agent keeps for a few minutes under a key, in the database - in MB. | `100` |
| `ORKNUX_TUNING_TEMPORARY_FILES_PER_SESSION` | How many temporary files one session holds at once, in items. | `3` |
| `ORKNUX_TUNING_TEMPORARY_FILES_MOST` | How many temporary files the installation holds at once, in items. | `50` |
| `ORKNUX_TUNING_TEMPORARY_FILE_SECONDS` | How long a temporary file is kept, and the longest a caller may ask for, in seconds. | `300` |
| `ORKNUX_TUNING_RECYCLE_BIN_RETENTION_DAYS` | How long a deleted object is kept in its workspace's recycle bin before it is purged, in days. | `7` |
| `ORKNUX_TUNING_MCP_CONNECTED_MINUTES` | How long since its last request an MCP client still counts as connected, in minutes. | `10` |
| `ORKNUX_TUNING_MCP_HISTORY_DAYS` | How long MCP clients' sessions and calls are kept, in days. | `30` |
| `ORKNUX_TUNING_CHAT_RESUME_AFTER_SECONDS` | How long a chat answer may go unheard from before it is answered again, in seconds. | `60` |
| `ORKNUX_TUNING_CHAT_RESUMES` | How many times a cut-off chat answer is picked up again, in times; 0 never picks one up. | `3` |
| `ORKNUX_TUNING_DEVICE_CALL_SECONDS` | How long an agent waits for the person's browser or computer to answer one tool, in seconds. | `60` |
| `ORKNUX_TUNING_SHELL_COMMAND_SECONDS` | How long an agent waits for a command it ran in Orknux Shell, the person's approval included, in seconds. | `900` |
| `ORKNUX_TUNING_DEVICE_SNAPSHOT_CHARACTERS` | How much of a page or a window a snapshot hands a model, in characters. | `20000` |
| `ORKNUX_TUNING_QUICK_CHAT_SUBJECT_CHARACTERS` | How much of what a page has open - an article in the reading pane - the quick chat hands its model, in characters. | `20000` |
| `ORKNUX_TUNING_DEVICE_CONNECTED_SECONDS` | How long since it last asked for work a browser or computer still counts as connected, in seconds. | `45` |
| `ORKNUX_TUNING_GRANT_WATCH_EVERY_MINUTES` | How often an agent that asked for a grant - a tool, a connection, a box - is told to look whether it was given, in minutes: it sets a watcher on what it still lacks. | `5` |
| `ORKNUX_TUNING_GRANT_WATCH_HOURS` | How long that watcher keeps looking, in hours, before the agent says nobody granted it. | `4` |
| `ORKNUX_TUNING_CLAUDE_CODE_TURN_SECONDS` | How long a chat with My Claude Code waits for its reply with nothing heard from it, in seconds - every tool it reports starting or ending, and its taking the message, starts the count again. | `300` |
| `ORKNUX_TUNING_CHANNEL_PUSH_BATCH_SECONDS` | How long channel messages that do not name a person are held before they are pushed to their client, in seconds. | `20` |
| `ORKNUX_TUNING_CHANNEL_WAIT_SECONDS` | How long `orknux_channel_wait` waits for a channel's next message, in seconds. | `25` |
| `ORKNUX_TUNING_ISSUE_DUPLICATE_DAYS` | How many days back a new issue is compared with the open ones to see whether it is a duplicate. | `7` |
| `ORKNUX_TUNING_CLAUDE_CODE_UNREAD_SECONDS` | How long a message to My Claude Code sits untaken before the chat says it is waiting for it, in seconds. | `4` |
| `ORKNUX_TUNING_CLAUDE_CODE_FILE_MINUTES` | How long a file sent to My Claude Code can be downloaded by it, in minutes. | `30` |
| `ORKNUX_TUNING_CLAUDE_CODE_HISTORY_MESSAGES` | How many messages of a chat My Claude Code reads back at once through the plugin's history tool - the default page and the most it can ask for, in items. | `50` |
| `ORKNUX_TUNING_CLIENT_PAIRING_CODE_MINUTES` | How long a pairing code for an Orknux client stays valid, in minutes. | `5` |
| `ORKNUX_TUNING_CLIENT_CREDENTIAL_IDLE_DAYS` | How long a directory account's connected client may go unused, in days. | `30` |
| `ORKNUX_TUNING_SHEET_CELLS_MOST` | How many filled cells one sheet may hold, in items. | `50000` |
| `ORKNUX_TUNING_SHEET_IMPORT_MB` | How large a file a sheet is made from, in MB. | `25` |

### Access

**`ORKNUX_OIDC_AUDIENCES` is the setting that locks scripts out.** A bearer token
has to name this installation in its `aud` claim, and empty means the client id —
which is not what two common providers write. **Keycloak** names `account` unless
an audience mapper is configured against this client; **Entra** names the
application's **App ID URI**, `api://…`. A token naming neither is a 401 on every
API call, with `The aud claim is not valid` in the log, while browser sign-in
carries on working — which is what makes it look like the API is broken rather
than the token. Either configure the provider to name this client, or set the
variable to what its tokens carry; one entry matching is enough. Checked since
0.5.0, so an installation from 0.4 meets it on upgrade.

Which of the provider's names grants which of this installation's roles is
`orknux.security.role-mapping`, **YAML only** because the keys are group DNs and
claim values, full of dots and commas. Empty works: a role with no mapping is
granted to whoever holds an authority derived from its own name.


A **role** is this installation's own word for an audience, and it is the only
vocabulary anything past the front door deals in. A role has a scope: `ADMIN`
sees the Admin section and every workspace, `USER` sees the workspaces the role
is assigned to. A workspace names the roles that open it, and `WorkspaceAccess`
checks them on every read and write; a workspace naming none is
administrators-only, which is the safe direction to fail in.

What the identity provider calls things is translated once, by `RoleResolver`.
`orknux.security.role-mapping` maps a group DN or an OIDC claim value onto a
role by name, and a role is also granted to whoever holds the authority derived
from its own name — a role called `Backend` to anyone holding `ROLE_BACKEND` —
so an installation that was using directory groups keeps working with nothing
written. `orknux.security.admin-role` (default `ROLE_ADMINS`) still administers
on its own. Group lookup under LDAP needs `orknux.ldap.group-search-base` to
point at the OU holding the groups.

`orknux.security.auth-method` picks `LDAP`, `OIDC`, `INTERNAL` or `NONE`, one at
a time — `INTERNAL` being no directory and no provider at all, which is what
`orknux-one` runs on, and `NONE` being no sign-in at all, which is below. Beside any of them there are **internal users**: identities this
installation made up, which may be given a password and may mint access tokens.
A token is 32 random bytes
behind an `orkx_` prefix, kept only as a SHA-256 hash, presented as
`Authorization: Bearer orkx_…`, and it creates no session. That is how something
that is not a browser — the CLI, or an assistant calling the MCP endpoint — signs
in. `POST /api/session` tries an internal password first, so those accounts work
on an OIDC installation too.

**The first internal user is the one nothing can make.** Every account either
comes from an administrator or is written down when a provider vouches for
somebody at the door, so an installation with no directory and no OIDC provider
has nobody to create the administrator who could create you.
`ORKNUX_BOOTSTRAP_ADMIN_USERNAME` and `ORKNUX_BOOTSTRAP_ADMIN_PASSWORD` close
that circle: set both and one internal administrator is created at startup,
holding the built-in `Administrators` role and signing in on the ordinary form.
`BootstrapAdmin` only ever creates - an account of that name that already exists
is left exactly as it is, password and roles alike, so a variable still set on
the tenth restart cannot put back a password somebody changed or a role somebody
deliberately took away. A password in a variable is a way in and not a credential
to keep: sign in, change it, unset both. With SQLite underneath, that is an
Orknux with no database server and no directory to run.

**`ORKNUX_AUTH_METHOD=NONE` turns authentication off**, for an installation
somebody is trying out and for one already behind a gate of its own — a VPN, an
authenticating proxy, a network nothing else can reach. Nobody signs in, no
screen asks, and every request acts as one identity: an ordinary internal user
called `everyone`, holding the built-in `Administrators` role. So **anyone who
can reach the port administers the installation**, reads every workspace and can
use every stored credential. That identity administers deliberately rather than
by oversight — there is nobody to grant it anything later, and a non-administrator
open installation would be one nobody could ever configure — and it is written
down in `OpenAccess` along with what it costs: every audit entry on such an
installation reads `everyone`, which is the truth, because the installation was
never told which visitor it was.

It cannot be reached by accident. Unset is `LDAP`, empty is `LDAP`, and any value
that is not one of the four names fails to bind and stops the application before
it answers a request — there is no fall back to a default and none to `NONE`. Nor
is it quiet: the log says so at startup, the Doctor screen warns, `/api/auth/method`
carries the sentence, and the interface draws it across the top of every page.
The `everyone` row holds no password hash, so it cannot be signed in as, and it
does not become a way in on the day authentication is turned back on.

`POST /api/session` is throttled per username and per address alike -
`orknux.security.sign-in` - because a username somebody knows exists could
otherwise be tried at whatever rate the network allowed, and under LDAP every
try landed on the directory too. It backs off rather than locking: the wait
doubles to a ceiling and stops, a success clears the record, and going quiet
forgets it. An account that locks is one a stranger can close by guessing at it
badly on purpose.

**A forgotten password is reset by a link mailed to the address on the account**,
good once and for an hour, and only for an internal user who already has one - a
directory or OIDC account's password belongs to the provider. It needs the
installation's own mail relay (`orknux.mail`) and `orknux.web.base-url`, and
without them the form answers the same polite sentence to everybody and the log
says what is missing. The relay is an operator's setting rather than a
workspace's SMTP connection on purpose: that credential belongs to one team,
would stop working the day they rotated it, and a reset has to work for somebody
who belongs to no workspace at all. The base URL is configured rather than read
off the `Host` header because that header is written by whoever is calling, and
the link in question opens an account.

The relay is set in **Admin -> Settings -> Mail** too, its password encrypted
like every stored credential; the `ORKNUX_MAIL_*` values are the fallback when
that holds nothing, and its Test sends a mail through whichever is in force.

Everybody who signs in through a directory or a provider is recorded:
`UserDetection` writes an `EXTERNAL` row the first time somebody arrives, which
is what makes an issue assignable to a person without the application
enumerating a directory it was never given permission to read.

It listens for Spring Security's `AuthenticationSuccessEvent`, and **which doors
publish that event is a fact worth stating rather than assuming**. The two OIDC
paths do, because they are built through `AuthenticationManagerBuilder` and the
publisher reaches them. The directory did not: `LdapAuthenticationConfig` builds
its manager straight from `LdapBindAuthenticationManagerFactory`, which returns a
`ProviderManager` with no publisher on it, so no LDAP account was ever written
down and the Users page could only ever list internal ones. It sets the publisher
now, and the cast is a `check` so that a change of factory fails at startup
rather than quietly restoring the hole. The two doors that record nobody — an
internal password, an API token — say in the code that they mean to: neither is a
person arriving from somewhere this installation cannot see.

### Audit

`WorkspaceAuditRecorder` writes one row per change, attributed to the username of the
caller. Entries carry a category (`WORKSPACE`, `WORKFLOW`, `AGENT`, `INTEGRATION`,
`MODEL`, `MEMORY`, `OBJECT`, `CHAT`, `TASK`, and `SHELL` on entries written
before shells were removed) and
a message ready to display. An entry with no workspace is an admin-level change
and only appears in the admin audit log.

### Where the modules meet

A controller in `app` checks access, calls the module, and records the audit
entry — in that order. The modules hold no notion of a user and never check one:
they cannot, and the check belongs where the roles are.

Their tables are their own. `workspace_connection.workspace_id` has no foreign key to
`workspace`, because that table belongs to another module, so a deleted workspace is
reported rather than cascaded — `WorkspaceLifecycleService.forgetWorkspace`.

Everything runs in one process and one transaction manager, but the modules are
still told about each other's lifecycle events rather than reaching across, which
is what keeps splitting them out again cheap.

### Integrations

Administrators define default connections; every workspace created afterwards is
provisioned with a copy it can hold credentials against, and the check
(`testWorkspaceConnection`) reports what the service actually answered rather than
whether a credential was typed in. Credentials are never returned by a listing —
revealing one is a mutation, and it is audited.

A socket that opened is not a service that works, so the probe reads the status
the endpoint chose. A 2xx is a connection; 404 or 410 means nothing is served at
that URL and 5xx means the service is failing, both of which are failures however
cleanly the socket opened. The one nuance is the answers that mean "not like
that" rather than "not here" — 400, 405, 406, 415, 501 — which is what a
POST-only MCP server or webhook says to a HEAD. Only something listening there
can refuse that way, so it counts as reachable and the message says exactly that
instead of calling it success.

**A mail server is a connection too.** A connection of type **SMTP** carries a
host, a port, a login, the address to send from and how the session is secured,
and its password is the `secret` column every other credential already lives in —
a second password column would be a second one to remember to encrypt. Its check
is not a HEAD request, because that answers nothing about a mail server: it opens
a real SMTP conversation, negotiates, authenticates and closes.

Secrets are encrypted at rest with AES-256-GCM, keyed by
`orknux.security.secret-key` — 32 bytes, base64, and deliberately without a
default. `SecretConverter` puts every credential column through it on the way in
and out, and a stored value is recognisable by its envelope, `orkx1:iv:ciphertext`.
The key comes from the environment, so this defends a backup, a disk or a replica
and not somebody who can already read the application's own environment. Losing
it makes every stored credential unreadable; the Doctor page under Admin is where
to find out whether the key is set, the right length, and able to read what is
already there.

### GitHub as an App

**An HTTP connection can sign in as a GitHub App (#79)** - auth type *GitHub App*
on a connection whose address is GitHub's API (`https://api.github.com`, or an
Enterprise Server's `https://host/api/v3`). What it stores is not a token but what
makes one: the App's id (`clientId`), the installation it acts as
(`installationId`), and the App's private key, PEM, as the connection's secret -
encrypted like every credential, or read from a workspace secret. For each use the
server signs an RS256 JWT with the key (`iss` the App, issued a minute back, nine
minutes long - Nimbus JOSE, the library Spring Security is built on), exchanges it
at `POST /app/installations/{id}/access_tokens` through the proxy rules, and sends
the installation token it gets as `Authorization: Bearer`. A token lasts an hour
and reaches only the repositories the installation was given; it is kept in memory
until five minutes before it expires and minted again after, and never stored. A
refusal is said and not retried: a `401` means GitHub did not accept the JWT (the
key is not the App's, or the App is gone), a `404` that the installation is not the
App's or was uninstalled. *Test* mints a token and names the account the
installation is on.

Everything that sends a request through a connection gets the token: agents' HTTP
tools, automations, a plugin's connection (which is handed it as a bearer token),
and **a box's `git push`** - the box git proxy adds the installation token on the
server as it adds a stored one, so neither the token nor the key enters the box. An
MCP server cannot sign in as an App.

Creating the App, on GitHub under *Settings -> Developer settings -> GitHub Apps ->
New GitHub App* (or the organisation's): no callback or webhook is needed for this.
Repository permissions **Contents: Read and write**, **Pull requests: Read and
write**, **Metadata: Read-only** (GitHub adds it), and more only for what agents are
meant to do - Issues, Checks, Actions. Generate a private key at the foot of the
App's page (a `.pem` download, pasted whole), install the App on the account and
choose its repositories; the installation id is the number at the end of the
installation's *Configure* address. Unlike a personal access token, this belongs to
nobody's account and outlives nobody's job, and what it sees is what the
installation was given.

`orknux.github-app.api-url` (empty) sends the App endpoints somewhere other than
the connection's own address; it exists for the suite's stub and is not an
operator setting.

### Microsoft Teams

**Teams is a plugin, not a connection type.** The `teams` plugin in the
[orknux-extension](https://github.com/michjak-szymanski/orknux-extension)
repository is loaded on the Plugins screen like any other, and everything it
needs already exists: a webhook trigger to arrive at, an HTTP request action to
leave by, a workspace variable to keep the credentials in and the proxy rules to
go out through. Nothing under `app/` or `modules/` knows the word Teams, which is
the point — an integration that widens the product is one every installation
carries whether it uses it or not.

**Receiving is a Teams outgoing webhook, because Teams has no socket.** Slack's
Socket Mode is what lets an installation behind a firewall hear about a message
without publishing a port, and Microsoft has nothing that does the same job: the
two ways Teams delivers a message — an Azure Bot messaging endpoint and a Graph
change notification — are both Microsoft calling a URL of ours. Of those, an
outgoing webhook is the one that needs no Azure application, no admin consent and
no subscription to renew: a team owner creates it under *Team settings → Apps →
Create an outgoing webhook*, gives it this installation's
`/api/webhooks/<path>`, and Teams answers with a security token. Mentioning the
webhook by name in a channel is then what posts the message here.

What makes that safe to point at the open internet is the header it arrives with.
Teams signs every request `Authorization: HMAC <signature>`, where the signature
is HMAC-SHA256 of the exact bytes of the body keyed by that token — so the
trigger's authentication is set to **Function** and pointed at `teams_verify`,
which is handed the headers and the raw body and answers yes or no. The token
reaches it as the plugin's `webhookSecret` parameter, declared `secret`, which
refuses a typed-in value and can only be answered by pointing at one of the
workspace's variables: the encrypted column. A signature over the raw bytes and
not over the parsed body is deliberate, and pinned — re-serialising the JSON
would reorder a key and refuse every real request.

The other three functions read what arrived: `teams_text` gives what was said
with the webhook's own mention and any markup taken off, and `teams_sender` gives
who said it and where, as the team, channel, conversation and message ids a reply
has to be addressed with.

**Sending is Graph, through a connection.** A plugin holds no socket, and the
one request it can make - `orknux.http`, behind the `NETWORK_REQUEST` grant - is
made by the server under the proxy rules every other outgoing request here
obeys. Sending a message is not what that is for: an action carries the
connection, its credential and its retries, and a plugin reaching Graph directly
would be reimplementing all three inside a sandbox. So a message is sent by an **HTTP
request** action, with `teams_message` shaping the body and `teams_channelUrl` or
`teams_replyUrl` naming the address, and the bearer token supplied as a header
row pointing at a workspace variable rather than typed onto the action. That is
read at the moment of the call, never logged, and the call goes out through
whatever proxy rule matches `graph.microsoft.com`.

Two things this does not do. A Graph application token expires in about an hour
and nothing here renews it, so the variable holding it is something an operator
or a scheduled workflow has to refresh. And an outgoing webhook is a push, which
means Microsoft has to be able to reach this installation — there is no polling
alternative, because a poll of Graph's message delta needs somewhere to keep the
delta link between runs and a workflow has nowhere to write one.

### Secrets kept elsewhere

A workspace's secrets can be kept in step with a store that holds them, rather
than typed in. A variable a sync made says which (`syncedFrom`, a *Vault* or
*Files* badge on the Variables page), is read here and changed at its source -
editing or deleting one is refused, its description excepted - and is never
the only copy. A variable somebody made is never touched by a sync, even under
a name the source also holds; the sync keeps it and says so. A synced variable
something still reads is kept when its source drops it, as a person's delete
would be refused, and the sync says that too.

**HashiCorp Vault**, per catalog. The key on a catalog's header links it to one
KV secret (KV v1 or v2, a namespace where Vault Enterprise has them); each key
becomes one of its secrets, `db-password` named `db_password`. It signs in with
a token, an AppRole, or - on Kubernetes - the service account the server runs
as, through Vault's Kubernetes login. Read with Spring Vault, through the proxy
rules like every outbound call. Saving syncs at once, so a wrong address or
token is said on the form; after that every `ORKNUX_TUNING_VAULT_SYNC_MINUTES`
(15), and Sync now. A failed read changes nothing and is shown on the catalog.

**Files**, installation-wide. `ORKNUX_FILE_SECRETS_DIR` names a directory the
operator mounted - on Kubernetes, a Secret as a volume:

```yaml
volumes:
  - name: orknux-secrets
    secret:
      secretName: orknux-workspace-secrets
containers:
  - name: orknux-server
    env:
      - name: ORKNUX_FILE_SECRETS_DIR
        value: /var/run/secrets/orknux
    volumeMounts:
      - name: orknux-secrets
        mountPath: /var/run/secrets/orknux
        readOnly: true
```

Each file is one secret. Admin -> External Secrets keeps the rules that say
where: tried in order against the file's path under the directory, the first
that places it deciding its workspace (by id or name), its catalog (made where
missing) and its name. A rule is a regular expression matching the whole path
with three replacements - `^([^/]+)/([^/]+)/(.+)$` to `$1`, `$2`, `$3` - or a
TypeScript function handed the path and answering `{ workspace, catalog, name }`,
or null to hand the file on; it runs in the functions' sandbox, never sees the
file, and is compiled in the browser like a function. A Secret's keys cannot
hold a slash, so a flat volume spells the place in the name -
`engineering__DB_URL` - which either kind of rule takes apart. Preview shows
where every file would go before anything moves; it never shows a value. The
directory is named only by the variable, so the page cannot be pointed
anywhere else; dot-named entries - the kubelet's `..data` - are passed over and
links followed, so what is read is what a pod sees. Read every
`ORKNUX_TUNING_FILE_SECRETS_SYNC_MINUTES` (1) - Kubernetes changes a mounted
Secret within about a minute - and on Sync now. A directory that is missing is
a failure, not an empty one: a volume that did not mount removes nothing.

**Environment variables** are the second source, for a secret handed to the
server's process instead of mounted. `ORKNUX_ENV_SECRETS` names which,
comma-separated, by name or with `*` - `GITHUB_TOKEN,STRIPE_*` - and each one
that is set is placed by the **variable rules**, a list of their own beside the
file rules, matched against the plain name: `^(.+)$` to `ops`, `environment`,
`$1` puts every named variable in workspace `ops`. A file rule never places a
variable, nor a variable rule a file. Only what the list names is ever read,
and never `ORKNUX_*` or `SPRING_*`, whatever it says - those hold this
server's encryption key and database password. The page lists the names it
found and never a value.

**Sealed.** `ORKNUX_SEALED_SECRET_WORKSPACES` names workspaces, by id or name,
whose secrets from Vault or the files are sealed: Orknux uses them - as a
credential, a function's external parameter, a header, a box command's secret,
each under the usual rules - and nobody reads them, administrators and the
workspace's own people included. Show is refused and audited; a copy or an
export carries the name and not the value; taking a catalog off Vault removes
what it made rather than handing it back as an ordinary secret. Only the
operator decides it, because whoever could switch it off could read what it
hides. With any workspace sealed, what the server holds on its own behalf - its
Kubernetes identity at Vault, the mounted files - reaches sealed workspaces
only: a catalog elsewhere could read the same paths and show them. A Vault
link with a token of its own is its holder's, and is not held to that; a
changed address or namespace drops the stored token, so it is never sent where
it was not given for. An administrator still writes the file rules, so which
sealed workspace a file lands in is theirs to decide.

### Networking

Where this installation has to go out through a proxy is one list of **rules**,
installation-wide rather than per workspace: the reason a proxy exists is the
network this process sits in and not the team whose workflow made the call, and
it is the only scope that can cover the calls made for nobody in particular — the
token grant a model provider needs, the sweep that asks whether connections still
answer. A rule matches its pattern anywhere in the request URL, ignoring case,
and names a host and a port with an optional login whose password is encrypted
like every other credential; where two rules could answer, the order an
administrator put them in decides.

**Everything this product does over the network goes through them**, which is
worth saying because for a while three things did not. Signing in with OIDC is
four clients Spring Security builds for itself — discovery, the key set, the
token exchange, userinfo — and discovery runs while the server is starting, so a
proxied installation did not come up at all. Slack went out through its SDK's own
HTTP client and its own websocket stack. And mail is matched as
`smtp://host:port`, opening a `CONNECT` tunnel through the proxy a rule names.
A host a rule carries is also the **proxy's to resolve**: resolving it here first
is how an installation whose proxy configuration was entirely correct failed
every call before the rules were consulted at all. A host no rule carries is
still checked here, and an address pointed at instance metadata is still refused
whether or not a proxy would have fetched it.

Two things these rules cannot do, and the page says so rather than letting them
be found out. Directory sign-in over **LDAP** is not HTTP, so an HTTP proxy has
nothing to carry. And a websocket or a mail session is a `CONNECT` tunnel, which
a proxy has to be willing to open — if yours will not, that is where a rule that
looks right still fails.

### Chat

A chat is one conversation. The messages are not this application's: they live
in **Spring AI's chat memory store**, keyed by a conversation id the session
holds, and `chat_session` carries only what that store has no opinion about —
who owns it, what it is called, which model answers, whether it is pinned.

That split is the point. A workflow run will key a conversation the same way,
so when an execution becomes a conversation every agent in that run reads and
appends to **one thread** rather than each keeping its own. Nothing about the
history is chat-screen-shaped.

Flyway creates `SPRING_AI_CHAT_MEMORY`, exactly as the starter declares it, and
`spring.ai.chat.memory.repository.jdbc.initialize-schema` is `never`: one
schema, one history of it.

Sending calls the chosen model through `ModelChatClient`, which lives in
`modules/connection` because it needs the credential. Two request shapes are
spoken — Anthropic's, and the OpenAI chat-completions shape that Azure OpenAI,
Ollama and most self-hosted servers also answer. What a provider refuses is
reported in the provider's own words. A chat with no model chosen is given the
workspace's first active one, because a chat that cannot be sent to is not worth
opening.

**The answer arrives as it is written.** A model composes over seconds, a large
local one over minutes, and a mutation can only return once it has finished —
which is a blank screen for the whole of that time. `POST /api/chats/{id}/stream`
sends `chunk`, `answered` (the text is complete and saved; naming the chat may
still follow), `done` and `error` as server-sent events, reading the provider's
own stream and speaking both delta shapes. It is the one part of the chat that is
not GraphQL: the browser client here is `fetch`, and a subscription would mean
adding a websocket transport and the `graphql-ws` protocol to send one string.

**The last answer can be asked for again, and the one it replaces is kept.**
`POST /api/chats/{id}/regenerate` takes the answer off the end of the thread and
asks with what is left — a thread holding two answers to one question was never
said out loud, and the second would be answering the first — so what comes off
is written to `chat_answer_take` against its place in the thread, and
`chatMessages` hands it back beside the answer that stands. That table is not
the messages table the design rules forbid: it holds what was deliberately taken
*out* of the conversation, it is never put in front of a model, and it goes with
the chat when the chat goes. Only the answer a conversation ends on can be asked
again, and a provider that refuses puts the old answer straight back.

**A chat is with an agent.** An agent is a configuration — the model that
answers, the instructions it works under, and the skill catalogs it has been
granted — so a chat takes its model from the agent, and puts a system turn in
front of the conversation holding its prompt and the skills in the catalogs it
was given. Only those: a skill in a catalog nobody granted is the workspace's,
not that agent's, and a skill switched off is out of reach here as anywhere.

There used to be a second answer, a chat with a bare model, and it was offered
beside the agents as though it were a peer. It never was: a bare model is that
same agent with the tools, the skills, the grants, the memory and the system
prompt taken off. Neither a chat nor a task can be started on one now. The ones
that were are untouched — they open, they render and they answer — and a chat can
be handed to an agent at any time; nothing hands one back. A workspace with no
agent is therefore a workspace where a conversation cannot be started, which is
what the action beside each chat model on **Models** is for: it makes an agent on
that model in one press, named after it and granted nothing.

**An agent with tools does not answer in one round.** It asks for a lookup, is
told what came back, and either asks again or answers; `AgentConversation` runs
that to a conclusion and hands back what was finally said. Both request shapes
are spoken here too — OpenAI puts tool calls on the message and answers them in a
turn of their own, Anthropic makes both a block among the content — and the
intermediate turns are deliberately not written to the history. What is kept is
the conversation somebody had; that an agent read three skills on the way to an
answer is how it worked, not what was said, and keeping it would mean every later
round pays for it again. Eight rounds is the limit, after which the run is stopped
and says so rather than being billed in a loop.

Four tools are built in, offered only where the grant makes them useful:

- **`skill_list`** names the skills the agent was given and what each is for.
- **`skill_load`** reads one in full, by name.
- **`memory_search`** looks through the memory catalogs it was granted.
- **`memory_save`** writes into them — the same grant, because "remember this"
  is the other half of "what do we know". A repeated title updates the memory
  rather than doubling it, and the author is the agent's name.

They are built in rather than being workspace tools because a workspace tool is
JavaScript in a sandbox with no IO — it cannot read a table, and widening the
sandbox so it could would be a hole opened for one feature.

Two more sources join them. An agent granted **access to orknux** is offered the
same `orknux_*` tools the MCP endpoint serves, scoped to its own workspace and no
wider: the grant is the authorisation, and there is no session here to ask about
anything else. And whatever the **MCP servers** it was granted say they offer,
asked of each server as the tools are assembled rather than read from a list
written down when somebody added it — a server that cannot be listed contributes
nothing rather than failing the conversation.

**The workspace's own tools are offered alongside them, under their own names.**
That is the opposite case: a tool *is* the workspace's code, and the sandbox is
where it belongs, so `ScriptRunner` runs it with the same limits as everything
else. A tool declares parameters the way a function does — the model fills them
by name, the sandbox passes them in order, and a save is refused when the code's
own parameter list disagrees with the declared one, because the mismatch would
otherwise be discovered by an argument landing in the wrong place mid-run. A
tool may also be handed the workspace's variables as **external parameters**,
appended after the ones it declares and never shown to the model — how a tool
reaches a credential without the credential passing through a conversation. A
tool named like a built-in is not offered rather than shadowing it — two tools
answering to one name is a call nobody can predict the destination of.

Tools are granted per agent, like the catalogs, and this is the grant that
matters most: a skill is a page an agent reads, a tool is code it runs. An agent
granted none calls none, and a name the model invents resolves to nothing rather
than to code. A script that throws comes back as an error the model can read,
because it can then apologise, try another way, or answer without it — all of
which beat the conversation dying because a tool threw.

The briefing therefore *lists* skills rather than spelling them out. Each is a
page of markdown, and an agent granted five catalogs would spend most of its
context on instructions for work it is not doing, so it is given the names and
loads the one that applies. An agent granted nothing is handed no tools at all,
rather than tools that answer "nothing here" — that is a round trip spent
learning what the grant already said.

One consequence worth knowing: an agent chat does not stream. A round that asks
for a lookup produces no text worth showing, and what to say is only settled once
the loop ends, so the answer arrives in one piece.

A chat starts out called "New chat", and is renamed from what was actually said
once there is something to go on. The model that does it is the workspace's
**companion model**, chosen in workspace settings — a small job, and not one worth
spending the chat's own model on. A workspace that has not chosen one keeps the
placeholder rather than guessing.

Streaming is why `send` is split into `beginSend` and `finishSend`. The user's
turn is written before the model is called, the answer when it ends, and nothing
holds a database transaction open for the minutes in between — a transaction
open that long is a pooled connection nobody else can have.

### Language

The interface is in English and in **Polish**, chosen per person and remembered on
their account. The catalogue is keyed on the English sentence rather than on an
invented name: there are about thirteen hundred of them, inventing thirteen
hundred identifiers is thirteen hundred chances to make a mechanical mistake that
shows up as the wrong sentence on a screen rather than as a compile error, and
`git grep "Add Connection"` is how anybody finds the screen a report is about.
The cost is accepted deliberately — editing an English string breaks its own
translation, which is not silent: it falls back to the English that is right there
in the diff, and `catalogue-check` fails on any entry whose English has left the
source.

**What the server refuses is translated too.** A refusal carries a code and named
arguments alongside its English sentence, so a client can say it in its own words
rather than showing a message assembled on the server. The English is still sent,
so a client that has no translation for a code is never left with a blank.

### The tracker

Every workspace has an issue tracker. An issue has a **number** of its own within
its workspace — `#4` is what people say and what the URL carries, not a row id —
a title, a description in markdown, a status (`OPEN`, `IN_PROGRESS`, `CLOSED`),
free-text labels, an assignee, and a **type**. What can be assigned is a person,
an **agent** or a **model**, because half the work here is done by something that
is not a person. There is no priority column: `p1` is a label, which is what stops
one workspace's idea of urgent from being fixed in the schema.

The types are the workspace's own — Bug, Feature, whatever a team actually files —
rather than a fixed list, and an issue may have none. A type is stored by name on
the history when it changes, not by id, so renaming one in June does not rewrite
what March says.

Comments are markdown, editable only by whoever wrote one — administrators
included — and they carry the time they were edited. Files attach to an issue or
to a comment, through the same store, the same switch and the same size limit as
a chat's attachments; only whoever attached a file may take it off. Turning
attachments off hides the controls and refuses the endpoint but leaves what is
already there readable, because switching uploads off is not the same as removing
evidence.

**Being told, rather than having to look.** `IssueNewsDesk` writes one row per
thing that happened — `ASSIGNED`, `STATUS`, `COMMENT`, `MENTIONED` — addressed to
whoever it concerns: an assignment tells the new assignee, a status change or a
comment tells the assignee and the reporter, and a name written into a comment
tells that person whether or not they had anything to do with the issue. Mentions
are matched against the names that exist, longest first, so `@Ann` does not match
inside `@Anna`.

Reading marks read, which is right for an assistant asking what it has missed and
wrong for a bell — the number would clear itself the moment it was drawn. So
there are two ways in: `myNotifications` looks without saying it looked, and
`readMyNotifications` is what says they have been seen.

### Tasks

A **task** is an agent given a problem and left to work at it until it says it is
done. Not a workflow: a workflow is a graph somebody drew and every step of it was
decided in advance, and a task is the opposite bargain — you say what you want,
the agent decides what to do, and what you get to see is the working.

One turn is one round of the agent's ordinary tool loop: it is asked, it may call
its tools, and it answers. Anything it writes without calling a tool is recorded
as progress and it is asked to carry on. Three tools are lent to it for the run
and belong to no agent afterwards: `task_done` says it has finished and carries
the summary whoever asked for it reads; `task_ask` stops and asks a question;
`task_request_permission` asks for a named capability. The last two **park** the
task — it stops, what it wants is written down, whoever should hear is told, and
it comes back with exactly what they said.

Two ceilings, because they bound different things. **Turns** are how often the
model may be asked, set per workspace and copied onto a task when it starts, so
raising it gives the next task more and leaves the ones already running alone.
**Working time** is the sum of those turns, which is what an installation is
actually paying for — a task parked for two days waiting to be approved has spent
none of it. There is deliberately no ceiling on tokens: a model already carries
its own usage cap, and a second half-counter here would be a number that disagrees
with the bill.

The page is the point. A task's log is a `llm_session` like any other and it is
**followed as it is written** rather than polled: the turn streams, so what the
model is thinking appears while it is thinking it, tool calls open as they are
made and close with what came back, and the block being written is the one that is
open. A reader who arrives halfway through is told the rest of the line that was
already in flight. A stream can stop without saying so, which from the reader's
side is indistinguishable from a model thinking for four minutes, so the page also
offers an interval to re-read at — off by default, and the same setting the run
and audit screens share.

**A task can be told something while it works, and after it stops.** The row is
written by `TaskService.say` and read by the loop; nothing is signalled, which is
what makes it work identically on the inline engine and on Temporal and what lets
a message sent a second before a process dies still reach whichever process picks
the task up. It is read between the rounds of a turn rather than only at the top
of one — an agent drawing three pictures spends minutes inside a single turn, and
a task that does all its work in one turn has no next top to be read at — and
`task_done` is not honoured while something is unread, so a message sent before
the task ends is always read before it ends.

Saying something to a task that has already ended **sets it going again**, on the
same id and the same session: the loop rebuilds the conversation out of
`llm_session_event` every turn, so the agent carries on with everything it knew
and a follow-up is this piece of work continued rather than a new one explained
from nothing. The turn and time allowances are taken again from the settings as
they stand and the counts start from zero, which is the only answer that serves
both a task that finished with room to spare and one that finished because it ran
out. The outcome is cleared and the next `task_done` writes the next one; what it
said is still in the log.

**Start by AI** on an issue is the same machinery with the prompt composed for
you: the issue's number, title and kind, its labels unread, its description whole,
and its thread oldest-first with who said what — cut from the front when it is
too long, because a decision is reached at the end of an argument and never at the
start. The issue is picked up, and the agent says so in the thread, signed with
its own name and linking the task. Nothing puts the issue back afterwards: the
status is a person's statement about their own tracker.

### The MCP endpoint

This server is itself an MCP server: `POST /mcp/{workspaceId}`, JSON-RPC 2.0 over
plain HTTP, one endpoint per workspace so the workspace is in the URL rather than
in every call. There is no separate door — a caller authenticates the way
everything else does, with a session cookie or an `orkx_` token as a bearer, and
then `WorkspaceAccess` decides. A workspace that is missing or invisible is
answered inside the protocol rather than as an HTTP status, because a model
reading a transport error learns nothing from it.

The tools are `orknux_*`, and they are what lets an assistant work the tracker
rather than be told about it: list and read issues and their labels, comment, set
a status, change a title or its labels; list workflows, agents and functions, read
one run in full, start a workflow or run a past one again. `orknux_news` is the
same feed the bell reads — what has happened on the issues that concern you since
you last read — and it can be asked to hold the call open for up to five minutes
rather than be polled. Which tools are offered depends on the scope: reading is
always there, writing is offered where the caller may write.

### Tools and skills

What a workspace gives its agents to work with. A **tool** is JavaScript an agent may
call while it runs; a **skill** is markdown telling it how to go about something.

A tool is not a workflow function, though both are the workspace's JavaScript in the
same sandbox. The difference is who calls it: a function is called by an action
node, at a point the graph fixed in advance, and a tool is offered to an agent
that calls it if it judges that it should. That is also why a tool's description
matters — it is what the agent reads to decide.

A skill opens with a frontmatter fence naming and describing it, because a skill
is handed to an agent and has to say what it is without being read in full.
`SkillFormat` is where that is checked, and it is what the editor's Validate
reports; the tool editor's Validate is the same parser that would run the code.

A tool may **import** the workspace's functions, under names of its own, and reach
them as `imports.thatName(…)` — the same arrangement a function has, described
under **Actions and functions**. It goes one way only: nothing imports a tool,
because a tool is what an agent decides to call and not a piece anybody builds
out of.

Both can be turned off without being deleted, and both record who last saved
them, which the lists and the editors show.

**And both keep what they were.** Every save of a function, a tool, a skill or an
agent writes down the state it replaced, and each of the four has a **History**
panel beside it: who saved it, when, what the code or the prompt said then, and a
button that puts it back. Restoring keeps what it replaces too, so a restore is
undone the same way it was made. A version is a whole copy of what a component
was, which is why how long they are kept is an administrator's setting —
`ORKNUX_REVISION_RETENTION_DAYS`, fourteen days by default, measured from when a
version stopped being current rather than from when it was written. Nothing from
before the upgrade is recovered: a component's history begins with the first save
after it. A workflow is not one of the four because a workflow's versions are its
publications — see **Publishing**.

### Pictures

An agent can look at one and can make one.

**Looking.** A picture already on the conversation — pasted into a chat, shared
in the Slack thread a run is answering — is handed to the model as an image
rather than described to it. The links that carry them are absolute, built from
`ORKNUX_BASE_URL`, because a relative path has no host behind it once a model has
copied it somewhere else. What is not a picture stays where it is and is named on
the payload: a PDF handed to a provider as an image is a request refused in the
provider's own words.

**Drawing.** `chat_draw_picture` in a chat, `draw_picture` in a run, and an
**image node** as a step of a workflow. All three ask the workspace's image model,
and all three file what comes back: a chat picture against the chat, a run's
against the step that drew it — shown under that node in the run log — and an
image node's alongside whatever reached the node, so the next node has both.

Drawing is a **grant**, listed in Tools beside everything else an agent may be
given and switched off the same way. An installation with no image model offers
none of it rather than offering a tool that fails.

What a picture tool *answers* is a key, not a link. The bytes go into the
session's store under `picture.<id>`, and a key is what every tool that uploads a
file takes — which is the difference between a picture somebody is shown and a
picture filed where they are not looking. Handed a link instead, a model pastes
it into a chat that has no document to resolve an address against, and the reader
sees the construction rather than the picture. `save_artifact` is the one tool
that answers with a link, because an artifact *is* a thing at an address.

**Placing one.** What a drawing tool answers is a key, and a key is not an
address. An agent that wants the picture at a particular point in what it is
writing asks for one: `picture_link` in a run, `task_picture_link` in a task,
both taking the key and answering with markdown. Only that run's or that task's
own pictures resolve — a key is a row id, and a guessed number is told there is
nothing under it rather than handed somebody else's work. Both are on for every
agent until somebody unticks them in its Tools list; the switch is for an agent
whose answers are read somewhere this installation is not, where an address here
resolves to nothing.

### Artifacts

Everything a workspace has made, in one place: pictures its runs drew, documents
its agents wrote, whatever `save_artifact` was handed.

A picture opens in the viewer. A **document** — HTML, markdown, plain text, a PDF
— opens to be read, served inline rather than downloaded, under a content policy
that allows it nothing: `sandbox` with no permissions at all, so the page has an
opaque origin, runs no script, keeps no cookies and reaches no network. That is
what makes it safe to render something a model wrote. Anything else downloads.

An open artifact is in the address bar, so a link to one opens it — including on
an installation somebody has not signed into yet, which asks for the sign-in and
then opens what was asked for.

The ids are composite — `IMAGE-7`, `SAVED-2` — because three tables number
independently and a bare `7` would be ambiguous between them. They are never
reused: the sequences behind them do not cycle, so a link to a deleted artifact
stays a link to nothing rather than quietly becoming a link to something else.

### Memory

A **memory catalog** is a folder of notes a workspace keeps: an incident writeup,
a runbook, whatever somebody wanted the agents to know. It is its own thing rather
than a label because it exists whether or not anything is in it, and because it is
the unit an agent is granted.

An agent reads memories through the built-in `memory_search` tool, and writes
them through `memory_save` — both only against the catalogs its editor granted
it, so a workspace can hold a catalog no agent can see. Granting is per catalog
rather than per memory: what an agent may know is a decision worth making once,
not once per note. A save under a title the catalog already holds updates that
memory rather than doubling it, and the author on the card is the agent's name.

### Models

A workspace reaches models through **providers**, and a provider has a credential —
which is why it lives in `modules/connection` beside MCP servers: credentials are
read in one place. Each provider has a type, and the type decides what else it
needs.

**The credential is its own or somebody else's, and never both.** A provider
either holds a key of its own, encrypted like every other credential here, or it
references a workspace variable secret and reads that instead. Every type offers
both, and the two are exclusive rather than resolved by precedence — sending a
key and a reference together is refused, because that is a caller who has not
chosen. The reference is by **id**, not by name: a name is not an identity, and
the grants that were held by name are exactly what a rename stranded in #170 and
#228. So renaming the variable or moving it to another catalog leaves the
provider working, deleting one a provider reads is refused and names the
provider, and turning a secret into a plain value is refused too — a value comes
back with the listing, and that would put the key on every member's screen.

**A model has a kind**, and the kind decides which endpoint it is sent to and
which pickers offer it. Four: one that **answers** (chat completions), one that
**embeds**, one that **listens** (transcription), one that **speaks**, and one
that **draws** — `POST /images/generations`, a prompt in and a picture back,
filed into attachment storage so it survives the chat being reopened. Two
providers are refused a drawing before a request is built rather than after a
404: Anthropic's Messages API generates text, and Ollama serves no image
generation on either of its surfaces. A local installation that wants to draw
runs something that speaks `/images/generations` beside Ollama and adds it as an
`OPENAI` provider pointed at that server.

**A type exists where something branches on it**, and nowhere else. `OPENAI` is
the shape the rest are measured against, `ANTHROPIC` has its own body, streaming
events and `/messages` path, `AZURE_OPENAI` puts the deployment and the API
version in the URL, and `OLLAMA` is the OpenAI shape at an address of your own
and hangs it off `/v1`.

`CUSTOM` was here until V224 and branched on nothing whatsoever — it was grouped
with `OPENAI` in the one place that named it and fell through to the OpenAI
default everywhere else. It also asked the wrong question. Every other value
says what the endpoint speaks; `CUSTOM` said we had not heard of it, which reads
as a promise to handle whatever format turns up and was delivered as an OpenAI
request every time. Its rows are `OPENAI` now, which is what they always were on
the wire.

`OLLAMA` earns its branch on that one line and did not always have it. The whole
client was built on the endpoint as written, so a provider pointed at the address
the daemon listens on was asked for `/models`, which Ollama does not serve, and
answered *"check the endpoint"* about an endpoint that was correct. It worked
only if the address was written ending in `/v1` — at which point picking Ollama
did nothing that picking OpenAI would not, and the type was decoration. The
suffix belongs to the client rather than to the check, because proving
`/api/tags` answers would say the daemon is up and nothing about the surface a
message is actually sent to.
A service nobody here has a name for is not a second-class one: Google's own
OpenAI-compatible endpoint is an `OPENAI` provider pointed at
`https://generativelanguage.googleapis.com/v1beta/openai`, and a type of its own
would have branched on nothing but the name of an auth header. The part that is
genuinely yours is the address, and the endpoint field is where it goes.

Azure OpenAI wants an API version, a deployment and a region, and can
authenticate either with an API key or as an **Entra ID service principal**,
where the credential is not a key on the resource but a tenant, an app
registration and its secret, exchanged with Entra for a token. Those tokens are
kept for as long as Entra says they last, less a minute, and keyed on the whole
credential: a chat sending ten messages should not send ten grant requests to
Microsoft first, and rotating the secret must not go on using the old token.
`orknux.connection.entra-authority` moves the authority for the sovereign
clouds.

**Connected means checked.** A provider carries the same three status columns a
workspace connection does, and `testModelProvider` is what fills them: the key path
calls the endpoint with the header that type wants — `x-api-key`, `api-key`, or a
bearer — and the Entra path performs the client credentials grant, which is the
only thing that says whether the tenant, client and secret go together. Anything
that could change what a check would find forgets the last one, so a stored
answer never describes a provider that has moved.

What the check asks for is the **model list**, not a HEAD on whatever URL was
typed in. "Something answered" is a poor thing to call a connection — a host that
returns 404 for its model list is one the chat cannot use, and reporting that as
success is how you get told *"Connection successful — Answered with 404"*. A
listing proves three things at once: the host is reachable, the credential was
accepted, and the thing at the other end is a model API. So a good check says how
many models it found, and a 404 says the endpoint is wrong.

**Saving a provider checks it.** `ModelService` publishes `ModelProviderSaved`
and the monitor acts on it after the commit, on its own thread — after, because a
check in another thread would otherwise race the transaction that wrote the
endpoint it is about to call; on its own thread, because a form should not wait
on a provider that may be five seconds from timing out.

**And it is checked again without being asked.** A key is revoked, a local model
server is stopped, an endpoint moves — and a status recorded this morning goes on
saying "Connected" until somebody presses the button. `ModelProviderMonitor`
re-runs the same check on a timer (`orknux.model.check`, every five minutes by
default) over every provider that has something to check with; the ones that do
not are skipped rather than reported as failing, because not configured is not
broken. A failure to reach one provider cannot end the sweep. Set
`orknux.model.check.enabled=false` to check only on the button — which is what a
test run does.

One provider can opt out of the timer on its own: **Automatic checks** on its
page sets `check_enabled`, and the sweep skips it. That is for the endpoint an
installation keeps against a box that is only sometimes running — a laptop's
model server, one started for an afternoon — where being off is the normal state
and the sweep produced a failed row and a page of connection-refused every five
minutes for something nobody thought was wrong. It stops the timer alone:
`testProvider` is the button's road and is not touched, the save's own check goes
through the same guard so a provider saved with it off is not called once on the
way past, and every chat and task the provider serves is unaffected. An update
that says nothing about the field leaves it alone, so a caller written before the
column existed cannot turn it back on at the next unrelated edit.

The check's answer is also the catalogue: `discoveredModels(providerId)` runs the
same request and returns the ids the provider listed, flagging the ones already
added rather than dropping them — a picker that silently omits them looks like
the provider stopped offering them. It reads `data[].id` (the OpenAI shape, which
Anthropic and Azure also speak) and falls back to `models[].name` (Ollama's
own); llama.cpp answers with both, so the first is preferred rather than merging
two spellings of one list.

Discovery suggests, it does not decide. Adding a model by hand stays possible
because a listing can be incomplete — a cloud provider need not name every
deployment — and half of a model row is the workspace's policy anyway: what
people call it, its quotas, whether it is on. None of that is discoverable.

A **model** hangs off a provider and carries what a person calls it against what
the API is given — "Claude 3.5 Sonnet" against `claude-3-5-sonnet-20241022` —
plus the workspace's own quotas: a token limit, how often it resets, and a rate.

Usage is a sum over `model_usage_day`, one row per model per day, and every
answered call adds itself: `ModelChatClient` hands the tokens and the latency the
provider reported to `ModelUsageRecorder`, which writes in its own transaction —
a chat that answered should not be rolled back because a counter could not be
written. A model nothing has called reports that its window is empty rather than
a grid of zeros. Cost is worked out from the prices recorded on the model, and is
absent when they are not.

### Agents in a workflow

An **agent node** instances one of the workspace's agents, the same way an action
node instances an action. It stores the id and nothing else: the agent supplies
the model it answers on, the instructions it works under, and the catalogs it was
granted.

It runs through the same loop a chat with an agent uses — same briefing, same
tools, same eight-round limit — and that is deliberate. An agent is one
configuration, and it should behave the same whether somebody is talking to it or
a run is; anything else is two agents under one name, with a difference nobody
sees until it matters. What reached the node becomes the question, and what the
agent says becomes the step's output, so the node after it is handed an answer
the way it would be handed a function's return value.

A node naming no agent is skipped and says so rather than failing the run: a
graph is drawn before it is finished. An agent with no model does fail the step,
because that is a configuration somebody has to fix. And an agent a node
instances cannot be deleted while the node exists — the same rule a condition
follows.

### Saying the work is done

An agent inside a run answers by writing prose: the round ends when the model
stops asking for tools. That assumes the answer *is* the prose, and often it is
not — an agent answering a Slack mention posted its reply itself, with the
connection's own tool, because that is how a file or a picture reaches somebody.
Asked for an answer anyway, it either repeated the message it had already sent
or answered with nothing, which the provider reports as an empty message, which
the run reads as a failure, which is retried, which posts the whole thing a
second time.

`finish_answer` is that ending said deliberately. The model calls it, the round
ends there, and the step is **completed** with whatever was passed — usually
nothing, because what the agent made went somewhere the graph is not, and
inventing prose to fill the field would be the run telling the next node
something the agent never said.

It is on for every agent until somebody turns it off, which is the opposite way
round from the grants: those are a list of what an agent was *given*, and an
ending reaches nothing and takes nothing. It is drawn in the Tools list all the
same, because that list is where somebody looks to see what an agent may do. Not
offered where the node's answer is held to a shape: a step that must produce an
object cannot be finished without one.

### Sessions

An agent node can be given a **session key**, and everything that happens in its
turn is recorded against it: what it was asked, what it answered, which tools it
called and with what, and a note when something went wrong. Two runs that compute
the same key write into one conversation — a ticket seen by two workflows has one
history rather than two — and a node naming no key records nothing.

What was said before goes back in front of the model, so an agent that keeps a
session remembers it rather than merely writing it down. A session has its own
page under **AI**, searchable and filterable by the kind of line; it can be thrown
away when it should not have been kept; and it can be **continued in chat**, where
somebody picks up the conversation an agent was having and what they say is
written into it too, under their own name rather than the agent's.

### Actions and functions

An **action** is a reusable block a workflow is built from, defined once in the
workspace's catalogue: send something through a connection, send a mail, call an
HTTP endpoint, call one of the workspace's functions, or wait — for a condition,
or for a time. A workflow uses one by pointing an **action node** at it, the same
arrangement as triggers.

What an action needs and what it produces are not stored. They are read off its
settings, so a `{{input.name}}` typed into the content is an input the moment it
is typed, and a function action's output follows the function's return type.

**Both are edited on a page of their own**, and both say what depends on them.
*Used by* is one question asked in one place — every function, tool, skill, agent,
action and condition names what would break, and a removal that would break
something is refused by name rather than after the fact.

**A function can be test-run from its editor**, from the mark in the corner: a
window with a field per parameter, typed as the parameter is typed, and the run
goes down the path a workflow's action node runs it on — the saved function, the
same sandbox, the same imports and libraries. The workspace's variables it is
granted resolve as they normally would, and may be **given by hand for the run**,
because the commonest thing worth testing is a check against a secret nobody may
read back. Only that window can pass one; nothing that runs on its own has such a
field, and the workspace's audit names the values that were given by hand, so a
run that behaved differently from the real one is never mistaken for it.

A **function** is JavaScript a workspace wrote, a module whose default export is
called. It runs in GraalJS with the sandbox `ScriptRunner` builds:

- no host classes, no class loading, no `Java`, `Packages` or `Polyglot`
- no files, no sockets, no threads, no processes, no environment
- no `fetch`, no `import`, no `require`: there is no module resolution and no
  network of its own
- no `load`, no `print`, and no timers, so nothing can be pending when a call
  returns
- a statement limit and a wall-clock timeout, either of which stops a script
  that will not finish. The timeout is decided closest to the code first: the
  tool's or function's own number where one is set, else the workspace's
  default, else the installation's bound
- a guard on the heap, because neither of those stops a script that finishes by
  filling it: a call is stopped when the heap is still nearly full after a
  collection and that call is the one that has been allocating, so a script
  cannot take the server down with it. Only so many calls are in a sandbox at
  once, which is what bounds the installation rather than the call
- a fresh context per call, so two runs cannot see each other

Everything crossing the boundary is JSON text; nothing the script touches is a
live Java object. `ScriptRunnerTest` is where those are held.

**One global, `orknux`, is the whole of what the server will do on a function's
behalf.** It is a door rather than a network: the script hands over a value and
gets an answer back as data, so there is nothing to hold open, to listen on, or
to reflect from.

```js
orknux.log.info('what is happening');            // and .debug .warn .error
orknux.http.get(url, { authorization: token });  // .post, .request
orknux.slack.thread(connection, channel, ts);    // the messages in one thread
orknux.connections.query({ type: 'SLACK' });     // this workspace's connections
```

- **`orknux.http`** is a request the *server* makes, so an installation's proxy
  rules govern where it gets to — the same rules a Slack call and an MCP call
  obey, and not something a script can see or argue with. An object body is sent
  as JSON and given the content type; a JSON reply arrives parsed as `json`
  beside the `body` it came from. Credentials belong in a workspace variable,
  which arrives as a parameter — not written into source that is
  revision-tracked and exportable.
- **`orknux.log`** is how a function says anything; there is no `console`. The
  level is the installation's — `ORKNUX_SCRIPT_LOG_LEVEL`, and
  `ORKNUX_PLUGIN_LOG_LEVEL` for plugins — and it is applied *inside* the
  sandbox, so tracing left in a function costs one comparison while it is turned
  off. A line names the workspace, the function, and the workflow and execution
  where there are any.
- **`orknux.slack.thread`** reads one thread through a connection belonging to
  the workspace the run is in, which is taken from the run and is not something a
  script can set.
- **`orknux.connections.query({ type, name })`** lists the connections of that
  same workspace - id, name, kind, address (scheme, host, port and path), auth
  kind, status, header names and a mail server's settings - so a script finds
  one rather than being handed its id. Both keys are optional; `type` is `SLACK`, `SMTP`, `HTTP` or a plugin's
  declared kind, and `name` matches whole, ignoring case. It never answers a
  credential, a header value or the variable a credential is read from: the
  answer is an allow-list in `ConnectionsPluginHost`. A plugin needs the
  `CONNECTIONS_QUERY` grant.

Every one of them answers a value with `error` on it rather than throwing, so a
condition that could not reach a service still decides. Check `error` before
reading anything else. A plugin sees the same helpers from the same source —
`HostHelpers` — with `orknux.http` behind the `NETWORK_REQUEST` grant an
administrator accepts; a workspace's own functions have it without asking,
because the proxy rules are the boundary and whoever can write a function can
already run code in this sandbox.

A function may **import** other functions, and so may a tool. The editor's
*Imports* section names them, and the code reaches them through one frozen global:
`imports.thatName(…)`. There is no module resolution in the sandbox and there is
not going to be — resolving `import` would mean handing the context a filesystem,
which is the one thing it exists to withhold — so the host does it: the imports
are flattened and ordered here, evaluated into a registry, and the script is
handed a one-line prelude that reads them out under the names it chose.

The reference is stored as an id and the name as the importer's own word for it.
That is what makes a rename cost nothing: the row points at the same function
however it is called, and the code goes on saying what it always said. A loop is
refused when it is saved, with the loop named; a function that is imported cannot
be deleted, with the importers named; and a function a plugin declared cannot be
imported at all, because it does not run in this sandbox.

### Libraries

A **library** is JavaScript an installation loads once and its scripts import. An
administrator uploads a bundle on the Libraries page; the key is the filename, so
`date-fns.js` loads as `date-fns`. A function or a tool then imports it under a
local name and reaches it through the same `imports` object an imported function
arrives in.

**It is a stored artefact rather than a name from a registry**, and it has to be.
The only two ways to honour a registry *name* are both shut: fetching one at run
time would mean giving the sandbox a network, and resolving one at every load
would make what a workspace runs depend on what a registry served that afternoon.

**A package can still be the way the file arrives.** Type `random@4.1.0` beside
the upload and the server fetches it once — here, into this database — and stores
the module it found. Nothing changes about what runs: the row is the same row an
upload makes, nothing in the sandbox fetches it, and no registry is consulted
again.
What the row gains is provenance, which is the price of fetching anything: the
package, the exact version, the file inside it, and the hash the registry said it
would be, checked against what arrived.

Four rules make that honest, and each of them is a refusal you will meet:

- **The version is pinned by you.** `latest` and a range are refused. A
  specification that resolves differently tomorrow is not an answer to what code
  is running here.
- **CommonJS counts as self-contained too.** A single dependency-free `.cjs` or
  UMD file is wrapped at load time, so `base64-js` and its like install; what is
  stored is still exactly what the registry served, byte for byte, so the
  integrity hash still verifies against it.
- **One self-contained ES module, or nothing.** A package that imports anything —
  another package, or a second file of its own — is refused by name. **This
  installation does not bundle**: assembling a dependency graph here would produce
  an artefact no registry published and nobody can compare against anything, which
  is the opposite of what the provenance is for. Build a bundle where bundles are
  built, and upload it. A package shipping only a CommonJS build is refused the
  same way rather than stored to fail at first call.
- **The fetch follows the proxy rules**, like every other outbound call.
- **`ORKNUX_LIBRARY_REGISTRY_URL` decides where from, and whether at all.** Point
  it at your own mirror; set it empty on an installation with no way out, and the
  page offers the upload alone rather than a field that fails on being used.

**And it is the installation's rather than a workspace's**, because the question
an installation has to be able to answer is what code is running inside it. The
Libraries page answers the other half of that: every function and every tool that
imports a given library, named with the workspace it lives in. That list is also
what stops a library being removed while something still uses it.

The file is evaluated once, in the sandbox it will run in, and what its default
export turned out to hold is stored — which is what the editor annotates
`imports` from. Nothing more is claimed about it: a member is something to call
or something to read, because nothing in a bundle says what its arguments are.
A file that is not a module with a default export is refused on the way in.

A plugin is the exception and imports no library at all: a plugin **embeds** what
it needs, because a plugin is meant to be portable between installations and one
that assumed a library was loaded here would not be.

### Plugins and the marketplace

A **plugin** is a signed-for bundle of JavaScript that an installation loads and
every workspace in it can then use. It lives in
[orknux-extension](https://github.com/michjak-szymanski/orknux-extension), is
written against the `@orknux/plugin` package, and ships when its author ships it
— which is the point of the split. A plugin was once a folder in this
repository, released when the server was released; an installation now takes a
new plugin without taking a new server.

What one may bring:

- **Functions**, callable from an action node like the workspace's own, and
  editable in place — an edit survives a reload, a restart and a re-install.
- **Tools**, declared for agents apart from its functions. They appear in the
  Tools list beside the workspace's own, each row saying which plugin offers it,
  and on the agent form's grant list.
- **Skills**, granted to an agent as a catalog of their own.
- **Object shapes** its functions return, which a workflow can hold an answer to.
- **Libraries** it embeds, allowed by whoever loads it — see **Plugin
  permissions**, which is the same modal and the same rule.
- **A face**: an icon that follows the theme, and a README carried in the zip.

**The marketplace** is the other half of the Plugins screen: a catalog of
listings with icons, descriptions, tags and versions, searchable, installed with
one press. Four things about how it is reached:

- **The server fetches it, not the browser.** Both doors — the catalog and the
  install — go out through `ProxyRouter` like every other outbound call, so an
  installation behind a proxy reaches the marketplace under the rules it already
  has. A test pins that; see `OutboundClientSeamTest`.
- **The bytes are checked.** What arrives is hashed against the digest the
  catalog published before anything is loaded, and the catalog's word outranks
  the zip's own manifest where the two disagree.
- **The query climbs down.** GraphQL fails a whole query over one field a server
  has not heard of, so both queries ask for the newest shape first and fall back
  a rung at a time — a marketplace that predates tags answers a query that does
  not mention them, and its single category word is read as one.
- **`ORKNUX_MARKETPLACE_URL` decides where from**, and an install key travels on
  both doors. A keyless installation is told which host refused it rather than
  being handed a bare 401.

A plugin can be switched off without being uninstalled, an update is offered only
when it is actually newer than what is held, and the release notes its author
wrote are read on the listing, under Changelog.

**How long one may run** is a setting rather than a start-up flag:
`ORKNUX_PLUGIN_TIMEOUT_MILLIS` is the floor an installation ships with, the
Settings screen is the switch, and the bound is read per call — 1 to 300 seconds,
30 by default. A call that overruns is stopped and says the number it was held
to.

### Plugin permissions

Embedding a library has a cost, and this is it. A bundle written for a browser or
for Node expects language features the sandbox does not switch on, so a plugin
declares which it needs — `permissions()` in the plugin API — and loading it shows
that list and refuses until somebody accepts it **by name**. "Yes" would be an
agreement to whatever the file happened to ask for; naming them is an agreement to
these.

There are five: writing to the server's log, `Intl`, `TextEncoder` and
`TextDecoder`, `performance.now`, and `Temporal`. **The list being closed is the
point of it.** Every entry switches on one language builtin and nothing else;
there is no name for reading a file, opening a socket or reaching a Java class, so
a plugin cannot ask for one and nobody can grant one. A plugin naming something
that is not on the list is refused with the list, rather than loaded having been
granted less than it asked for.

What was accepted is turned on for that one plugin, in the context built for its
own call. Nothing is turned on for another plugin, nothing for the engine they
share, and nothing at all for a workspace's own functions and tools — those run
through `ScriptRunner`, which is a separate class with a flat configuration and no
branch that could turn a capability on. That separation is why `PluginRunner` is a
copy rather than a generalisation.

Three more things follow, and each is a test:

- **Nothing is relaxed by default.** `js.console` and `js.intl-402` are on in
  GraalJS and are now explicitly turned off, because a default that happened to be
  on is not something anybody accepted.
- **An escalation asks again.** The acceptance names the permissions it was given
  for, so a plugin edited to need one more is not covered by it: the load is
  refused with the new list, and the plugin already installed goes on running with
  what it already had.
- **What was accepted stays readable.** It is on the plugin, beside who accepted it
  and when, so somebody who did not do the accepting can see what a plugin may do.

Loading a plugin runs with nothing relaxed, always, because that is the run that
finds out what it wants — so a plugin's module body has to evaluate without the
permissions its `run` needs. `PluginPermissionTest` holds all of it.

Every subtype runs. A send goes out through its connection, a mail leaves through
its SMTP server, an HTTP request is made, a function is called, a wait parks. What
is missing is reported rather than invented: a node with nobody to send to, or a
mail with no subject and no body, is a **skipped** step saying why, because a
graph is drawn before it is finished. What was refused is a failure, and mail
tells the two kinds apart — a rejected login or an address the server will not
accept is permanent and stops the run, while a timeout or an unreachable server
is worth another attempt.

What a node **passes** to its action, though, belongs to the node. Selecting an
action node in the editor lists exactly the parameters that action takes, each
with what this node will put in it: `{{input.payload}}` reads what reached the
node, and anything else — `verbose`, `#alerts`, `42` — is passed as written. The
list is seeded from the action the first time the node is saved and is the node's
own from then on, so two nodes can call one function with different arguments and
neither of them can change the definition the other is using. A run copies the
mappings onto its step, which is why an edit made afterwards cannot rewrite what
already happened.

### Waiting

A wait holds nothing while it waits. The node is asked its question — has the
time passed, does the condition hold — and if the answer is not yet it **parks**:
the step is left open, recorded `WAITING`, and it says how long to leave it
before asking again. The delay belongs to whatever is carrying the run.

On Temporal that is `Workflow.sleep`, so a wait costs a timer and no worker. The
activity answers immediately either way, which means `step-timeout-seconds`
bounds the work a node does rather than the time it waits for something, and a
wait survives the restart of every process involved — only `run-timeout-hours`
bounds how long it may be. A wait picked up an hour later counts from when it
first parked, because the deadline is written onto the step.

The inline engine has no timer, so it waits out a parked step on the thread
carrying the run, and a run may only spend `orknux.execution.inline.max-wait` in
total doing so. A workflow that has to wait for an hour works on Temporal and
fails on the inline engine, saying so — which is the honest answer rather than a
pinned thread.

### Connecting nodes

Every node reports what it needs and what it hands on — its **ports** — and an
edge is sound when what flows into a node covers what that node needs. The rules
are generic: `GraphValidator` knows nothing about particular kinds, and the kinds
differ only in how their ports are worked out.

Ports are derived, never stored. A node keeps the id of the catalogue entry it
uses and nothing else, so editing an action changes what its nodes need at once;
a copy on the node would be a second truth that goes stale. A trigger produces
its payload's fields plus what fired it, an action's ports are read off its
settings, a condition needs whatever it asks about, and a wait or a condition
hands on what it was given as well.

Two things are refused when saving. Something feeding a trigger, because a
trigger is where a run starts. And two nodes claiming one output name, because a
run carries what every step produced under the name its node gave it: the later
one would quietly win and every reference to the first would read the wrong
value — a workflow that runs, finishes, and is wrong. Everything else comes
back as advice on the graph — a node needing what nothing produces, a node with
nothing before it, a node with nothing chosen — because a workflow is drawn
before it is finished, and the editor lists them beside the canvas.

**Which way a node faces is the node's own.** `orientation` is
`LEFT_TO_RIGHT`, `TOP_TO_BOTTOM`, `RIGHT_TO_LEFT` or `BOTTOM_TO_TOP`, and it
decides which side the input and output sit on — named for where the work goes,
because that is what somebody means. Null is the way it always was, so every node
drawn before this keeps its shape. It is per node rather than per workflow: a
chain that runs across the top and then turns down the side is what somebody
draws when they have room, and one direction for the whole graph would trade one
constraint for another.

### Conditions

A condition is a question a workspace asks about what a run is carrying, defined once
and used from three places: a wait that holds until it holds, an action that
waits on it, and a **condition node**.

A condition node has two ways out. Draw an edge on the Yes side and an edge on
the No side and the run follows the one the answer chose, so an alternative path
is a branch rather than a second workflow; the two ways out can be labelled, and
"Escalate" and "File it" are what make a graph readable at a glance. `BranchGate`
is what does it — an edge with no branch is followed whatever the answer, which
is every edge drawn before branches existed.

**A condition nobody has branched stops the run instead**, which is what one
always did: where every edge leaving it is a plain one, a No ends the run rather
than deciding a direction. Stopping is not failing — the workflow asked and acted
on the answer — so the run
finishes completed, with where and why recorded on the run itself
(`stopped_at_node_key`, `stopped_reason`). Otherwise it would be indistinguishable
from a run that did everything: the executions list marks it **Stopped early**,
the run detail says which node ended it and what it said, and the steps after it
read "Not reached" rather than "Pending".

A condition is data rather than code: a type (Slack, Jira, Time), a property, a
check, and what to check against, with a Negate switch that turns the answer
round — which is what makes "Is External User" the same definition as "Is
Workspacemate Message" negated. Two kinds are made of other things: **Any Of** and
**All Of** combine conditions, and **Function** calls one of the workspace's
functions, which has to return a boolean.

What a condition means in words is not stored. The list's description and the
sentence under the builder are read off the definition, so they cannot drift
from what will actually be asked.

### When a step fails

A failed step used to end the run, and that was the only answer there was. An
action or an agent node now carries a **retry policy** — how many attempts, and
how long to wait between them, fixed or doubling — and can be given a second way
out, drawn as a red **If fails** edge beside the green one. The failure is still
recorded on the step; what changes is that the run can carry on down the other
line instead of stopping. One attempt is no policy rather than a policy of one,
so a node left at the default costs nothing.

A failure already known to be final never spends an attempt. A thrown function
throws the same way next time and so does a provider that refused the request it
was sent, so only what might come out differently — a timeout, a 429, a 5xx, a
dropped connection — is asked again. The wait between attempts is taken the way a
wait node's is, which is what keeps the policy from being applied twice: the step
parks, so Temporal has no failure of its own to retry on top of it, and a doubling
backoff runs down on a durable timer rather than inside a step holding a worker.

Retries on an agent are the ones to think about before turning them on: **every
attempt is another billed call**, and nothing caps that.

### Publishing

**Publishing takes a copy, and the copy is what runs.** Until it did, Publish set
a word on a screen and nothing read it: a trigger fired every workflow that had a
node instancing it and the runner read the rows as they stood, so an event
arriving while somebody was halfway through drawing ran the half-drawn graph. The
badge said Draft and the graph ran anyway, which was the honest answer to "what
is the difference between Save and Publish" — there was none.

So the editable rows are the **draft**, and `publishWorkflow` writes a snapshot
of the runnable graph into `workflow_publication` — one row per publication, and
the newest of them is what runs. A trigger, a schedule or the API runs that
snapshot; a person pressing **Run** gets the draft, because they mean the graph
on their screen. Which one is used is read off what started the run —
`ExecutionPlanner` asks for `GraphVersion.DRAFT` only
for `MANUAL` — rather than from a setting somebody has to remember. Editing and
saving change the draft alone, which is what makes it safe to leave a graph
half-finished overnight, and a graph edited after publishing is not the graph an
event runs until somebody publishes again. **The graph**, and not everything the
graph calls — which is the next paragraph, and the half people are surprised by.
Saving does put the status back to `DRAFT`, which is the badge somebody reads —
the snapshot goes on being what runs, so the badge is saying "what you are
looking at is not what is live", which is exactly the thing worth knowing.

**What the copy holds is the graph, and of the things it calls only their ids.**
A node carries an `actionId`, an `agentId`, a `conditionId`, and each node runner
resolves its id against the live row at the moment the step runs. So publishing
freezes the shape of a workflow and not its behaviour: edit a function a
published workflow calls and that workflow answers differently on its next run,
with nobody having republished anything and no badge anywhere turning back to
Draft. Most of the time that is the point — a fix to a shared function reaching
every caller at once is most of the reason functions are shared — but it is not
what the word "published" promises, so it is worth saying out loud.
`PublishedDefinitionsTest` keeps the sentence true.

**A workflow's publications are its versions, and they are kept.** The table held
one row per workflow, overwritten on every Publish, which made "what did this run
last month" unanswerable. Each publish now writes another row, the workflow's
settings page lists them, and an older one is put back into service by publishing
it again — `restored_from` says which one was copied, so a rollback is a thing
that happened rather than the deletion of everything after it. The draft on the
canvas is untouched by a restore: a workflow's versions are its publications and
not its saves, so nothing half-finished is lost, and the badge says Draft while
the two differ. Variables are deliberately not versioned — their values are
encrypted, and old versions would be old secrets.

A workflow nobody has published has nothing to run and says so in its own
exception, `WorkflowNotPublishedException`, rather than as "not found": one is a
wrong id and the other is a graph that exists and is not ready, and somebody
whose trigger did nothing needs to know which. The one case that is not refused
is a workflow that was already marked published when this arrived — it has no
snapshot, and refusing it would take a working installation down on upgrade, so
its first run takes the copy publishing would have taken, which is what was
running a minute earlier.

The snapshot holds the graph as the execution module reads it — nodes, their
bindings, the edges and their branches — rather than a second set of tables
shadowing the first, and it is written and read by hand rather than by
reflection: a shape stored in a database outlives the class it came from.

### Triggers

The Triggers screen is a workspace's **catalogue**: each entry describes an event —
one arriving on a connection, a cron expression, or a URL this installation
answers on — and names no workflow. A
workflow picks one up in the editor, by pointing a trigger node at a definition;
that node is the **instance**, and it is what wires the event to that workflow.
One definition can be instanced by several workflows, and an entry nobody
instances starts nothing.

**A Slack connection offers three events.** A **Mention** is somebody naming the
bot, and arrives on any working bot token; a direct message to the bot is a
Mention as well (and a Message), which needs `message.im` and `im:history`
because Slack sends no `app_mention` in a DM. A **Message** is anything typed in a
channel the bot is a member of. A **Reply** is a thread reply to a message one of
the workspace's own bots wrote — Slack puts the author of a thread's parent on
every reply, and a bot token *is* a Slack user, so which bots to watch is which
user ids a reply is measured against. A reply written by a bot never fires one, or
a workflow answering in a thread it watches would start itself for ever.

Both of the latter two need two separate things configured on Slack's side, and
missing either gives the same symptom — an enabled trigger, an instanced
workflow, an empty log. The **event** has to be subscribed under *Event
Subscriptions → Subscribe to bot events* (`message.channels`, and
`message.groups`, `message.im` or `message.mpim` for the other kinds); a new app
has only `app_mention` there. The **scope** has to be granted under *OAuth &
Permissions* (`channels:history` and its siblings), and a token that predates the
change carries the old scopes until the app is reinstalled. Orknux checks the
scope and marks a trigger that cannot fire; it cannot check the subscription,
because Slack shows an app's subscriptions to no bot token.

**A trigger belongs to the Slack app, not to one connection row.** One app opens a
Socket Mode connection per row that holds an app-level token, and Slack delivers
each event to exactly one of those sockets, of its own choosing — so a trigger
matched on the arriving connection id fired on a fraction of what it was set up
for, at random. Matching is on the Slack user behind the token, so every row of
that app hears it, including rows in other workspaces: a workspace holding a row
for the app holds a token that can read those channels anyway. Sharing the socket
is not sharing the credential, though — a row is carried only where its own
`auth.test` succeeded, and a message or a reply also needs that row's own history
scope, so a post-only token is never handed traffic it could not have fetched.

A trigger can also carry a **payload**: a JSON object handed to the runs it
starts. The clock carries no data, so without one a scheduled workflow is handed
nothing but the cron expression and a function called from it has nothing to
work on. An incoming trigger puts its payload underneath what arrived, so the
event wins where both name a field.

All three run. An incoming one fires when its event arrives; a scheduled one
fires on its cron expression, in its timezone, from a db-scheduler task that
ticks once a minute — which is what makes a schedule survive a restart, fire
once however many instances are up, and be unable to mean anything smaller than a
minute. The workflows list shows both ends of that:
when each workflow last ran, and when the clock will start it next.

A **webhook** trigger answers at `/api/webhooks/<path>`, which is how something
with no connection and no clock starts a workflow — a build finishing, a form
being submitted, another product's own webhook. Its caller is the open internet,
so a path nothing listens on, a trigger that has been turned off and a body that
is not the shape the trigger promises all answer 404 alike: telling them apart
would tell whoever is probing that something is there and what it expects. A
caller who fails to prove who they are gets 401 instead, and that is written into
the trigger's history — a webhook whose caller has the wrong secret otherwise
looks exactly like a webhook nobody is calling. Proving it is either nothing at
all or one of the workspace's functions, handed the request and believed, which
is how a signature is checked against a secret nobody has to paste into a graph.

Slack arrives over **Socket Mode**, a websocket orknux dials out on, so a
self-hosted installation needs no public URL and no inbound rule. Add a
connection of type **Slack** — a bot token (`xoxb-…`) to call the API with, and
optionally an app-level token (`xapp-…`) — and it is that second credential
rather than the type that decides whether this installation listens as well as
sends: `SlackListener` opens a socket for every Slack connection holding one,
within `orknux.slack.reconcile-seconds`;
an `app_mention` then matches every enabled definition watching that connection
for a mention, and runs each workflow instancing one, with the message, channel
and thread handed to the run. Set
`orknux.slack.enabled: false` to open no sockets at all.

**A Slack action's target is checked and never gated.** The User and Channel
fields are free text, and `slackTarget` answers whether the connection can see
what somebody has typed. Three outcomes rather than two, because the third is the
common one: found, not found, and **never asked**. A bot token set up only to
post carries no read scope at all — `users:read` and `channels:read` are needed
to look anything up and nothing about sending requires them — so "could not
check" and "does not exist" want opposite things done about them, one a scope to
add to the Slack app and the other a name to correct. A workspace with more
members or channels than a single lookup reads is also "never asked", since
ruling a name out from a list that was cut short is the wrong answer.

Nothing about it refuses a save. `createAction` and `updateAction` do not call
it, and a name it could not find is advice: a private channel the bot was never
invited to, a member who joined a minute ago and an id pasted out of somebody
else's message all look identical to a typo from outside.

**And the same two lists are offered to pick from.** `slackSuggestions` reads a
connection's members or channels once, keeps them for five minutes and filters
them in memory, so a picker may ask on every keystroke. That cache is the whole
of the feature's cost: Slack's rate limit belongs to the connection rather than
to this, so a read per keystroke would be paid for by whatever the workflow was
posting. It answers in the same three outcomes and the same one-line sentences,
including **never asked** where a token carries no read scope — a picker that
empties itself with nothing said under it reads as a broken connection, which is
the impression this exists to avoid. The lists are bounded: ten pages of two
hundred, thirty-two lists at a time and the least recently typed against dropped
first. A Slack larger than that suggests from what was read and says the list is
a part, which is also what a rate limit half way through gets, because ruling a
name out from a list that stopped short is the one thing this must never do.

Picking is a convenience and never the way in. `targetName` is free text and
stays free text, and plenty of correct values will never be suggested: an id
pasted out of somebody else's message, a member who joined a minute ago, a
private channel this bot was never invited to, and an archived channel, which is
deliberately not offered and exists all the same.

**Neither question needs to be told whether it is about a channel or a person.**
Slack does not differentiate when sending — one `chat.postMessage` takes a
channel id or a user id, because a direct message is a conversation — and the
split only ever described which endpoint does the looking up. So `target` is
optional on both: given, nothing changes; omitted, both are asked and the answers
merged, the check saying which kind the name turned out to be and every suggested
row saying which kind it is. A leading `#` or `@`, an address and an id's own
first letter each settle it without a second lookup, so only a bare name that
could be either costs two.

Merging is where the third outcome earns itself twice over. A name found in
either half is found; a name in neither, both read whole, is not found; and a
name absent from the half that could be read while the other was refused is
**never asked**, because it may well be sitting in the half nobody read. The line
under the field names the scopes that are actually missing and no others — a
token holding `channels:read` and not `users:read` is told about `users:read`,
and is shown every channel with "Channels only" under the picker rather than the
nothing at all it used to get for being unable to say which half to ask about.

## Licence

**GNU Affero General Public License v3.0 or later** — see [LICENSE](../LICENSE),
and [NOTICE](../NOTICE) for the section 7(b) term requiring the attribution shown in
the interface to be preserved.

You may run this, modify it, host it and charge for it. If you let people use a
modified version over a network, section 13 requires you to offer them that
version's source under the same licence.

A commercial licence, which lifts both the attribution term and the source
obligations, is available from the copyright holder.

Copyright (C) 2026 Michał Szymański.
