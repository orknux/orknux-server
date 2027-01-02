# Changelog

What changed in each release, one line per change.

Written for the person deciding whether to upgrade and what to watch for
afterwards - not a list of commits, which git already keeps, and not a list of
issue numbers, which say nothing on their own. A line carries the change and
the one thing worth knowing about it; the reasoning that went into it is in the
commit that made it. Anything that changes what an existing installation does
is under **Changed** and says so in the line itself, because that is the
section people actually need.

One file for both halves of the product: the server and the interface are
released together, under one version, and a reader who has to hold two
changelogs side by side to work out what a release contains is a reader we
have failed.

## Unreleased

### ✨ Added

- **Sprints:** a project's *Issues* tab lists its issues under their sprint, and every issue in no sprint under *Backlog*. Drag an issue from one to another, or choose the *Sprint* on its page. Several can be active at once; the dates are only shown, and nothing starts or closes by itself. Closing one asks what happens to its unfinished issues.
- **Where new issues go:** a project's settings say whether an issue filed without a sprint lands in the Backlog, as it does until you change it, or in a sprint. It holds for people, agents and automations alike.
- **Sprints in queries and for agents:** boards and automations understand `sprint = "1.8.4"`, `sprint = activeSprints()` and `sprint is EMPTY`. Agents see each project's sprints and can file into one or move an issue; only people make, start and close them.
- **A shortcut for the microphone:** `Alt`+`R` starts and stops dictating into the message box you are typing in, in a chat, a channel or a thread. Choose another under Preferences.
- **Who has seen the replies in a thread:** the last reply each member has read shows an eye, as a channel's own messages do. It is on in every channel, and any member can switch it off in the channel's members list; until now nobody could see which threads you had opened. An agent has seen a thread only where it was asked there.
- **Advisors:** an agent can ask other agents for advice while it works. An advisor only answers, with no tools, and the agent still decides. You say when to ask each one, whether it sees the conversation, and whether the agent must ask before finishing a task or before opening a pull request. Find them on the agent's settings page.

- **My GPT:** pick it in a chat and your own Codex answers, on your computer, signed in with your ChatGPT account. Orknux never sees that sign-in, and only you reach it. The desktop app connects it under Preferences, *My GPT*; elsewhere it is one command. Codex reads files in the folder you choose and asks in the chat before anything else.
- **Rules for what Codex may run:** *Always allow commands like this* keeps a regular expression you can change first, and Preferences lists them, with *Always ask me* for the ones that must not slip through. Or let Codex's own automatic review decide.
- **Plugin actions in project automations:** *Then…* offers the actions of the workspace's plugins, with a field for each thing the action takes. A step can use another connection or variable of the workspace than the plugin's own settings name.
- **Your Chrome over MCP:** a client connected to Orknux's MCP endpoint, such as Claude Code or Codex, is offered the `browser_*` tools and drives your own Chrome through the Orknux extension, as an agent in your chat does. It reaches only the browser of the person whose token it holds. A read-only token can only read pages and take screenshots, and a screenshot comes back as a picture.

### 🔧 Changed

- **A project's Issues tab opens on everything not closed**, rather than on *Open* alone, so a sprint shows the work under way in it. The other statuses are a click away as before; *All issues* is unchanged.

### 🐛 Fixed
- **In voice mode, nothing you say in a row is lost.** Something said while the agent was thinking waited for the next turn, but talking over the answer that followed threw it away, so only the second thing reached the agent. Both go now, the first one first. A picture sent with no words in voice mode, which used to go nowhere, is sent as well.

- **A file an agent makes reaches you as the file.** A spreadsheet or PDF built in `code_run` could arrive as a page of base64 text under its name. The agent is now refused with the way to keep the bytes instead. Attaching again under the same name in the same answer replaces the file rather than adding another, so you no longer get six copies to choose from.
- An agent can keep a file with `orknux_keep_file` from inside `code_run`, a task or a Slack conversation. It used to answer "No authenticated user to attribute this change to" wherever nobody was signed in, and a program an agent runs now calls every tool as the agent itself would.
- **Ctrl+Z works after picking a mention:** a name, a command or a skill picked from a list emptied the box's undo history, so nothing typed before it could be taken back either.
- Two issues filed in one workspace at the same moment could take the same number, and one of them failed.
- At the foot of an agent's settings, the menu beside them slid out of view, with its search and first entries.
- An answer the agent finished just as you accepted a tool request, or as something else arrived, is shown in the chat and read aloud in voice mode. Only what it said next was.
- Scrolling up in a message box while the last dictated words are on their way keeps you there. The box could jump back to its end.
- Voice mode no longer sends what you say in the middle of a long sentence.
- Voice mode goes back to listening when an answer has been read out. It could stay on *Speaking* until you clicked it.
- On a phone, a list's filter stays inside its card. The Models list's *Provider* filter ran past the edge when a provider had a long name.
- A project's *Automation* tab fits a phone: the rule is under the list instead of past the edge of the screen.

## 1.8.4

### ✨ Added

- **Edit and delete your own message in a channel**, and in a thread, from the buttons at its bottom right corner.
- **How hard a model thinks, chosen for each task:** the Tasks page and an issue's Start by AI have a *Reasoning effort* beside the agent, on the agent's own level to begin with. The task keeps it to its end, and its page and the list show it. An agent that starts a task with `orknux_start_task` or `orknux_start_issue_task` has to say which, in the new `thinking`; `default` is the agent's own.
- **The levels a model really has:** list them on its page, least thinking first - `low, high, max` - and only those are offered for it, in chats, on agents, for tasks and to agents. Without a list everything stays as it was. Worth doing for GLM, whose server takes any level it does not know as the longest thinking.
- **New replies in a thread are counted under its message:** a small coloured number beside "5 replies" says how many of them you have not read. Opening the thread clears it, in your other windows too; looking at the channel does not. Replies from before the upgrade are not counted as new.

### 🔧 Changed

- **OpenAI, Anthropic and Google are drawn as a letter of ours, no longer with their logos:** each asks for permission before its logo is shown. Claude Code has a mark of ours too. Every provider keeps a colour of its own, so a list still reads at a glance.
- **A task says how long it really worked:** in the list, on its page and in `orknux_task` and `orknux_tasks`, over every time it was asked to carry on. Only its first start and last end were given before, and the days it lay finished in between read as work. For a task carried on before the upgrade the earlier time was not kept, and it says so.
- **An agent uses the channels it is a member of:** from a chat, a task or a workflow, an agent with Orknux access lists them, reads them and posts there under its own name; before, every channel tool refused it. Channels it is not in stay out of its reach, and only a person makes a channel or changes who is in it. Anybody who can talk to an agent can have it read the channels it is in, so take it out of one that is not for them.
- **What an agent is doing, newest first:** the panel opened from "is working…" in a channel has the latest step at the top and keeps it in view; *Newest first* in its header turns the order round, and the browser remembers it.

### 🐛 Fixed

- Changing an agent's settings in the middle of a chat sometimes made the model read the whole conversation again, a minute or more in a long chat on a local server. The change is now only told to it.
- A dictated message is running text again, where a whisper.cpp server had put every sentence on a line of its own, one space too far right.
- The **Notifications** tab beside *Chats* is about chats and channels only: its number, its list and *Mark all as read* leave issues and tasks to the bell at the top. The number and the list also agree now; the list left out unread ones older than the newest fifty, and reading one drew all of them as read.
- An agent in a channel posted its answer twice when it had already said it in the same turn.
- A channel could be marked read before the messages it had missed while hidden were there.
- The canvas of a wireframe moved down as the first shape was drawn in it, so that shape came out shorter than it was drawn.
- A notification is cleared once its person has seen what caused it: the message in a channel, the reply in its thread, the issue or its comment. They stayed in the bell until all were marked read. A channel in front of somebody in one window no longer sends a desktop notice from another.
- Dictation keeps to one language: it wrote words of another language into a sentence, and cut words at the ends of its pieces, because each piece was too short to tell the language by. Pieces are longer now and end in a pause.
- **A message and an agent's calls drawn twice in a chat:** something said in voice mode while the page was already showing an answer being written, or sent just as the server started a turn, had the page read that turn twice. It was stored, and reached the agent, once.
- **Slack's Home tab left loading:** a view Slack did not take the first time was never sent again, so the tab stayed on Slack's loading state until it was opened again. It is now sent again, and says so where it cannot be loaded. Somebody not linked no longer waits for Slack to be asked their name first, and Slack events are no longer lost when Slack does not answer its ten-minute check of the bot's token.

## 1.8.3

### ✨ Added

- **The desktop apps open the windows you had:** after a restart or an update every window comes back on its monitor, at its size, with its tabs, its splits and the page in each. A monitor that is gone or smaller now gets its windows whole on one that is there. They are kept for the server and the person signed in, and as you go, so a crash or a restart of Windows loses nothing older than a second. A window you close while others are open stays closed. The first start of this version still opens one window, as nothing was kept before it.
- **Quote a message in a thread:** *Reply* beside a message in a thread quotes it above your answer, as in the channel, and pressing the quote goes to what it answers.
- **Share a document, a sheet or a wireframe:** *Share* in its editor copies the link to it.

### 🔧 Changed

- **A wide board's sideways scrollbar is always in view**, at the very bottom of the window, however long its columns are.
- **A task's work outlives its box:** committed work that was not pushed is kept before the box is cleaned up or lost in a restart, and put back into the next box the task opens. A push made from a box is checked against what the remote really has.

### 🐛 Fixed

- **Pages stopped loading with several chats or channels open:** a browser keeps six connections to one server, and every open tab held one. Tabs you are not looking at now give theirs up, and catch up when you return to them.
- A message written to a chat could be saved although the change it belonged to was undone.
- Boards: a card can be dropped at any height of a column, not only right below its last card, and the card that is open no longer looks like a selected one.
- A long message being dictated scrolls with the words, unless you scrolled up to read or edit.
- A finished task's **Delete** stood past the end of its row in a narrow window.

## 1.8.2

### ✨ Added

- **Dictate a message in a channel:** the microphone a chat has is now in a channel's message box and in a thread's. The words appear in the box while you speak, in a chat too, where they used to come only after the recording; you read them and press Send. The transcription model is asked about once a second while somebody speaks, which counts where it is paid by use. It is there where the workspace has a transcription model.
- **Boxes from an agent's tools:** `orknux_boxes` lists the boxes with the address each is called at and, for one that cannot be reached, why - refused, timed out, its token refused; `orknux_test_box` calls an address as a box; `orknux_update_box` moves a box to another port or path on the same host. Administrators only; the token is never answered, never sent to another host, and `orknux_update_box` starts switched off on every agent.
- **Move several issues on a board at once:** Shift+click selects them, or the box on each card, or *Select all* in a column's menu. Drag any of them, or choose a column in the bar that appears.
- **Limits from an agent's tools:** `orknux_settings` and `orknux_set_settings` read and change what is under Admin → Settings → Limits. Administrators only.
- `orknux_tasks` lists and searches a workspace's tasks, and `orknux_set_task_progress` sets how far along one is.
- An issue opened beside a board has **Share**, with a link to the issue's own page.

### 🔧 Changed

- **A task that repeats itself waits for you:** after three identical answers in a row with no tool called, it pauses and asks what to do, where it went on until its time ran out. The number is under Admin → Settings → Limits (`ORKNUX_TUNING_TASK_REPEAT_LIMIT`); 0 switches it off.
- An agent can offer to set up a connection of a type a plugin brings, such as AnkiConnect, and the card in the chat creates it as that type. It could offer only the built-in types, and the plugin's tools refused the plain HTTP connection that made.
- **A box that refuses its token is shown as down:** Admin → Boxes asked a remote box only whether it was up, so one refusing its token was drawn healthy while every session on it failed. It is now asked with its token too and says *The box refused the token*. Nothing to do on upgrade.
- **Test connection on a box:** the button is in the bar at the foot of the page, left of Discard, with what the test found beside it - as on a model provider, a connection and an MCP server.
- **No more automatic "On it - I am working on this" in a channel:** "is working" already says it. An agent still says what it took on when it has something to say. To have the server's line back, set *How long an agent works in a group chat before it is said to be on it* under Admin → Settings → Limits (`ORKNUX_TUNING_GROUP_CHAT_ACK_SECONDS`), which was 8 seconds; a value you set yourself is kept.
- **A long channel opens quickly.** Every message was drawn before the first could be read, about two seconds at 2,000 messages. It now opens on the newest, and older ones are drawn as you scroll up.
- **React in a thread is at a message's bottom right corner**, as in the channel. At its top it was out of sight once you had read a long message to its end.
- A thread's message box grows with what you write and can be dragged taller, and its messages stand closer together.
- **+ Add issue** on a board is at the top of its column, above the cards.
- A tool call whose arguments do not fit the tool is refused with what is wrong, before anything runs.

### 🐛 Fixed

- **Tables in a narrow window:** a table whose columns do not fit now scrolls sideways inside its own card at any window width. Between about 900 and 1300 pixels Admin → Boxes had no box names to press and its Edit was cut off, and Models, Triggers, Actions, Sessions and others lost their last columns.
- A chat message was lost when the connection broke while it was being sent. If the server did not get it, it is put back in the box.
- Typing and deleting in a long thread was slow.
- The caret jumped to the start of the box after you added somebody to a channel by naming them with @.
- A long link in your own message ran out of its bubble and was cut off.
- `orknux_open_issue` and `orknux_update_issue` ignored labels and observers given as a list, and said nothing.
- Diagrams are drawn with PlantUML 1.2026.10, the current version, with Orknux's own style kept.

## 1.8.1

### 🔧 Changed

- **A merged pull request no longer closes its issue:** an issue in Review whose pull requests have all merged gets one comment naming them ("Merged: orknux-server #24") and stays in Review. Closed is for whoever tests the change; an issue reopened after a merge is no longer closed again ten minutes later. Nothing to do on upgrade; issues it already closed stay closed.

### 🐛 Fixed

- **Security updates in the server:** jsoup 1.23.2 (memory exhaustion through deeply nested XML; a cleaner that could let markup through), Guava 33.7.2 (memory exhaustion while deserializing), PlantUML 1.2026.0 (script in an interactive attribute of a GraphViz diagram). Nothing to do on upgrade.
- **Security updates in the interface:** PDF.js 6.5 (a crafted PDF could run JavaScript when opened; Orknux's content policy already refused it, and now the library does too), KaTeX 0.18, DOMPurify 3.5, react-router 7.18.8, vite 8.4 and parse5 8.1. The PDF reader and the math in messages work as before.
- **Security updates in the desktop app:** Electron 44.13, and newer versions of the tools that build the packages. Update the desktop app or Orknux Client to get the new Electron.
- An agent could not push from a box it had opened with a shallow clone (`git_depth`): git answered only "HTTP 403", and the agent went looking for other ways to upload its work.
- A task's turn that ran past the step timeout was started a second time while the first copy went on, and Stop reached only the second: the task kept working after it read Stopped, and could end as Done over the stop.

## 1.8.0

### ✨ Added

- **Notifications beside your chats:** the chat page's side list has two tabs, Chats and Notifications; the second lists what the bell holds and opens it. It shows all of them or only the unread, and remembers which. *Mark all as read* clears them and the bell. Pressing one opens its message and marks that one read.
- **Search a channel:** a search box in the channel's header - Ctrl+F (Cmd+F) opens it, Escape closes it - finds messages by their words or their author, thread replies included, and jumps to one. `searchGroupChatMessages` for a script and `orknux_channel_search` for an agent.
- **Unpublish a template:** a template published to the marketplace links to its page on orknux.ai, where it is taken down.
- **Edit a template where it is:** Admin → Templates → a template → *Open in editor* shows what it holds as JSON, editable; JSON that does not read is said so, and Save Changes writes the edit into the template, as choosing a file does.
- **Choose whether a reply wakes an agent:** a channel's Members panel has *Replying to an agent's message asks it to answer*, on by default. Off, an agent answers only an @mention.
- **Code in a real box while you write:** typing three backticks, or pasting code, opens a code box in the message, in a chat, a channel and a thread, with its language and no backticks to look at. The message is sent as the same Markdown as before. One's own message shows the code as a block too, in a chat as in a channel.
- **Run an action from an automation:** a project's automation step can be one of the workspace's own actions, chosen by name from *And then…*, with a field for each thing the action takes. `orknux_*` tools can write such a rule too.
- **A connection that signs in as a GitHub App:** an HTTP connection's auth type may be *GitHub App* - the App ID, the Installation ID and the App's private key (PEM, encrypted, or a workspace secret) - and every request through it carries a one-hour installation access token the server mints and refreshes itself, scoped to the repositories the App is installed on, instead of a personal access token that sees everything its owner does. Agents' HTTP tools, automations, plugins and a box's `git push` through the box git proxy all use it; the token and the key never enter a box. *Test* mints a token and names the account it reached; a key GitHub refuses is said in words and not retried. How to create the App and which permissions to give it: docs/reference.md, *GitHub as an App*.

- **What changed on an issue reads among its comments:** a status moved, a label added, the issue handed on, appear as one line each between the comments they happened between - on the issue's page and in a board's issue panel. The History tab keeps the full record.
- **A board exports and imports as itself:** the board's Export menu has *Board definition (.json)* beside CSV and Excel - its name, query, project, columns and card order - and *Import board*, beside + New board, makes it again from that file, in the project open (statuses it names that the workspace lacks are added, by an administrator). `issueBoardDefinition` and `importIssueBoard` for a script.

- **An issue in Review closes itself when its pull requests merge:** an issue in Review whose GitHub pull requests have all merged moves to Closed, with a comment naming them ("Merged: orknux-server #24, orknux-ui #16"), through the same trail a person's change leaves - the audit log, the issue's history and the notification. The pull requests are the ones a task's delivery wrote into the thread, any github.com pull request address in a later comment, and the issue's Links; each is read through the GitHub plugin's connection - the issue's agent's, then the workspace's - every 10 minutes (Admin → Settings → Agents → How often an issue in Review is checked for merged pull requests, `ORKNUX_TUNING_ISSUE_MERGE_WATCH_MINUTES`), and at once when a webhook trigger receives GitHub's `pull_request` event with action `closed`. One still open leaves the issue alone; one closed without merging leaves it in Review and says so once in the thread; one that cannot be read (no connection, a refusal, a repository the token cannot see) is left alone with no comment. Only GitHub, and an issue a person has moved out of Review is never touched.

- **An agent asked for work in a channel answers in a thread on the message, while it works:** it acknowledges first with the new built-in `chat_say` (at *Offer*; one line saying whether the work is done in this turn or by a task, with its link), then posts progress and blockers the same way; an agent that says nothing is acknowledged by the server after `ORKNUX_TUNING_GROUP_CHAT_ACK_SECONDS` (8; 0 turns it off). Everything it says, and its final answer, is a reply quoting the message it was asked, so a second member sees it while the work runs and finds it after a reload; the "is working" row clears when the turn ends however it ends. `orknux_start_task` for an issue that already has a task running starts nothing and answers with that task (`alreadyRunning`), so a second copy is not begun.

- **A person's chats, from an MCP client.** A token that belongs to a signed-in person now carries their own chats: `orknux_chats` lists them with who answers, unread, running and open requests, `orknux_chat_messages` reads one with a cursor and the open request cards among the messages, and `orknux_start_chat` opens a new one with an agent or model by name or id. `orknux_chat_say` sends to the person's own chat and waits up to 120 seconds for the answer - a turn that goes on longer keeps running and is read later with `orknux_chat_messages` - and `orknux_chat_requests` with `orknux_chat_answer_request` answer a grant or a question the chat is waiting on, a grant only where the token may administer the workspace. `orknux_chat_stop` calls a running turn off. The chat belongs to the person the token is whose, always: an unattended agent's call with an actor named in it is refused rather than borrowed, and the tools are the chat page's own services, so nothing appears here that the page would not let that person do.
- **Channels - group chats - over MCP.** `orknux_channels` lists the caller's channels and direct conversations with their members, how each agent replies, unread and who is answering now; `orknux_channel_read` reads one oldest to newest with reactions, and the notices - who joined, renames - drawn among the messages, on the same cursor as a chat's; reading is what opening it on the page does, so the caller's unread goes to zero and their read receipt appears under the messages for everybody else, with `unread_only` reading just what they had not read. `orknux_channel_wait` sits on a channel up to 300 seconds for what arrives next, which is how the agents in it are waited for, since they answer on their own when its rules call them; it answers at once where something already arrived while the caller was not looking. `orknux_channel_send` says something as the caller, `orknux_channel_react` puts an emoji on a message or takes the caller's own back, and `orknux_channel_mark_read` spends the unread without asking for the messages. `orknux_channel_create` starts a channel with people and agents (each answering when mentioned, or when it judges it should), and `orknux_channel_add_member` with `orknux_channel_remove_member` move its members - a direct conversation keeping its two people. As with the Chat tools: a signed-in person only, a reading token left without the writing tools and refused if it asks for one, and nothing an outside channel belongs to - an actor-named call is refused. All nine go away when the administrator switches Channels off (Admin Settings → Modules), on the server as well as in the list.


- **Threads in channels:** point at a message in a channel and choose Reply in thread; the reply goes into a panel beside the channel and the message says how many replies it has. An agent named in a thread answers in it and reads only that thread plus the last few messages before it; one set to judge judges a thread's replies the same way. The thread's box names people as the channel's does: @ offers the channel's members, @all and @online, and a name is tinted as it is typed. Reply, which quotes a message in the channel, is unchanged, and a reply in a thread may quote as well. Direct conversations have no threads. For a script: `parentIndex` on `sendGroupChatMessage`, and `parentIndex` and `replyCount` on a message. The change to the database is one nullable column, so rolling back to an older jar still works.
- **Export and import skills, and import them from Claude:** the Skills page has Memory's download and import buttons - beside a catalog's name for that catalog, at the top of the list for every catalog. Export is a .zip with a folder per catalog and a Markdown file per skill (the skill's page as written, named by its id) or one .csv. Import takes that, or Claude Agent Skills - a .zip of a skill folder, of a folder of them or of a whole `~/.claude/skills`, or one `SKILL.md` - and shows a preview first: how many skills, into which catalog, each new, to be updated, unchanged or refused, and nothing is written until Import is pressed. A skill already there is updated only where its page differs, keeping the old page as a version; one skill that cannot be imported imports nothing, and a skill with no description is refused. From Claude, `name`, `description` and the body come across; the files beside `SKILL.md` (`scripts/`, `references/`, `assets/`) are not imported and are named in the preview and in the page; `allowed-tools` is never applied - tools are granted per agent - and is written into the page with `license`, `metadata` and any other field; slash commands and subagents are not skills and are named as such. The limit on a file is Admin → Settings → Limits → Skill imports (`ORKNUX_TUNING_SKILL_IMPORT_MB`, 25 MB). For a script: `GET /api/workspaces/{id}/skills/export`, `POST .../skills/import/preview` and `POST .../skills/import`.
- **A task says when its agent is switched off:** its page header, the Tasks list's state column and the issue's task row read "Paused - gpt-x is switched off" instead of Working, with a link to the agent's settings and a Switch it on button on the task page. The same for a model that is switched off, and for a model that could not be reached and is being tried again. For a script: `paused { kind reason agentId agentName modelId modelName }` on `Task` - the status itself does not change, a paused task is still `RUNNING` - and `agentTasksInFlight(agentId)`.
- **Export a board:** a board has Export beside Board settings, with the two formats the reports have - CSV and an Excel workbook. The file holds a row per issue the board's query finds - every one, not only the 500 cards a board draws - by column and then in the board's order: number, title, type, status, assignee, reporter, labels, created, updated and the issue's address, under headings in your language. Whoever can open the board can export it, and each export is in the workspace's audit. A board of more than 100,000 issues is refused; narrow its query. For a script: `issueBoardExport(id, columns)`.
- **Search on a board**: narrows the cards by title, number, label, type or assignee. Each column reads how many match out of how many it holds, and Escape clears it.
- **Auto scroll on a task's log**, its own button beside the order arrow: each new entry is scrolled into view as it arrives. It is remembered per browser.
- **The Tasks list filters by who is doing it**, beside State. Both filters stay in the address, so going into a task and back keeps them.
- **A board refreshes itself every 5 seconds, and has a Refresh button,** so issues moved by agents or other people show up while it is open; it does not refresh under a card being dragged.
- **`orknux_update_model` changes every setting the model's page does:** kind, sampling (temperature, top-p, top-k, min-p, repeat penalty), reasoning effort, tools in parallel, voice, video and audio, negative prompt and the per-picture price, beside the token prices it already took. A setting not named is kept.
- **Refresh on the Tasks list**, beside Auto, as the Sessions and Runs lists have.
- **Pair from the Slack Home tab:** beside Install, the Chrome extension and Orknux for Windows / Linux each have a Pair button that opens Orknux's Connected clients, where Connect a client makes the code. Sending `pair` to the bot still posts the pairing link in the direct message.
- **A chat being answered shows it in the list:** its face in the chat list wears a moving ring while an agent or model is answering, even from another tab, and a row says its state when hovered.
- **Claude Code connected to the MCP endpoint is told how to connect back:** the endpoint offers a resource, `orknux://guides/my-claude-code` (and the prompt `my-claude-code`), with the plugin's install, start and pairing steps and an absolute link to Preferences › Connected clients, so an Orknux chat can be answered by that Claude Code (My Claude Code).
- **Agents link their pull requests to the issue:** `orknux_update_issue` takes `add_links`, which adds links to an issue's Links as the page's Add a link does (http or https only, an address already there is not added twice, audited the same way), and reading an issue lists them as `web_links`. A task started from an issue is told to add its pull request there, or, without the Orknux tools, to put the link in its summary for a person to add.
- **A workspace's set-up can be copied to another server over MCP:** new `orknux_*` tools make what only the pages could - `orknux_create_model_provider` (its key given in the call, stored encrypted, never answered back; or a workspace secret named as Catalog/Name), `orknux_create_model`, `orknux_create_function` and `orknux_create_feed_source` - and `orknux_create_connection` now takes every setting the Integrations page does (headers, secret references, Slack's user token, client certificates, a Teams bot's ids). The reads answer under the names the creates take: `orknux_model_providers` and `orknux_connections` are new, and `orknux_models`, `orknux_function` and `orknux_feeds` say everything needed to make each again. No read returns a credential - only whether one is kept, or which workspace secret it reads. Each goes through its page's own save and audit entry, and only where the conversation may write; adding a model provider starts hidden on every agent, as adding a connection does.
- **The rest of a workspace's set-up moves over MCP too:** variables and their catalogs (`orknux_variables`, `orknux_create_variable`, `orknux_create_variable_catalog` - a VALUE's value is read, a SECRET's is written and never answered back), objects (`orknux_objects`, listed so each comes after what it points at, and `orknux_create_object`), MCP servers (`orknux_mcp_servers`, `orknux_create_mcp_server`, credential write-only), a model's quotas, throttle and answer time limit (`orknux_set_model_limits`, and taken by `orknux_create_model`, which also takes `enabled`; `orknux_models` answers them), feed lists (`orknux_feed_lists`, `orknux_share_feed_list`), and what a workspace stands on: `orknux_plugins` and `orknux_libraries` read what is installed and what each plugin was told here, `orknux_set_plugin_parameter` tells it again (a connection by name, a secret never answered), and `orknux_install_plugin` (from the marketplace, by key, only once the person has agreed to what it asks) and `orknux_install_library` (from the registry, as package@version) install for the whole server - an administrator's, as on the admin pages. Adding an MCP server and installing a plugin or a library start hidden on every agent. Chat history already travels in a workspace export when Chat history is ticked.
- **Boards in quick actions, and who a card is assigned to:** Ctrl+Q finds an issue board by name, and a board's card shows its assignee clearly, also after it moves to another column.
- **Right-click a card on a board to move it:** right-clicking a card (or pressing the context-menu key on it, or long-pressing it on a touch screen) opens a menu at the pointer with **Move to** and each other column of the board in board order, with its colour dot; the card's own column is left out. Choosing one moves the issue exactly as dropping it there does, and the card moves at once. **Open** in the same menu goes to the issue's page. Escape or a click elsewhere closes it, arrow keys move through it, and it stays on screen at the edges. The browser's own context menu is not shown over a card.
- **Projects:** issues live in projects, as in Jira, so a workspace can keep "Orknux server", "Desktop" and "Website" apart. A project has a name, a key of 2 to 10 capital letters unique in the workspace, a description, a colour and an icon; it is created, renamed, archived (kept, listed apart, no longer filed into) and deleted - only while it holds no issue or board. Every issue belongs to exactly one project: a new one goes to the project chosen, else the one last used (the only one, where there is one). Issue numbers stay per workspace - `#28` - and the key is drawn beside the number, `ORK #28`; moving an issue to another project keeps its number. `project = ORK` and `project in (ORK, WEB)` work in an issue query, the issue list filters by project (`projectIds`), and an issue's history and the audit log say "Issue #28 moved to project WEB", "Project ORK created". For a script: `issueProjects`, `createIssueProject`, `updateIssueProject`, `archiveIssueProject`, `deleteIssueProject`, and `project` on `Issue`.
- **Boards live inside projects:** every board belongs to one project and shows that project's issues - its query is scoped to the project without saying so, so `project = ORK` is implied and never typed. A board made without a project goes in the workspace's first project; `projectId` on `createIssueBoard`, `updateIssueBoard` (moves it), `issueBoards` and `checkIssueQuery`.
- **Projects and boards for agents:** `orknux_projects`, `orknux_create_project`, `orknux_boards`, `orknux_board`, `orknux_create_board`, `orknux_update_board`, `orknux_delete_board` (off until an owner turns it on for an agent), `orknux_board_columns` (add, rename, reorder and remove a column - which is an issue status) and `orknux_move_issue_on_board`; and a `project` argument on `orknux_issues` (filter), `orknux_open_issue` and `orknux_update_issue`. They go through the same services as the pages, so the same refusals and audit lines apply. A card's position within a column is not kept yet.
- **Project automation:** a project gets rules of the form *when this happens to one of its issues (and it matches), do that*. The triggers are an issue created, its status changed (from and to a given status, or any) and a comment added (by a person, an agent or anybody); the conditions are a query in the board's own language with AND, OR and brackets - plus `actor`, who did it - kept as that one text and read back as the builder's nested All/Any groups through the same parser; the actions, in order, run a workflow with `{issue, event}` as its input - started by the road every trigger starts runs by - or send an HTTP request through a workspace connection, with a templated body (`{{issue.title}}`, escaped into JSON) and the connection's credential, which is never typed into a rule. A change a rule's own run makes does not fire that rule again, a chain stops at `ORKNUX_TUNING_AUTOMATION_CHAIN_MOST` (3) and one rule fires for one issue at most `ORKNUX_TUNING_AUTOMATION_SAME_ISSUE_PER_MINUTE` (10) times a minute; every firing is kept on the rule with its result, the workflow run or the HTTP status, and written to the audit log, as is every creating, changing, enabling and removing. GraphQL (`issueAutomations`, `createIssueAutomation`, a dry run in `testIssueAutomation` and the rest) and `orknux_project_automations`, `orknux_create_automation`, `orknux_update_automation`, `orknux_set_automation_enabled`, `orknux_delete_automation` (off until an owner turns it on for an agent), `orknux_automation_history` and `orknux_test_automation` do everything the page does. New tables only (Postgres V778, SQLite V457).
- **`orknux_create_agent` and `orknux_update_agent` take a list of connections, MCP servers, agents to ask and tools as a JSON array, as text or as one value.** A JSON array sent as text was read as one name, so `connections: ["Orknux GitHub (plugin)"]` was refused as "There is no connection called [...] here", which pointed at the wrong name rather than the wrong shape. An unknown entry is now named on its own.
- **Import memories from Claude:** preview Claude exports and Claude Code memory files, choose a workspace or private catalog and import selected memories; identical text is skipped and the import is audited.
- **Start by AI, answering a task and stopping it over MCP:** `orknux_start_issue_task` is the issue page's button - the assigned agent set to work on the issue, announced on it and linked back - `orknux_task` reads a task's status, outcome and what it is waiting on, `orknux_answer_task_request` approves or refuses a permission (a box, a tool) or answers a question it parked on, `orknux_say_to_task` is the task page's Say something box, and `orknux_stop_task` stops it. They go through the Tasks page's own mutations, so access, audit entries and grants are the same; reading is offered to every token and the four that change a task only to one that may write.
- **Connect Orknux MCP to Antigravity:** the MCP button's dialog has an Antigravity tab with the lines for its `mcp_config.json` (`serverUrl` and the bearer token), beside Claude Code, Codex, Cursor and VS Code.
- **A board's header stays on top while it scrolls:** the title, search and buttons stay in reach on a long board.

### 🔧 Changed

- **+ New board opens a window over the page you are on,** from the Issues menu and from a board, and asks which project it is for where there are several. It used to replace the open board with a form.
- **A task mid-turn says what it is doing, not only how many turns have ended.** The Tasks list and a task's header read "0/5000" for a task that had worked for half an hour, because the count is finished turns and a first turn can be an hour of model rounds and tool calls - the same reading a stuck task has. Beside the count, which stays, a working task now says the turn in progress and its rounds ("turn 1 · 37 rounds"), and a task that is not over says when its last step was recorded ("last step 20 minutes ago") beside when it started - so a busy task reads "just now" and one that has stopped moving says for how long. For a script: `roundsThisTurn` (null when no turn is in progress) and `lastStepAt` on `Task`; `turnsSpent` is unchanged.
- **Switching an agent or a model off pauses its tasks instead of failing them.** A task whose agent was switched off used to end Failed ("… is switched off") at its next turn. It now stands where it is, spends no turns, and carries on by itself when the agent is switched on again - so an agent switched off to stop the work for good needs its tasks stopped as well. Switching an agent off from the Agents list asks first when it has tasks in flight, naming them; `orknux_set_agent_enabled` answers which tasks it paused or resumed; each is a line in the task's log and in the audit.
- **The Issues menu's first item reads "All issues"**, with a line between it and the boards.
- **Usage tracking is on by default**, so Admin > Reports has something to show. An installation where an administrator switched it off stays off; one where nobody chose starts recording who prompted each model call from this release. Switch it off in Admin > Settings > Reports.
- **A task may take 5000 turns by default** (was 40), so honest long work is not stopped by the count; its working time still bounds it. A workspace's own limit, and `ORKNUX_TASK_MAX_TURNS`, still win.
- **The Tasks list refreshes itself every 5 seconds** unless you chose otherwise.
- **An agent that asks for a grant now watches for it:** after asking for a tool, a connection or a box, it is told to set a watcher on what it still lacks - every 5 minutes, for up to 4 hours - and to carry on as soon as it is granted, or say nobody granted it. Both numbers are settings (`ORKNUX_TUNING_GRANT_WATCH_EVERY_MINUTES`, `ORKNUX_TUNING_GRANT_WATCH_HOURS`).
- **Every workspace starts with a skill catalog of its own, Workspace skills:** a new workspace is made with it, so the Skills page lists it instead of saying "No catalogs yet." and a skill written in Orknux has somewhere to go. **Existing workspaces gain a catalog:** the update adds one, made by the system and noted in the audit log, to every workspace that has no skill catalog at all; a workspace that already has catalogs keeps them as they are and gets nothing. It is renamed and deleted like any other, except that the last catalog of a workspace cannot be deleted (the page says so, and says to add another first). A skill made with no catalog named - on the page or with `orknux_create_skill` - goes into it, and a new agent is granted it with the plugins' catalogs; agents that already exist are left as they are.
- **Boards keep an order, and show where a dragged card will land:** a board has its own order of the cards in each column, saved per board (one row written per move; issues nobody has placed yet follow the placed ones in the query's order, so existing boards look the same until somebody reorders). Dragging a card draws a line in the accent colour between the two cards it will go between - or at the column's end - following the pointer, and the drop puts it exactly there: within a column only its place changes, into another column its status changes too. With a card focused, Alt+Up and Alt+Down move it within its column and say so to a screen reader. Dragging a column header draws a vertical line in the gap between columns (or at either end) and the drop puts the column there. For a script: the `moveIssueOnBoard` mutation (before or after another issue id, audited as "Issue #N moved on board X"), and `issueBoard` answers each column in board order.
- **Wireframes remember your view:** each wireframe opens at the zoom and position you last used in this browser, including after a reload or in another tab. A new wireframe still opens fitted, and Fit is remembered too; the view is yours, not part of the shared drawing.
- **A finished task can be deleted:** Delete on a task's page and on its row in the Tasks list, asking first. Offered only once the task has ended - a task still working or waiting is stopped first, and the server refuses it in words if asked anyway. What goes: the task, its requests, grants, messages and pictures, and its transcript (the session it ran in). The issue it came from keeps its comments; the link to the task in its thread then reads as removed, not as an error. Audited as "Task #N deleted". For an agent: `orknux_delete_task`, writing scope only.
- **Admin → Reports → Models links each model, its provider and its workspace to its page.** The model's name opens it in its workspace, the provider's name opens the provider, the workspace's name opens the workspace - all in the same tab. A model or provider that was removed stays plain text marked "(deleted)". The report's rows carry the provider's id and workspace id for this (new `providerId` and `providerWorkspaceId` fields on `modelUsageReport`, additive).
- **An issue's status follows the task started from it.** "Start by AI" moves the issue to In progress, and the status now moves on when the task ends, written by the server rather than left to the agent: a task that finishes with a delivery (`task_done` with `delivered`: a pull request's links, or a hand-over) moves the issue to Review with a comment linking what was delivered; one that is stopped, fails, or finishes with nothing delivered moves it back to Open with a comment saying its task ended without delivering. An issue a person has moved in the meantime is left where they put it. The briefing for issue work asks agents to report delivery this way. Review to Closed on merged pull requests is not done yet: a person closes the issue.
- **Tasks publish their progress and time to finish.** A task's own tool, `task_progress`, publishes a percentage complete, an estimate of the minutes left and an optional one-line note; the task list has a Progress column and the task header shows the same bar, percent and time left ("about 12 min left", then "overdue" once the estimate has passed while it is still working). A task publishes with its plan and then whenever progress has moved 25 percentage points or more (`ORKNUX_TUNING_TASK_PROGRESS_STEP`). `task_done` sets 100%. GraphQL's `Task` answers `progressPercent`, `progressNote`, `progressAt` and `expectedFinishAt`.
- **Template marketplace** lets administrators search by tag or author, preview a workflow and install a specific release as a local copy. Review a saved template in Admin Templates and confirm publication on the marketplace. Administrators can turn off new submissions in Settings.
- **Tasks queue instead of failing when the server is busy:** when the server is already running as many agent turns as Admin → Settings → Bulkheads allows, a task's next turn no longer waits a couple of minutes and then fails with "the server was already running N agent turns at once", reading Working all the while. The task is **Queued** - not Working, never Failed for that - and takes its turn as soon as a place frees, in the order tasks queued; a person's chat or Slack reply still goes before a task's turn. The Tasks list and a task's page say why ("waiting for a free place - 8 agent turns are running") and its place in the queue, and the list's state filter finds them. A queued task survives a restart and is picked up on start-up. New **Tasks at once** (Admin → Settings → Limits, `ORKNUX_TUNING_TASKS_AT_ONCE`, 0 = off, the default) holds tasks to fewer places than Agent turns at once, so they cannot take every place and starve chats. A workflow's agent step is unchanged: it still waits and is retried by its node.
- **An issue lists its tasks with what each is doing now:** the issue's side panel has a Tasks section with every task the issue started, newest first. Each shows its agent, its state as a badge (Queued, Working, Needs you, Done, Failed, Stopped), its turns and time, and for a working one the line it is on now - the tool it is calling or what it last said - kept live while it runs. A task waiting on somebody says what it is waiting on and links to its request. Rows link to their task; the newest is open and the rest are one line. `issueTasks` gives each task a `lastActivity` (`at`, `kind`, `actor`, `text`), additive, null while the task has written nothing.
- **Attach pictures and files to a channel message, as a one-to-one chat takes them:** the channel's box has the + button (Upload files), takes a pasted picture (Ctrl+V) and a file dropped anywhere on the channel, and shows what is attached as a row above the box - a thumbnail for a picture, name and size for a file - each with a cross that takes it off again before sending. A message may be a picture alone. In the message a picture is drawn as a thumbnail that opens in the viewer, and any other file is a chip that downloads - the same pieces the chat and issues use; a video or a sound plays where it is. They are kept in the one attachment store, behind the same switch and the same largest-file limit as a chat's, and only people in the channel can fetch a channel's file; one not yet sent is its uploader's alone. An agent named in the message sees its pictures as it does in a chat, where its model takes images, and is given the key of any other file for its tools. Deleting the channel removes its files, and so does deleting a message. Over MCP, `orknux_channel_send` takes `attachments` - each by the `contentKey` of a file you keep, or as base64 with a `filename` and `contentType`, and `message` may then be left out - and `orknux_channel_read` lists each message's attachments, with a link, in the same answer. For a script: `attachmentIds` on `sendGroupChatMessage` (files uploaded with `POST /api/group-chats/{id}/attachments`) and `attachments` on `GroupChatMessage`. Adds one nullable column to `chat_attachment` (Postgres V778, SQLite V457), so an older jar still starts on it.
- **@all and @online in a channel:** two group mentions, offered first by the composer's @ with a line saying who they reach - "@all - everybody here (5)", "@online - online now (2)" - and, in the same line, whether the agents answer in this channel. `@all` is everybody in the channel but the author; `@online` is those of them online now: a person with the workspace open in a tab they are looking at (the page says so every half minute, and a channel open on screen counts) or with an MCP client connected to it, and an agent that is enabled. Each person reached is told as a direct mention tells them - the bell, mail and phone where they chose those, the unread mark, and the amber "for me" highlight - and never the author. Both are drawn as mentions, in the mention colour. **They are for notifying people:** the agents they reach do not answer, unless the channel's own setting - Members, "@all and @online also ask the agents here to answer", off by default - is on; naming an agent works as before either way. Over MCP `orknux_channel_send` takes both, and it and `orknux_channel_read` say who a message reached (`reached`: the mention, the people and the agents), as it was when it was said. For a script: `setGroupChatGroupMentionsAskAgents`, `groupMentionsAskAgents` and `groupMentions` on `GroupChat`, `groupMention` and `reached` on `GroupChatMessage`, and `workspacePresent`, the page's heartbeat. How long a person stays online after it is `ORKNUX_TUNING_WORKSPACE_ONLINE_SECONDS` (90). Adds a column to `group_chat` and two nullable ones to `group_chat_line` (Postgres V778, SQLite V457), so an older jar still starts on it.

- **Agents hear their channels as they happen:** a Claude Code session started with the Orknux channel plugin (1.5.0) is handed the channels its person is in - a message that names them (`@name`, `@all`, `@online`) at once, the rest of what was said in one delivery after `channel.push.batch.seconds` (`ORKNUX_TUNING_CHANNEL_PUSH_BATCH_SECONDS`, 20) - each saying the channel, who said it and what, and Claude's `reply` with that `chat_id` is said in the channel as "<person>'s Claude Code". The server keeps, per member and client, the last message it handed over (`group_chat_delivery`), so nothing arrives twice and what was said while the session was away is replayed when it connects; somebody who is not in a channel is handed nothing of it, and an older plugin, which does not ask for channels, is sent none. Orknux still holds no Claude credential and runs no model: the message goes to the person's own session, which answers under its own sign-in.
- **`orknux_channel_wait(channel, after)`:** for a client that cannot be pushed to - Codex, say - waits for the next message in a channel from somebody else, and answers with it as `orknux_channel_read` does, or with none after `channel.wait.seconds` (`ORKNUX_TUNING_CHANNEL_WAIT_SECONDS`, 25); asked again with the answer's `next`, it hears the channel as it happens.
- **Claim an issue without colliding:** `orknux_claim_issue(issue)` and a **Claim** button on an issue nobody holds assign it to the caller only if it is still unassigned (or already theirs) - one conditional update the database decides, on Postgres and on SQLite alike - and otherwise answer who holds it and since when, changing nothing. For a script: the `claimIssue(id)` mutation.
- **Filing looks for a duplicate first:** `orknux_open_issue` compares the title and text with the open issues of the last `issue.duplicate.days` (`ORKNUX_TUNING_ISSUE_DUPLICATE_DAYS`, 7) and, finding likely ones, answers them instead of filing - unless called with `file_anyway: true`. The new-issue form shows the same list as "These look similar", with links; `similarIssues(workspaceId, title, description)` for a script.
- **A channel linked to the tracker:** the channel's members panel has a switch, *Post the tracker here*; while it is on, a claim, a filing and a status change in the workspace post one short line there - "Alice claimed #44" - under the name Tracker. `linkGroupChatToTracker(id, linked)` for a script. The line wakes no agent. Adds a table, `group_chat_delivery`, and a defaulted column, `group_chat.tracker_linked` (Postgres V767, SQLite V446), so an older jar still starts on it.
- **Reply to a channel message by quoting it, as Teams does:** hovering a message offers Reply beside the reaction button (and in its new ⋯ menu); with a message focused, R does it. The box then shows what you are answering - author, time and its first lines, with a cross (or Escape) to leave it unquoted - and the sent message draws it as a card above its words: a bar on the left, the author's name and time, the text cut to three lines. Clicking the card scrolls to the original and flashes it; if the original was deleted the card says so and shows none of its words. The quote is the message it answers plus a copy of its words as they were, so editing the original does not rewrite what was answered. Its author is told as a mention tells them (bell, mail, phone), and an agent whose message is quoted answers as if named; an agent answering reads what was quoted. Over MCP, `orknux_channel_send` takes `reply_to` (a message id) and `orknux_channel_read` shows each message's quote inline - id, author, snippet - in the same answer. For a script: `replyTo` on `sendGroupChatMessage` and `quote` on `GroupChatMessage`. Adds seven nullable columns to `group_chat_line` (Postgres V766, SQLite V445), so an older jar still starts on it.
- **A full box is waited for instead of handed to a person.** `orkbox_open` on a box holding as many sessions as it takes used to fail at once with `too_many_sessions`, and agents asked a person to "free a session or raise the limit" - which nobody can usefully answer. It now waits in line, in the order callers came, and says so in the conversation's log ("Waiting for a box session on dev: 12 of 12 in use, 2nd in line"); the wait is not charged to a task's working time, and ends when the task is stopped or a person presses Stop. When no session comes free in time the error tells the agent to carry on and try later, not to ask a person. Two new Limits: how long it waits (`ORKNUX_TUNING_BOX_OPEN_WAIT_SECONDS`, 20 minutes; 0 fails at once as before - keep it under the workflow step timeout) and how often the box is asked again (`ORKNUX_TUNING_BOX_OPEN_RETRY_SECONDS`, 5 s).
- **A task that ends closes its box sessions.** Done, failed or stopped, a task no longer leaves its sessions - or those the agents it asked opened - holding a place until the box idles them out. Whether the work in each was pushed is looked at first and said in the task's last line. **A session whose clone holds commits no remote has, or changes not committed, is not closed on the spot: it is kept for an hour and then stops by itself** (`ORKNUX_TUNING_BOX_UNPUSHED_KEPT_SECONDS`; 0 closes it with the task, and the work with it), so work left in a box for a person to fetch has to be fetched within that hour. A task asked to carry on opens a new session.

- **A box session can push to GitHub with a connection its agent holds, and the token never reaches the box.** A session opened for an agent granted a bearer-token connection to `https://api.github.com` is given one git setting - `pushInsteadOf` for `https://github.com/`, pointing at this server's `/api/box-git/<nonce>/` - and no credential at all: no token, helper or file. The server adds the connection's token on the way to GitHub, so what leaks from the box is worthless outside that session. The nonce is random per session, kept only as a hash, and dead the moment the session closes or its box stops it; every request asks again whether the agent still holds the connection. Only pushing is served (no clone or fetch through it, which go direct as before), and not to `main`/`master`, not deleting a ref; each push is in the audit log as "Box session N pushed to owner/repo branch X". Needs Admin → Settings → Address (`ORKNUX_BASE_URL`) to be an address the box can reach, and a box with network; `orknux.box-git.upstream` points it at a mirror.
- **Every existing issue lands in one project named after its workspace:** the upgrade makes a project in each workspace, named as the workspace is and keyed by the first three letters of its name (`WS` where it has fewer than two), and puts all its issues and boards in it. Nothing is renumbered. The migration is additive - two new nullable columns and a table - so an older jar still runs on the schema.

### 🐛 Fixed

- **A channel message is never shown without its author:** read in the instant it was being written, it could come without a name or a time.
- **Deleting a connection takes it off the agents that held it.** They kept it, and every later change to such an agent - its model, its prompt - was refused over a connection that no longer exists. Agents already in that state are put right when the server starts, with a line in the audit log.
- **An agent can be moved to a model that takes no thinking effort:** the effort set for the old model is dropped with it. The save was refused, and the new model's form had no field to clear the effort in.
- **A refused save says why beside Save** on the agent, action, trigger, condition and template pages. The reason was at the end of the form, out of sight while Save floats in view, so a refusal looked like a press that did nothing.
- **Back returns to the channel or chat you came from:** moving between them left no trace in the browser's history, so Back skipped them.
- **A message sent the moment an answer ends gets its own answer:** a script or an MCP client that sent at once could be read the answer before it a second time.
- **Queued tasks keep their order over a restart:** one that had waited less could be let in first as the server came back.
- **Notifications marked read stay read:** opening the bell with more than fifty waiting marked only the oldest fifty. A notification of a message in the channel already open now goes to it.
- **The agent and model picker stays inside the chat:** in a narrower window it slid under the side list and cut the names off.
- **Reactions in a thread are no longer cut off:** the ones to choose from stay inside the thread's panel. The ones given stand under the words.
- **A thread stays at its end:** it opens at the newest reply and follows what you send, pictures included.
- **Seen by opens below the message:** the list of who has read a message in a channel no longer covers the message.
- **Attach files in a thread:** the thread's box takes pictures and files - picked with +, pasted or dropped - as the channel's does.
- **The microphone works in Orknux Client** on a server reached over plain http, as one on a local network usually is. The app starts itself again once after the first connection to such a server. A page of the server may record sound, notify and use the clipboard; the camera is refused.
- Orknux Client's window says "Orknux Client" and the server it is on, not "Orknux".
- A project's page has Issues, Automation and Settings; its boards are opened, and made with + New board, from Boards in the Issues menu. + New board and Import board are set apart from the boards beside them, and + New issue sits at the top right of a project's Issues.
- Drop-down lists draw their chosen value at the size of the fields beside them.
- A reply in a thread has its reaction button below it, as a message of the channel does.
- A task's progress may go down where its note says why; it used to keep a higher number than the work had reached.
- A script stopped while another was blocked no longer waits behind it: stopping one is not held up by the others.
- A board picked from the Issues menu opens as the board alone, at `.../issues/boards?board=N`; a project's Issues, Automation and Settings are opened from the project. A board made or imported is listed under Boards at once.
- A project automation rule's next step is chosen from one "Then…" list, and any step can be taken out, the last one too - a rule with none is refused on Save in words.
- The template and certificate pages no longer leave an empty band above their Danger Zone.
- Under one's own channel message, Reply and Reply in thread appear on hover at its right edge, without adding space under it; a message that already has a thread shows no Reply in thread - its replies link opens it. A reply in a thread keeps room under its reactions.
- Enter saves an issue's title being edited, Escape puts it back, and Shift+Enter does not submit.
- An issue or comment an agent writes over MCP in a channel is attributed to the agent, not to whoever last woke the channel's agents.
- **An agent answers under the message it was asked in, as a thread.** Its acknowledgement, what it says along the way and its answer go in the thread of that message, and it reads that thread - not as a quote beside it in the channel, which read as a thread and was not one. A direct conversation, which has no threads, is unchanged.
- An agent's acknowledgement says "in this thread" only where it is in one.
- In a channel: Reply in thread on one's own message sits beside the time, clear of the read receipts; reactions sit a little below other people's messages; thread replies have the reaction button too.
- The project page's header stays above the board's sticky header and the issue panel when the board scrolls; Boards are listed again below Projects in the Issues menu.
- The Template marketplace says "orknux.ai offers no templates yet." when the catalog is empty, rather than that nothing matched a search.
- A reply that quotes a message in a thread is said in that thread, unless a thread is named. An MCP client that knows nothing of threads answered a thread's question in the channel.
- **Stopping a turn stops its `code_run`.** A script an agent ran kept running after its workflow step timed out or its chat turn was stopped - up to five minutes, unbounded in statements - and held the session: the next message waited behind it, its step PENDING with no session, until the session was deleted. A stop now closes the script at once, a stopped turn starts no new one, and a step waiting its turn behind another can itself be stopped. A step's timeout ends a script only where its node has one; otherwise Admin → Settings → `code.run.seconds` (300 by default) is the limit. Deleting the session does not stop a turn that is running.
- A channel you have scrolled up in stays where you are reading when a message arrives; it used to jump to the bottom on every message, from anybody.
- The project board leaves two full columns beside the issue panel when it opens, keeps the panel inside the project's card, and its header sticks flush to the top.
- The box's git push goes through the installation's proxy rules like every other outbound call.
- A desktop notification for a channel note (a mention, a reply, a quote) read "#null" and opened an issue that does not exist; it says what was said and opens the channel.
- The board's issue panel, dragged wide, draws every part to its own edge; the description, links and comment box used to stop short of the fields above them.
- "Add people or agents" in a channel can be walked with the arrow keys, and Enter adds the highlighted one.
- The board's issue panel closes with an × in its top-right corner.
- In the desktop app the footer's pinned pages no longer cover the version and the copyright: the footer names two versions there, and that longer line squeezed the pinned row to nothing, leaving "Pinned +N" drawn on top of it.
- Stop pressed while a local model is still reading the prompt no longer reads as a provider that could not be reached: the conversation said "could not be reached ... asked again" and the log carried a stack trace, for a turn somebody had stopped. It ends as stopped, and nothing is asked again.
- An agent working in a channel has a labelled Stop beside it - it used to be only in a right-click menu nobody found - and the "is working" line no longer outlives the turn for a page opened just as the agent finished.
- An issue lists the tasks it started on its own page whether or not an agent still holds it; it used to show them only once the issue was closed or handed to a person.
- The task list's columns line up on every row; a row that could be deleted pushed its columns out of line with the header.
- Beside an open issue the board keeps its title and its surface reaches the bottom of its tallest column.
- In a channel, reactions and replies sit under a message's highlight rather than on it, never beside a message of your own, and a picture sent alone draws no empty bubble.
- Issue type badges are snug around their word and no longer stretch under the type picker.
- Stop in a channel holds: an agent you stop answers nothing more there until somebody names it. It used to be woken again by the very next post - often a reply to the Stop - and was working seconds later.
- **A task whose turn keeps failing no longer spins.** It is tried again after a pause instead of at once. The pause is `ORKNUX_TUNING_TASK_FAILURE_RETRY_SECONDS`, 30 seconds by default.
- **Imported Claude chats keep their message times.** Every imported message used to show the moment of the import.
- **Stopping a task stops it.** A stopped task used to finish the turn it was taking, which can run for an hour of model calls. When that turn ended it was marked running again and carried on.
- **The reaction button on somebody else's channel message sits beside it.** It used to sit at the far edge of the channel.
- **Assignees on board cards look like who they are**: an agent shows its own face, and a person shows their initials on their own colour. Every card used to show the same grey initials.
- **An approved request came back on a task's page for a moment:** a refresh read before the click drew the old card over the answer; a refresh that predates a decision made on the page is now dropped.
- **Start by AI left the thread stale:** the agent's "Started by AI" comment appeared only after a reload; the issue is read again after the press.
- **The Slack bot kept offering "Link my account"** to somebody not linked yet, when a workspace has several connections holding the same Slack app's token: the unasked offer was remembered per connection, and Slack shares a person's messages out between them. It now comes once per person.
- **The token counter under a chat could stay empty** after a turn that ended any way but the ordinary one - a stream cut short, a stopped turn - most often seen in the desktop app after switching a chat off My Claude Code. It is read again however a turn ends.
- **My Claude Code ended long work with "still working":** a turn waited five minutes in all, so work that kept going stopped being drawn. The limit (`ORKNUX_TUNING_CLAUDE_CODE_TURN_SECONDS`) now counts silence - every tool Claude Code reports starts it again.
- **A channel opened with nothing focused:** the cursor goes to its message box, as a chat's does.
- **The Preferences page drew its title as a third column** on a wide window; it is above the menu again.
- **A session's Export dialog could lose its scratchpads**, and what was ticked, when a background refresh of the list failed.
- **A session's Export dialog opened before its scratchpads had loaded** ticks them when they arrive. They came unticked, and Download stayed disabled.
- **A long host name no longer pushes the MCP call history out of its card.**
- **"Waiting for …" in a chat now moves**, so a wait reads as something happening.
- **A board's sideways scrollbar sat under its tallest column:** the row of columns fills the board's panel, so the scrollbar is at the panel's bottom.
- **Installing a library from the registry left no audit entry:** Admin -> Libraries' install now writes one ("Library slugs installed from the registry as slugs@1.2.3").
- **A task's Say something box took one line:** Shift+Enter sent the message. It now starts a new line, as in a chat, and the box grows with what is written; Enter still sends.
- **A task mid-turn when the server restarted read Working for ever:** it kept the status RUNNING and nothing took another turn - on 2026-12-20 an upgrade left three tasks like that for an hour. A task a restart cuts off now carries on from its log: a turn the stop interrupted is no longer written down as the model failing, and is not counted against its turns; the engine takes the task up when it starts again, also when the application context is only stopped and started in place; and on Temporal a turn lost with its worker is noticed by a heartbeat (the step heartbeat setting, 30 s) and asked again instead of ending the workflow. The sweep that handed over tasks left QUEUED now also hands over tasks left RUNNING with nothing carrying them, so the list does not show Working for a task nothing is running. The agent is told in its next turn that the server restarted and that its box sessions may be gone. Nothing to do.
- **A box's page says who holds each session:** the sessions table has a Task column, linking the task a session works for, and a Branch column, beside the agent and the last activity - so when a box is full a person can tell a task in the middle of a build from one that ended an hour ago. The branch is read after an agent's git commands and kept on the session as the label `orknux.branch`, the task as `orknux.task`; nothing is added to the database. For a script: `taskId`, `taskTitle`, `taskStatus`, `taskUrl` and `branch` on `boxSessions`.
- **`orkbox_list` no longer says a full box has room.** An orkbox server from before idle sessions stopped counting refuses on every open session, and was counted here as a newer one is - so a box with twelve sessions open and three working read "9 free" while it refused every `orkbox_open`. A box seen to refuse with room counted is counted its own way from then on, until this server restarts or the box takes more sessions than its limit.
- **A box session lost when its box restarted is said in words.** A box server keeps its sessions in memory, so a restart drops them, and the next tool call answered "No session ses_..." - an id the agent was never shown. It now reads "Box session 43 no longer exists - box dev was restarted ... Open a new one with orkbox_open", on every box tool and still under the code `session_not_found`, the session is recorded as stopped rather than left reading ready, and `orkbox_sessions` no longer lists it.
- **OpenAI providers can use the Responses API:** an OpenAI provider now chooses its chat API, Responses or Chat completions, as an Azure one does - on the provider's page, in `createModelProvider`/`updateModelProvider` and in `modelProvider`. Left unset, a request that carries tools and asks for reasoning goes over Responses on OpenAI's own host, where the newest models refuse that pairing over chat completions (`Function tools with reasoning_effort are not supported ... use /v1/responses`); every other request stays on chat completions. Anywhere else, a 400 with that wording is asked again once over Responses and the model is remembered until the server restarts. Nothing changes for an installation that does not use a reasoning effort with tools, and an agent set to `none` as a stopgap can have its effort back.
- **A provider with no credits left is no longer treated as a rate limit.** OpenAI's 429 `insufficient_quota` ("You have no credits remaining"), Anthropic's "credit balance is too low" and Gemini's `RESOURCE_EXHAUSTED` with billing wording were waited out and asked again - five times, two minutes apart on a task - for something that cannot succeed until a person adds money. The call is now made once and fails for good, saying so ("OpenAI has no credits left for this key - add credits, then ask again.") with the provider's billing link where it gave one; a task stops waiting on it and a chat turn ends with it. A real rate limit - a 429 without that wording, or with a Retry-After - still waits and retries as before.
- **A live stream no longer fails to open now and then.** A chat's answer, a task's page, a group chat, a live editor and a workflow's live room each open a stream whose first frame was written by one thread while another was still writing the response's security headers; most of the time a header went out twice, and occasionally the connection was closed with no answer at all. The response is now committed before the stream is handed over, so its headers are written once.
- **A task's log said a person's answer was something the task asked:** the line an answer to a task's question left in "What it is doing" read as `ASKED · task` - the word describing the agent's act rather than the person's, and the machinery's name where theirs belongs. An answer, a Say something message and the prompt are now drawn as what a person said, labelled Answered, Said and Prompt, and the server records an answer and an approval under the name of whoever gave it rather than under `task`, as a message sent unasked for already was.

## 1.7.0

### ✨ Added

- **Chat with a model directly:** the chat's picker has a Models group listing the workspace's chat models. Picking one puts the chat on that model alone - no agent, and no tools, skills, memory or instructions - and the button above the chat names the model with its provider's mark. Nothing is added to the Agents page. A chat moves between a model and an agent at any point. The picker is taller, and each agent in it names the provider its model is on. For a script: `chooseChatModel(id, modelId)`, and `modelId` on `startChat`.
- **Google Gemini providers:** a new provider type, through Google's OpenAI-compatible endpoint (filled in for you) with your API key. Chat, streaming, tool calls - Gemini 3's thought signatures are kept across rounds - reasoning effort and model listing work; speech, transcription, image and video models are refused under it, since Google does not serve them there.
- **Providers and agents carry the vendor's mark:** the providers table, each model's provider, the provider form, Add Model and quick actions show Anthropic's, OpenAI's, Gemini's or Ollama's mark, and initials for the types with none. An agent with no icon of its own is drawn with its model's provider's mark wherever it appears - chats, channels, the chat list, the picker, the subagent panel, an issue's thread - rather than the same chip for every agent. My Claude Code keeps Claude's mark and people keep their initials.
- **Add Model fills in what the provider says:** picking a model from Choose from... fills its name, and the context window and maximum output that Anthropic's Models API and Google's model list give for it; every pick fills them again except a box you typed in, and the list puts the models of the chosen Type first. Test Connection fills the same into a model already added where they are empty. Prices are typed by hand, as before.
- **Finding providers:** Ctrl+Q finds a model provider by name or type, and Available Models has a Provider filter beside Type.
- **Model usage report:** Admin → Reports → Models shows tokens, calls, cost, sessions and people per model, with the period and workspace filters, a chart by day and CSV/xlsx export. The Model (regex) box narrows it - and the Usage report's chart - to models whose name or id matches, ignoring case; a pattern that cannot be read, or would take too long, is refused in words.
- **Tokens per tool in the Tools report:** Admin → Reports → Tools shows, estimated, in all and per call, the tokens the model wrote to call each tool, the tokens its answers put into the conversation (read again on every later round), and what its definition costs on every request it is offered in. Each heading says on hover what it counts.
- **Embedded skills:** beside Offer and Always, a skill can be marked Embedded on an agent's Skills tab: its whole page is written into the agent's instructions, so it is followed without being loaded. Each embedded skill shows its size; past Admin → Settings → Limits → Embedded skills (`ORKNUX_TUNING_EMBEDDED_SKILLS_CHARACTERS`, 20,000 characters per agent) the rest are named and loaded as Always ones are.
- **Set up a connection from the chat:** an agent that needs a connection offers one with `connection_offer` (a new built-in, at Offer) - a card in the chat filled in with the kind, address and settings it proposes and how to get the credential. You put the credential in (hidden, with the eye toggle, or a workspace secret), Test, Create; the connection is made and given to the agent, where you may change it. The agent never sees the credential. Outside an Orknux chat it sends a link to Integrations with the form filled in.
- **Agents ask for skill catalogs, models and agents:** `tools_request` - offered to agents with May ask for tools on, as before - now also asks for a skill catalog (`!boxes` for a skill in a catalog the agent lacks is answered with which catalog it is in, rather than "there is no such command"), for models to create subagents on and for agents to consult, on the same card as tools. Accept gives them to the agent from that conversation on, so "use gemini as a helper" becomes a request rather than "there is no such agent". Existing agents' settings are unchanged.
- **Agents and boxes:** an agent with no box is told which boxes the workspace can give it and to ask with `tools_request` when a task needs a shell, rather than saying it cannot build or test; and `agent_create` lends a helper any box the creating agent holds, with the box's tools.
- **One notice when an agent's permissions change mid-conversation:** a change to what an agent holds - from its settings page, a request accepted elsewhere or `orknux_update_agent` - reaches its open conversations as one message listing what was added and removed, and what was added can be used at once.
- **Subagents and boxes beside the chat:** a panel on the right of a chat lists the subagents the conversation started - working, waiting, done, failed or stopped, with model, provider, tokens and a line on what each is doing; a click opens its last steps - and the boxes it used with each session's last command, each linking to its page. It collapses to a rail and drags wider, and both are remembered.
- **The message box:** code or terminal output pasted in arrives fenced, with its language where it is plain (Ctrl+Z straight after keeps the raw paste, Shift while pasting pastes raw), and a fenced block is drawn as a band with its backticks dimmed. /goal, /workflow and the other slash commands, and !skill for a skill the agent can load, are highlighted; a path like /usr is not. Accept, Allow, a reaction, Copy and the other buttons no longer take the cursor out of the box.
- **A chat's goal reads as a card:** the status as a pill, the iteration with a bar, the goal and its condition, and the reviewer's feedback at reading size - and a finished goal can be dismissed.
- **Copy on a message sent mid-turn, and none on an unfinished answer:** a message written while the agent worked can be copied once read; Copy, Speak and Again wait for an answer to be finished.
- **What a task cost, on its page:** a task's header says what it has spent - tokens, cached tokens and cost, as the chat says it - and moves while it works, links to the task's session, and offers Continue in chat once it has stopped. A question the task asks is drawn as Markdown. For a script: `spent` on `Task`.
- **An issue query can start with WHERE:** `WHERE status = Open AND assignee = currentUser()` reads as the same query without it; the editor offers and highlights it.
- **Channels show who has read what:** under each message, the faces of who has read it - people as they read, you included, agents as soon as they take the message in, even when they then have nothing to add. Beside "is working…" the channel shows which agent "is reading…" and which are "waiting to answer", so a second agent named in the same message no longer looks forgotten.
- **Reactions in channels:** an emoji under a message, from a person or from an agent (`chat_react`, a new built-in at Offer), so "Done." and "Thanks!" need not be lines of their own; the channel's agents read them beside the message.
- **A channel's message box has the chat's menus:** `/` opens the server's commands (/workflow, /issue, /runs, /schedules), the command marker opens the skills once an agent is in the channel, `@` the names, and a Completion model, where the workspace has one, suggests as you pause.
- **My Claude Code does more, with the orknux-claude plugin 1.4.0:** a file attached in a My Claude Code chat reaches Claude Code, downloaded by the plugin into `~/.orknux/claude-files/<chat>/` through a link for that plugin only, used once and lasting 30 minutes (`ORKNUX_TUNING_CLAUDE_CODE_FILE_MINUTES`); a message sent while Claude Code works goes straight to it, marked delivered; under the waiting turn the chat shows what Claude Code is running, says "hasn't picked this up yet" after a few seconds unread (`ORKNUX_TUNING_CLAUDE_CODE_UNREAD_SECONDS`, 4), and ends the turn when Claude Code stops without a reply; a question Claude Code asks is drawn as buttons, the card an agent's question is, rather than a lettered list; and a Claude Code session started again reads the chat it missed through the plugin's `history` tool, a page of at most `ORKNUX_TUNING_CLAUDE_CODE_HISTORY_MESSAGES` (50) messages with known credential shapes masked. Files and activity come with plugin 1.2.0, buttons with 1.3.0, history with 1.4.0; an older plugin keeps working without them, and is told in words that files cannot be sent.
- **!claude in a Slack direct message:** writing `!claude` switches that thread to your own Claude Code - every later message in it goes there, and its replies, permission questions with Allow / Deny included, come back into the thread - until `!claude off`. Only in a direct message, only for a linked Slack account, only to that person's own Claude Code.
- **Copy a session's transcript to the clipboard:** the Export dialog has Copy to clipboard beside Download: the transcript as text to read - one block per line, "[21:15:12] Builder: …", a tool's arguments with its answer, thinking with how long it took - following the page's search and kinds. A tool's arguments or answer past `ORKNUX_TUNING_SESSION_TRANSCRIPT_COPY_FIELD_CHARACTERS` (4,000 characters) is shortened, saying how much was left out, and the whole stops at a whole line past `ORKNUX_TUNING_SESSION_TRANSCRIPT_COPY_CHARACTERS` (20,000,000); both are under Admin → Settings → Limits. For a script: `GET /api/sessions/{id}/transcript.txt?search=&kinds=&zone=`.
- **The desktop app opens a link on the side:** right-clicking a link to an Orknux page offers Open link on the side - the window splits, the page you were on on the left and the link on the right, with a line to drag between them and a × to close the side; a link to the web still opens in the browser. A tab's right-click menu also has Refresh, which reloads that tab bypassing the cache.

### 🔧 Changed

- **Watchers is offered, no longer Always:** every agent's conversation began by loading the Watchers skill, a plain "hi" included. The agent's instructions now say in a few lines what a watcher is and to load the skill before setting one. Agents that had it at Always - every agent since 1.4 - move to Offer on upgrade; mark it Always again on an agent's Skills tab where you want the old behaviour.
- **Anthropic prompts are cached:** a request to an Anthropic model marks its instructions and conversation for Anthropic's prompt cache, which it does only when asked - a long chat is read every round at about a tenth of the input price. Until now nothing was cached, so an agent chat on Claude cost several times what it should have. Nothing to do.
- **Agents link to Orknux pages:** an agent sending somebody to a screen or setting gives it as a link to its full address - [Plugins](…/admin/plugins) rather than "Administration → Plugins" - built on Admin → Settings → Address. Set it if links show the address the server was started with (`localhost:8080`, say). The Slack link agents hand out follows the same setting, where it used to read only `ORKNUX_BASE_URL`.
- **In a channel, the agent you name with @ answers at once,** beside agents nobody named rather than behind them; those go after the named ones and read what they said, in a fresh random order each time, so the agent that joined first no longer always speaks first. An agent named while answering something else answers the mention when that turn ends. A question put to everyone - "hi all" with nobody named - is asked of every agent set to reply when it judges it should, told who is in the channel, so two agents in a channel with one person no longer both stay quiet.
- **A new provider's form fills itself in:** the address, where it is the same for everybody (Anthropic, OpenAI, Gemini) - changing the type swaps it, an address you typed is kept, and a type whose address is your own (Azure, Ollama, llama.cpp, Stable Diffusion) leaves the box empty with its example beside it - and the name, after the type, renamed with it unless you typed one. A disabled Test Connection says on hover what is missing.
- **Settings pages' titles above their menu:** on Agent Settings, Workspace Settings, Preferences, Admin Settings and a box's page, the breadcrumb and title run across the top, above the settings search and the form.


### 🐛 Fixed

- **Two things ended a Claude chat for good:** a single blank turn - a wake-up or an attachment with no words - made Anthropic refuse every later request ("user messages must have non-empty content"), and so did a tool call left without its result by a turn stopped mid-call or a message written while a tool ran ("tool_use ids were found without tool_result blocks"). Blank turns are left out of what is sent, and every call is answered in the next message.
- **A Claude tool call being written showed "0 chars" until it was whole:** Anthropic holds a tool's input back unless asked to stream it, and streamed requests now ask. A call cut off at the output limit is refused in words rather than run with half its arguments.
- **An agent's skill tools could be missing from its first request:** an agent with a skill at Always and its built-ins at Offer under a ceiling was sent no tools at all while told to load the skill, and spent its first round loading `skill_load`. The skill tools and `finish_answer` are always carried now.
- **A task could not be given a box, and a chat carrying on a task's session could not ask for anything.** A task now asks for a box by its label, and approving it adds the box to the agent's own Boxes, as accepting a chat's `tools_request` does: the task has the box tools from its next turn, and later tasks and chats have them without asking. A request for a tool nobody could be given is refused in words rather than put to a person. A chat continuing a task's session is offered `tools_request` like any chat.
- **A box never deletes through a link:** cleaning up a local box session's folder went through a Windows directory junction inside it and emptied the folder it pointed to - an agent's repository clones were lost when the local box restarted. Links are now removed, never followed.
- **An issue's thread drew agents as initials and `@names` as plain text:** an agent that comments, is assigned or appears in the history is drawn with its provider's mark; `@name` - a display name, a username or an agent - is drawn as a mention, and tinted while typed; a username after `@` now notifies that person as a display name already did; Start by AI's announcement names who pressed it and links the task by its full address. A closed or reassigned issue lists its tasks in the side panel.
- **An agent named by another agent and not woken said why for six seconds only.** Once agents have answered each other as many times as allowed (3) since a person last wrote, an agent they name with @ is not woken, by design; the note saying so now stays under the messages until somebody writes, names who named it, and is logged.
- **Channels drew long answers badly:** a channel opened above its newest line and now opens, and stays, at its very end while Markdown and pictures lay out, until the reader scrolls up; an agent's Markdown no longer has an empty line around every paragraph, heading and list item; and notices ("started the channel", "had nothing to add") are outlined with an info mark and stand apart from messages.
- **My Claude Code replies went missing until a reload:** a reply that arrived with no turn waiting, one sent while a turn was still open, or a reply and a question sent one after the other could be missed by the page, and two replies landing at once could overwrite each other. Writes into a Claude Code thread go one at a time, and the page follows every turn in order. The orknux-claude plugin 1.3.0 also exits when Claude Code does; an older one could outlive it and swallow the next message.
- **A long turn ran out of rate-limit waits it never used up:** the count of waits for a provider's rate limit (`ORKNUX_TUNING_MODEL_RATE_LIMIT_RETRIES`) went on adding up across the whole turn, so a task that was refused now and then hours apart failed at "5 of 5". It starts over after every round the provider answers.
- **Pinned documents and wireframes were all called "Document editor" or "Wireframe editor":** a pin is named after what is open.

## 1.6.3


### 🐛 Fixed

- **1.6.2 was tagged but never published:** one test asked orknux.ai where the Chrome extension is installed from, and the day orknux.ai began answering, it was handed the Web Store's link instead of the one it expected. No test reaches orknux.ai now. Everything under 1.6.2 below ships in 1.6.3 - upgrade from 1.6.1 straight to it.
- **Anthropic providers can be tested and their models listed:** Test Connection and the Add Model dialog answered "'MissingNode' method `stringValue()` cannot convert value <missing>" for every Anthropic key, because Anthropic's model list has no `owned_by` field and reading it threw.

## 1.6.2

### ✨ Added

- **Export a session with its scratchpads:** the session page's Export opens a dialog. The transcript (.csv) is ticked, following the page's search and kinds as before; where the session has scratchpads they can be ticked too, each pad chosen in a list with Select all / none, a filter, sizes, folders kept or dropped and only the session's own. The transcript alone is the .csv as before, the pads alone a .zip of them, both one .zip with `transcript.csv` at the top and the pads under `scratchpads/`. Pictures and PDFs come out as files.
- **Slack's Home tab says whether you are linked:** opening the app in Slack shows *Linked to Orknux* with your account, the server and since when, plus whether your Chrome extension, Orknux for Windows or Linux and My Claude Code are connected, or *Not linked* with the one-time **Link my account** button. **Needs two settings on an existing Slack app** (api.slack.com → your app): *App Home* → turn on **Home Tab**, and *Event Subscriptions* → *Subscribe to bot events* → add **`app_home_opened`**, then reinstall the app to the workspace. Without them the tab stays as Slack draws it and nothing else changes.
- **Let Claude Code set itself up:** the Claude Code guide, and a chat whose Claude Code isn't connected, offer one line to paste into any Claude Code session. It sends Claude to this server's own setup guide (`/clients/claude/setup.md`, public, holding no secret) with a fresh pairing link, and Claude installs Bun and the plugin, points it at this Orknux and leaves an `orknux-claude` command to start it with. The step-by-step guide stays beside it for anybody who would rather do it by hand, now with Windows and macOS/Linux tabs and the start command ready to copy in the not-connected answer.
- **Export and import memories:** the Memory page downloads one catalog, or every catalog you can open, as a .zip of Markdown files (a folder per catalog, a file per memory with its title, authors and dates at the top) or as one .csv. Import takes either back, or a CSV of your own with title and content columns, into the open catalog or a new one: new titles are added, changed ones updated, and optionally the memories the file does not hold are deleted.
- **Workflows keep memory catalogs in step:** a new Orknux workflow action, *Sync a memory catalog from a file*, does the import from a run: it takes the catalog, the file (CSV text, or a .zip or .csv as base64 or a data: address) and prune, and hands on how many memories it added, updated, left alone and deleted. It never reaches a private catalog. The limit on a file is Admin → Settings → Limits → Memory imports (`ORKNUX_TUNING_MEMORY_IMPORT_MB`, 25 MB).
- **Plugins can add pages:** a plugin may list its own pages under AI, Chat, Design, Explore, Flow, Workspace or Admin. Each is drawn in the interface's own card, with the plugin's HTML in a sandboxed frame that can reach nothing by itself and talks to the plugin only through the plugin's own answers. Admin pages are for administrators only. A plugin already loaded shows its pages once it is loaded again. An Admin page is told every workspace and may act in one it names, so a plugin can show what it keeps in each - the Slack plugin's Thread Links page does.
- **Microsoft Teams plugin 1.2.0:** an Admin page called Teams that builds the app package for a bot - manifest and icons - ready to upload to your organisation's app catalogue. Choose a classic Teams bot, or an agent for Copilot and Teams (Microsoft's custom engine agent, still in preview at Microsoft).
- **Teams bots as connections:** a new Microsoft Teams bot connection holds the bot's app ID, tenant and client secret, and its page shows the messaging endpoint to paste into the Azure Bot. Messages to the bot - direct, or an @mention in a channel or group chat - start the same Mention and Message triggers Slack's do, and the reply-in-thread action answers in Teams. Each message is believed only with Microsoft's signed token for that bot. Microsoft delivers over HTTPS from the internet, so the server has to be reachable at a public address.
- **Your computer from a Slack direct message:** an agent you write to in a direct message with the Orknux bot can use your computer through Orknux for Windows (or Linux), as it already could your Chrome, once your Slack account is linked - never from a channel, a private one included. With no computer connected, the bot posts Install Orknux for Windows and Pair my computer buttons there.
- **Pairing the Chrome extension without pasting:** with extension 1.0.10, opening a pairing link - from Preferences › Connected clients, or the one an agent sends in Slack - puts a badge on the extension's toolbar button; clicking it opens the side panel with "Connect to <server>?" and the link filled in, and one Connect pairs. The pairing page says so. Extension 1.0.8 and older still take the pasted link.
- **Link your Slack account:** Preferences › Slack links the Slack accounts you write from - send `link CODE` to the bot in a direct message, or press the **Link my account** button it offers and confirm on the page it opens. Each linked account is listed there with Unlink. The bot needs the `message.im` event and the `im:history` scope.
- **Your Chrome from a Slack direct message:** once linked, an agent you write to in a DM with the bot can use your own Chrome through the extension, as in Orknux's chat. Never from a channel, private ones included - the agent says it works only in a DM. Where something is missing, the bot posts buttons to link the account, install the extension or pair it.
- **Orknux Personal:** in your own chats and your Slack DMs, agents keep what you ask them to remember in a private catalog only you see (the Memory page draws it under *Private*, with a lock), and can use your own MCP servers - Workspace › Integrations › **Private MCP Servers**, added from the servers an administrator approves (Admin › Settings › Personal MCP servers) with your own token. Neither is ever used in a channel or a workflow.
- **Grant requests in Slack:** an agent in a DM that needs a grant it lacks asks with **Approve** and **Reject** buttons, which only a linked administrator of that workspace can press; a non-administrator is offered to ask an administrator, who is told in Orknux and in a Slack DM.
- **Box recipes per workspace:** AI › Boxes has a Recipes tab; a recipe made there belongs to that workspace alone, and a box can choose which recipes it uses in this workspace over the administrator's choice, unless Admin › Settings › *Workspaces choose box recipes* is off. A placeholder a recipe's text cannot fill is listed by what was written and underlined where it is.
- **A plugin keeps its own data per workspace:** a plugin granted `PLUGIN_STORE` has a small key-value store in each workspace, sized and counted. The Slack plugin uses it for threads an agent linked by posting from one into another.
- **Send it again to My Claude Code:** a message written while your Claude Code was not connected has **Send it again** under it; *Answer again* in such a chat asks your Claude Code, not a model. Its answers carry Claude's mark as the avatar.

### 🔧 Changed

- **An agent's model says which deployment it calls.** `orknux_agents` and `orknux_agent` now name the provider's model (`providerModel`) beside the model's own name, so an agent can tell which workspaces share a deployment, including through an admin workspace, which reads agents but not models.
- **`orknux_sessions` narrows to a day and reads on in pages.** `since`, `until` and `page`, in an admin workspace's list of another workspace's sessions too, so an agent asked about today's conversations can see all of them rather than the newest hundred.
- **The install links come from orknux.ai.** The Chrome extension's Install (the corner, and what an agent says) is the Chrome Web Store listing orknux.ai names, asked at most hourly, falling back to `https://orknux.ai/install/chrome`; Orknux for Windows' is `https://orknux.ai/install/windows`. `ORKNUX_CHROME_INSTALL_URL` pins your own - an internal store, a managed Chrome policy.
- **A Slack direct message's session is private.** It is shown to the person who wrote it and to administrators only; other members of the workspace no longer see it in the session list.


### 🐛 Fixed

- **An agent could not hand a file over where attachments are off, and did not know why.** With attachments switched off, `chat_attach_file` was simply missing, so an agent that had made a file searched, found nothing and told the person it could not be done. A tool search now finds it and says it is switched off and that an administrator turns attachments on under Admin → Settings → Attachments; calling it says the same, and nothing runs.
- **`code_run` could not call the chat's own tools.** A program's `orknux.tools.call` reached only the agent's own tools, so `zip_files`, `chat_attach_file` and the other tools a chat lends answered "There is no tool called …" while calling them directly worked. A program now reaches every tool its turn could call, by the same road and with the same refusals; it still cannot call `code_run` itself, ask another agent or ask the person.
- **Typing in a chat lagged on slower laptops.** Every keystroke re-formatted the time on each line and tool call and rebuilt the top bar's links, so the lag grew with the conversation. Typing now costs the same in a long chat as in an empty one; group chats are fixed too.
- **Quick actions did not find a plugin's pages.** A page a plugin adds - Teams' under Admin, for one - was in its section's menu but not in the box, which listed only the built-in pages. It is found by its title now, and an Admin page only by an administrator.
- **Doctor's Plugin parameters card was one long sentence.** It is a list now: each workspace, linking to its Plugins page, then each plugin, then the parameters it still needs.
- **Linking a Slack account didn't look done.** After the link arrived, the linking page kept its "Link your Slack account" heading, its instructions and a New code button. It now says "Slack account linked", naming the Slack account and your Orknux account, and offers nothing to link again. Preferences lists linked accounts as rows of their own instead of a line that read as part of the heading.
- **The bot answered a `link` sent in a thread at the top of the conversation.** It now answers in that thread; one written at the top is still answered at the top.
- **A chat waiting out a rate limit looked dead.** A rate-limited turn waits and asks again, up to five times and about six minutes, and the chat showed nothing while it did. It now says the provider is rate limiting the model, with a countdown to the next attempt and the provider's own words. If the last attempt fails, the reason stays under the question, after a reload too, with an Ask again link.
- **Small things on the Memory page and in the editor:** the import icon matches the others; an import shows it is working; *Showing N memories* sits on the toolbar's row; an empty catalog says so under its name; the Choose an action list uses the room below it; and a plugin action's declaration is no longer repeated in a node's panel.
- **A Chrome extension that disconnected stayed "connected" for up to a minute.** Extension 1.0.10 tells the server when it disconnects; one that simply stops is noticed within about a minute, and the Slack Home tab is drawn again either way.

## 1.6.1


### 🐛 Fixed

- **1.6.0 was tagged but never published:** the new tests for External Secrets each started a server of their own inside the test run, and on SQLite those pushed it past its memory before any image or jar was made. 1.6.1 is 1.6.0 with those tests sharing one - everything new in it is under 1.6.0 in CHANGELOG.md (https://github.com/orknux/orknux-server/blob/main/CHANGELOG.md) - so upgrade from 1.5.11 straight to it.

## 1.6.0

### ✨ Added

- A variable catalog can be kept in step with a HashiCorp Vault KV secret: each key becomes one of its secrets and follows Vault - added, changed, removed. Token, AppRole or Kubernetes sign-in, KV v1 or v2, namespaces; set from the key on the catalog's header, where every field explains itself and a stored token can be shown (the audit log records it).
- Admin -> External Secrets maps secrets the server holds into workspaces' secrets, from two sources with rules of their own: files in a mounted directory (`ORKNUX_FILE_SECRETS_DIR`, such as a Kubernetes Secret volume), matched by path, and environment variables the operator names (`ORKNUX_ENV_SECRETS`, `*` allowed), matched by name. A rule is a regular expression - coloured and checked as it is typed - or TypeScript; each shows how many it places and where each one goes, before anything is saved. The server's own settings, `ORKNUX_*` and `SPRING_*`, are never read.
- Sealed secrets: `ORKNUX_SEALED_SECRET_WORKSPACES` names workspaces whose Vault and External Secrets Orknux uses and nobody can read - administrators included. With any set, the server's own Kubernetes identity at Vault, its mounted files and its environment variables reach only those workspaces.

### 🔧 Changed

- The line saying what a model is writing in a chat is drawn in your accent colour, with a light running along the words, instead of a grey card that stood apart from the theme.


### 🐛 Fixed

- A Slack mention trigger now also answers direct messages to the bot. Slack sends no mention event in a DM, so writing to the bot directly started nothing; the Slack app needs the `message.im` event and the `im:history` scope for it (reinstall the app after adding them).
- An agent changing another agent's settings through its tools can now set every setting the agent form has, initiative among them; the tools take their settings from the API, so a setting added later is offered with it.
- A plugin's or a workspace's tool now tells the model each parameter's type - a list, a number, true or false - instead of declaring every one as text; a model shown Slack's attachments as text sent them as text, and the files did not reach the message.
- In Slack, somebody writing in a thread without naming the bot while it works no longer takes its "is typing…" away; the mark goes back on until the agent is done.
- A link a model writes in Slack's spelling, `<address|words>`, is drawn in a chat as a link carrying its words rather than a broken address followed by the rest of the sentence.

## 1.5.11


### 🐛 Fixed

- **1.5.8, 1.5.9 and 1.5.10 were tagged but never published:** in each, a test that depended on the order the suite ran in, or on the time of day it ran at, stopped the build before any image or jar was made. 1.5.11 is 1.5.8 with those tests fixed - everything new in it is under 1.5.8 in CHANGELOG.md (https://github.com/orknux/orknux-server/blob/main/CHANGELOG.md) - so upgrade from 1.5.7 straight to it.

## 1.5.10


### 🐛 Fixed

- **1.5.8 and 1.5.9 were tagged but never published:** in each, a test that depended on the order the suite ran in stopped the build before any image or jar was made. 1.5.10 is 1.5.8 with those tests fixed - everything new in it is under 1.5.8 in CHANGELOG.md (https://github.com/orknux/orknux-server/blob/main/CHANGELOG.md) - so upgrade from 1.5.7 straight to it.

## 1.5.9


### 🐛 Fixed

- **1.5.8 was tagged but never published:** a test that depended on the order the suite ran in stopped its build before any image or jar was made. 1.5.9 is 1.5.8 with that test fixed - everything new in it is under 1.5.8 in CHANGELOG.md (https://github.com/orknux/orknux-server/blob/main/CHANGELOG.md) - so upgrade from 1.5.7 straight to it.

## 1.5.8

### ✨ Added

- **Retry in the editors' chats** (documents, sheets, wireframes, diagrams, functions): the last thing you said can be asked again - from beside it, or from the error when an answer failed. The old answer is dropped, and the same words, files and selected lines go again.
- **Pinned filter in Feeds.** Beside the type chips, Pinned shows only the entries you bookmarked, together with the type, the list and the search; the address keeps it (`?pinned=1`).
- **Feeds filter by type - All · News · Audio · Video · Images** under the list's search, within whatever source, list or search is chosen, and each row wears its type's icon. The server decides the type as it reads an entry (an audio or video enclosure, a PeerTube video, a Pixelfed or fediverse picture post, a picture with only a caption), so *Mark all as read* and the digest follow the filter; the choice is remembered per browser and in the address (`?type=video`). Entries already held are typed by the upgrade, the ones carrying a picture at the first start after it.
- **Pinned pages.** The pin in the top bar, beside the manual and the bell, pins the page you are on - its whole address, query included - and turns filled, in the accent, while the page is pinned; pressing it again unpins it. *Pin this page* and *Unpin this page* are in Quick actions too. Pinned pages show at the left end of the strip along the bottom of every page, after a small *Pinned*, as chips with the page's icon and name on the same line as the version and the client pills, and the chip for the page open is lit; with nothing pinned that end of the strip is empty. Right-click a chip to rename it, move it left or right or unpin it, or drag it; what does not fit goes into a *+N* menu, and a phone shows icons only. Each person's own and kept on the server (`pagePins`), so they follow you across browsers and devices, up to 30; a pin to a workspace you can no longer open or a switched-off page is dimmed and says why.
- **Pages, and whole perspectives, can now be switched off - Admin Settings → Modules.** The first part of **Orknux Modular**, which is about an installation running only what it wants. Each perspective across the top (AI, Chat, Design, Explore, Flow, Workspace) is a module with its own switch, and so is every page under it (Research, Diagrams, Feeds; Documents, Sheets, Wireframes, Images, Videos; Workflows, Executions, Agents, Issues …); everything is on until switched, so an upgrade changes nothing. Off takes it out of everybody's top bar, menus, phone drawer and Quick actions - administrators' included - and its address shows *This page is switched off by your administrator*; its code is never even downloaded. An administrator can still open it by its address to check it, marked *Switched off for users*. For Chat, Channels, Documents, Sheets, Wireframes, Images, Videos, Research, Diagrams and Feeds the server also refuses the page's own API to anybody but an administrator, offers no agent or MCP client its `orknux_*` tools, and stops its background work (Feeds are not fetched; Research's modes are not seeded). The summary says at a glance what is off, and *Reset to all on* puts everything back. Every switch is in the workspace-wide audit log (*Module Feeds switched off for users*). The module registry behind it - each module's id, perspective, the API fields it owns, its tools, its background jobs and the setting its switch is held under - is the `modules` GraphQL query.
- **A selection in a document goes with what you ask its chat.** Select lines - part of one, several paragraphs, list items, table cells - and type in the chat beside the document: the lines are quoted over the box (*Selected: 2 lines*, the first few shown and *…N more* to open the rest, × to leave them out), stay quoted above your words in the conversation, and the model is told these are the lines you mean, which blocks hold them and to change only those - so *rewrite these*, *translate this* or *make this a table* acts on them alone. Where the document changed after you selected them, they are looked for again by their words. Ask AI on a document's page is told what is selected too. The lines stay highlighted in the document while you type in the chat, following any edit made elsewhere; pointing at the quote over the box highlights them more strongly, and pressing it scrolls the document back to them.
- **To-do lists in documents.** **To-do list** in the editor's bar, or `[ ] ` / `- [ ] ` typed at the start of a line, makes a list with a box before each item; a press ticks one, drawn struck through. The list buttons turn a bulleted, numbered or to-do list into one another, and the boxes go everywhere a document does - Markdown as `- [ ]` / `- [x]` both ways (export, import and the `orknux_*` document tools, so an agent reads and ticks items), a box in the PDF and the ODT, a version's history and the search.
- **Channels.** One conversation for several people and several agents, listed on the Chat page in a section of its own, **Channels**, above Chats (*+* starts one). People and agents are named with **@** - the composer offers the names as you type, and offers the workspace's people and agents who are not in it yet too, marked *invite* and *Person* or *Agent*, adding the one chosen. The channel is laid out as a chat with an agent is, composer included; **Members** adds anybody through one search field whose rows say Person or Agent; and an agent that could not answer says so in its own row, under the line it was answering. An agent is added to wait until it is **mentioned**, or to reply **when it judges it should**: one short yes-or-no call to its own model decides whether it takes a turn on a person's message, and an agent that finds it has nothing to add answers PASS, which nobody sees. Agents answer one at a time, each reading what the one before said. Everybody in the group sees every line as it is written, and **"<Agent> is working…"** above the composer opens what the agent is doing when clicked, or offers *Open session* and *Stop* on a right-click. Only the people in a group chat can read it; adding or removing somebody is in the workspace's audit log. **What happens in a channel is said in it**: a quiet line between the messages, on the left where they start, for its start (a new channel opens on *Alice started the channel*, not a blank page), somebody added - several at once in one line - removed or leaving, a rename, and an agent set to reply another way; stored with the channel (`groupChatNotices`, a `notice` frame live), so everybody in it sees them as they happen, after a reload, and from before they joined. They never count as unread and never wake an agent or spend the agents' allowance; an agent reads them among the messages as context. A direct conversation says when an agent is added or taken out, and nothing when one of the two hides it. The header counts in proper plurals - *1 person, 1 agent*.
- Two settings under Admin Settings → Limits keep it in hand: `group.chat.agent.replies` (`ORKNUX_TUNING_GROUP_CHAT_AGENT_REPLIES`, 3) is how many times agents may answer each other after a person writes - an agent named by another agent spends one, and only a person's message refills it, so two agents cannot talk for ever - and `group.chat.context.messages` (`ORKNUX_TUNING_GROUP_CHAT_CONTEXT_MESSAGES`, 60) is how much of the chat an agent reads, and `group.chat.follow.waiting` (`ORKNUX_TUNING_GROUP_CHAT_FOLLOW_WAITING`, 5000) how far behind a page open on a group chat may fall before it is dropped and reads the chat again. How many channels the sidebar lists before *Show all* is each person's own, under Preferences → *Channels Listed* (5).
- **Chats with a person.** The list a new chat picks what answers from offers the workspace's people after its agents, every row marked *Agent*, *Person* or with Claude Code's mark; choosing a person opens a direct conversation with them - or the one already there - listed under both people's **Chats** with the other's name and face, read live, counted as unread, and readable by the two of them alone (administrators included). It is a two-person channel underneath (`startDirectChat`, `directChats`, `GroupChat.direct`) and follows the Channels switch; nobody else can be added, an agent can, and each of the two may hide it for themselves until somebody writes in it again.
- **Feeds can summarize each article as it opens** - *Auto summarize* among the list's tools, off by default and remembered per browser; a summary kept already is shown rather than written again.
- **Feeds read aloud**, with the workspace's speech model: **Listen** reads an article as written, **Bulletin** has whoever summarizes retell it as a radio news item first - both in a player with pause, back and forward 15 seconds and a timeline to drag - and a speaker on a summary or the list's digest reads just that. Shown only where a speech model is set (Workspace settings → Voice).
- **Mastodon feed sources.** Explore → Feeds → *Add a source* → *Mastodon* reads a hashtag, an account's posts, or a server's local or federated timeline, through the server's public API with no account. Each post is an entry with its pictures, its boosts and favourites as its score and its replies as its comments; a content warning is the entry's title, and a boost is the post it boosted, never a second entry. The *Hashtag* and *Account* fields suggest what the chosen server holds as you type - a hashtag with its posts this week, an account with its followers once a whole name is typed, which is as far as Mastodon searches without signing in (`feed.fediverse.suggestions` rows). A server that shows its local or federated timeline only to signed-in accounts, as mastodon.social does, is said so once and in plain words, suggesting a hashtag or an account instead.
- **Lemmy feed sources.** *Add a source* → *Lemmy* reads a community (`technology`, or `technology@lemmy.ml` for one another server holds) sorted Hot, New or Top today, with no account. A link post opens on its article, a text post on its text, and *Open original* goes to the post; NSFW posts are left out. Once a server is filled in, the community field suggests its communities as you type - title, subscribers, and `name@host` for one from another server - and its biggest ones while the field is empty. A source can also read everything posted on its server or everything the server knows of, in more orders (Active, Scaled, and the top posts of the last hour to all time), and *Include posts marked sensitive* reads posts marked NSFW too, their pictures blurred until asked.
- **PieFed feed sources.** *Add a source* → *PieFed* (starting on piefed.social) reads a community (`technology`, or `technology@lemmy.world` for one another server holds) sorted Hot, New or Top today, with no account, through PieFed's Lemmy-shaped API - each post as a Lemmy one is, with its score and comments, and NSFW posts left out. The community field suggests the server's communities as you type, and a community the server has never heard of is said so. Besides a community it reads the server's own posts, everything it knows of, what is popular there, or one of its feeds or topics (suggested as you type), with the same orders and *Include posts marked sensitive* as Lemmy. Picture, gallery and video posts are shown as what they are, and a post with no title is titled by its first line. The *Add a source* kinds now sit four to a row.
- **Pixelfed feed sources.** *Add a source* → *Pixelfed* (starting on pixelfed.social) reads a hashtag's or an account's photo posts with no account - the two things a Pixelfed server shows without signing in, which the form says. Each post is an entry with its first photo beside its title; opened, the pane shows every photo with its description as alt text and the caption under them, likes as its score and replies as its comments. A content warning or a post marked sensitive is the entry's title with nothing of it in the list, and a reblog is the post it reblogged, never a second entry. The account field suggests an account once its whole name is typed, which is as far as Pixelfed searches without signing in; the hashtag field suggests as you type - from the hashtag's own page, the hashtags on the server's trending posts (offered while the field is empty), and past those a larger server's public hashtag search (`ORKNUX_FEED_HASHTAG_SERVER`, mastodon.social), each checked with the Pixelfed server and marked *Found on* where it could not be. A server that keeps its hashtags to its members says so once. A hashtag is read `feed.pixelfed.tag.pages` pages deep (`ORKNUX_TUNING_FEED_PIXELFED_TAG_PAGES`, 3, about nine posts a page).
- **PeerTube feed sources.** *Add a source* → *PeerTube* (starting on framatube.org) reads a channel's, an account's or a tag's videos, or the server's own or trending ones, with no account. Each video is an entry with its thumbnail beside its title, its length and views, its likes as its score and its comments; the pane shows the large thumbnail and a *Watch on* link to the video's page with its description - the video is not embedded, since the interface frames only its own server. The field suggests the server's channels, accounts as the owners of matching channels, and tags as you type - gathered from its trending, newest and matching videos, since PeerTube neither searches tags nor lists them, each with how many videos carry it (`feed.peertube.tag.videos`, 40 videos read, kept `feed.fediverse.tags.minutes`, 30). NSFW videos are left out.
- Both respect the servers' rate limits: a server that answers 429, or has spent its window, is not asked again until it says - a minute where it names no time - and the source shows why. Two settings under Admin Settings → Limits: `feed.fediverse.posts` (40) and `feed.fediverse.wait.seconds` (60).

- **Podcasts in Feeds.** An RSS feed whose items carry audio is read as a podcast: each episode keeps its audio's address, its length, artwork, season, number and explicit mark from the feed's iTunes tags, and a show with episodes is drawn with a podcast icon and gathered under **Podcasts** below *All*. An episode's row shows its artwork, how long it is (or how long is left) and a play button; its pane shows the artwork, the show's notes and a big **Play**. The player is docked along the bottom of every page, so it keeps playing while you read other entries or leave Feeds: play and pause, back 15 and forward 30 seconds, a timeline to drag, 0.75× to 2× speed, and lock-screen and headset controls on a phone. Where you stopped is kept on the server per person, so an episode resumes there on any device, and one played to the end is marked read. The audio is played by your browser straight from the show's own address. The built-in Content-Security-Policy now allows `https:` media for this and for the videos below (`media-src … https:`) - an installation that sets `ORKNUX_CONTENT_SECURITY_POLICY` itself has to add it there to play podcasts.

- **Videos play in Feeds.** A PeerTube entry, or an RSS entry carrying a video, plays in the article pane - from the video's own file, with the browser's own controls and full screen - instead of only linking away: the thumbnail is the player, a choice of size sits beside it where the server offers several (720p to begin with), and *Watch on* its server stays under it. A PeerTube video's files are asked of its server when the entry is opened; a live video, or a server that offers only a stream with no files, keeps the link alone. A podcast playing in the dock pauses while a video plays.
- **Pictures open full size.** Any picture in a feed's article pane - an article's, a Pixelfed post's photos, an episode's artwork - opens over the page on a click: fitted to the window with its description under it, the arrow keys, the buttons either side or a swipe on a phone stepping through the pane's other pictures, and Escape, a click beside it or × closing it. It is the viewer the manual's pictures already open in, which can also zoom and save.

- **Lists of feed sources.** Explore → Feeds groups your sources into lists, like folders: *New list* at the foot of the rail makes one, a source is dragged onto a list - or filed with *Move to list* over the entries, which is how it is done on a phone - a list folds by its chevron, and choosing it reads all of its sources together, as *All* does for everything. Everybody starts with a default list named after them, which holds every source of theirs not placed elsewhere and can be renamed but not removed; removing another list puts its sources back there. *Edit the list* (its pencil) renames it and shares it: **Visible to everybody in the workspace**. A shared list is drawn for everybody else with its owner's name, its sources read by them all; only its owner, or an administrator of the workspace, renames, shares or removes it, and only its owner fills it. Anybody can file a source they see into lists of their own.
- **A block list or an allow list for feed sources.** Admin → Settings → *Feed sources* keeps RSS addresses and fediverse servers out of Feeds - or lets in only those listed - for every workspace: a rule names a domain with its subdomains, a fediverse server, or an address prefix, for every kind or one, with a note that is what a refused person reads. Adding (every kind, Discover, Recommended, OPML, a workspace import or copy), previews, suggestions and the clock all obey it; a source already kept that a rule stops is no longer read and says why, its entries staying readable, and the section says how many existing sources a rule stops before it is saved. A tester answers whether an address would be allowed and by which rule.

### 🔧 Changed

- **Clear chat asks first** in the editors' chats, so a stray click no longer throws a conversation away.
- **The chat switch is now the Chat perspective's switch under Admin Settings → Modules**, and the old *Chat* switch is gone from the Chat section. On upgrade an installation that had chat switched off keeps it off - the stored value is moved to the new switch (migration V741 / SQLite V420) - and `ORKNUX_CHAT_ENABLED=false` still keeps chat off whatever the screen says. One difference: an administrator can now still open a switched-off chat by its address, to check it, where before chat was refused to everybody. The `setChatEnabled` mutation and the `chatEnabled` field still work, and press and read the same switch.
- **Feeds read pages of up to 30 MB** (it was 5), so a long-running podcast, whose feed lists every episode it ever made, can be added. It is *The largest feed or article page read* under Admin Settings → Limits → Feeds (`ORKNUX_TUNING_FEED_PAGE_MB`); an installation that set it keeps its own number.
- **The interface loads several times faster, most of all on a phone.** It was one eleven-megabyte script, sent uncompressed and read in full before anything was drawn; each page is now fetched when it is opened, and scripts and API answers are sent compressed. On an emulated mid-range phone on a 4G connection, the sign-in screen appears in under a second instead of eleven and a half, a chat is ready in about 2.3 seconds instead of 12, and the first load is about 0.4–0.9 MB instead of 11.4 MB. `ORKNUX_HTTP_COMPRESSION=false` turns compression of API answers off where a proxy in front already compresses; nothing to do on upgrade.
- **The chat list's *+ New* moved.** The chats you have with agents are under **Chats** (it was *Recent*), and each section - Channels and Chats - has its own *+ New*.
- **Reddit is no longer a feed source.** Reddit closed its pages and feeds to readers who do not sign in and approves no new API apps, so *Add a source* no longer offers it and the server no longer reads it. **Existing Reddit sources are kept** with every entry they read and anybody's read marks and bookmarks: they are marked as not read, say why, and are never fetched again - remove them when their entries are no longer wanted. Nothing in the database is deleted or rewritten, so rolling back to 1.5.7 finds them as they were. A workspace copy or export leaves them out. The GraphQL `feedRedditPreview`, `workspaceReddit` and `setWorkspaceReddit` and the Reddit fields of a feed source are gone; `REDDIT` stays in `FeedSourceKind`, deprecated, for the sources that remain. The **Reddit connection** under Integrations stays, with its Test.
- **The interface works on a phone.** Below 900px wide the top bar keeps a menu button, the search as an icon, the workspace's badge, the bell and the avatar; the sections and each page's own menu (Admin, the workspace, the chat list) open in a drawer from that button and close on the way out; the footer's client pills and *Ask AI* are icons; tables scroll sideways inside their box, filters and buttons wrap, catalogs become a row of chips, and a feed article opens over the whole screen with a *Back* button. Wider windows are unchanged.

- **Who sees a feed source is decided by its list.** A source is seen - with its entries - by everybody in the workspace when the list its adder keeps it in is shared, and by them alone otherwise; there is no setting on a source. A new source lands in the list being read, or the default list, which starts private, and *Add a source* says which and whether it is shared. Sharing a list shares the sources in it, making it private hides them again, and moving a source into another list gives it that list's visibility - moving a shared source into a private list asks first, since it disappears for everybody else, wherever they had filed it. Only a source's adder, or an administrator of the workspace while it is shared, edits or removes it. The agents' `orknux_feeds` and `orknux_feed_items`, Quick Chat and the OPML export follow the same rule; an agent working with nobody signed in reads shared sources only. The workspace's audit log names a private source or list only as *a private feed source* or *a private feed list*. **On upgrade nobody loses anything they could read:** every existing source stays visible to the workspace, placed in a new shared list, *Shared feeds*, of the person who added it (always recorded) - each adder gets one per workspace. From then on only that person, or an administrator of the workspace, can rename, change or remove it; anybody else who could before can no longer. To make one private, its adder moves it into a private list. A workspace export or copy carries every source and every person's lists as they were.


### 🐛 Fixed

- **A link to a setting lands on it and stays there.** Admin Settings opened at the right section, then sections that load after it - Modules, Feed sources - pushed it out of view; it is now held in place while the page settles, until you scroll.
- **Asking about selected lines no longer marks the whole document** while the model works: the violet band sits on the selected lines until its first save shows where it wrote.
- **Dictating silence is no longer an error.** A recording with nobody speaking in it used to show "answered something that was not a transcript" in red; now nothing is added and nothing is said.
- **Ask AI answers about the page you are on now**, not the one the conversation started on: each question is marked with the page it was asked on, and a document open in the editor is named as what "this" means. Asked "what do I see here?" on a document after questions about the feeds, it answered about the feeds.
- **A feed entry that is a picture - a comic, a photo - opens on the picture.** Its page was read for an article instead, and on xkcd that was the footer's joke about Netscape; an entry whose feed carries a picture and only a caption now shows what the feed carries when the page gives no picture.
- A plugin's skill keeps the id its plugin declares; it was always given one made from its name, so a graph or command naming the declared id found nothing.
- **A chat answers one turn at a time.** A message sent just as the agent woke for something else - a reminder, an answer it asked for, a message that arrived after its last round - started a second turn beside the first, and a page open on the chat drew every line of both. It now goes into the running turn, as a message written mid-turn does.
- **A group chat's agent sessions are private to the group chat.** Each agent's session holds what everybody in the group chat said, and anybody who could see the workspace could open it from Sessions; now only the group chat's members and administrators can, and deleting a group chat deletes those sessions.
- **Files opened in Orknux from the desktop app name the one left out straight away.** A file the app could not read was said only once the others had finished uploading, so while they went - for as long as a large file took - nothing said it had been left out.
- **A group chat agent answers a reminder or an answer it was waiting for** even when the last message is its own, and when it arrives while the agent is still working; both were dropped, and nothing woke it again.
- **A message sent into a chat's woken turn just as it finished is answered.** It waited unread until somebody wrote again.
- **One turn at a time on every door into a chat.** A send through the API, a message into a chat whose model cannot read mid-turn, or a Claude Code reply could still start a second turn beside a running one; the send is now refused with "This chat is answering already" instead.
- **A Mastodon or Lemmy source in an imported workspace file that does not say what it reads is left out with a note**, rather than failing the whole import.
- **A Mastodon or Lemmy server that sends its answer slowly is given up on** after the feed fetch time (`feed.fetch.seconds`), rather than holding the feed reader as long as it likes.
- **An article's pictures are no longer dimmed in the light theme.** The theme's rule that darkens icons reached every picture in the reading pane too, showing a photo at under half its brightness.
- **A model's thinking that arrives in one fast frame** is shown as thinking; it measured 0 ms and was drawn as none.
- **A chat's "The server could not be reached" line clears itself** once the server answers again; only a bare network error did before, and this sentence stayed under a chat that was working.
- **A watcher can wait for your computer or browser** - an agent asked to notice when Orknux for Windows or the Chrome extension connects could not set a watcher on `desktop_windows` or a `browser_*` tool, because they are lent per conversation rather than on its list.

## 1.5.7

### ✨ Added

- **Kanban boards from a query.** Workspace → Issues has a menu beside the list - Issues, then every board, then *+ New board*. A board is a query written the way Jira's JQL is (`status != Closed AND assignee = currentUser() ORDER BY updated DESC`), drawn as a column per status; dragging a card moves its issue. The query sits under *Board settings*, coloured as it is typed and completed from the workspace's statuses, types, labels and people. Columns can be renamed, reordered, added and removed in place - they are the workspace's statuses, so the tracker changes with them.
- **An agent's initiative**: *Default*, *Passive* (does what was asked, and asks before going further) or *Active* (keeps checking and trying until the goal is reached, still asking before anything dangerous), on the agent and, overriding it, on a workflow's agent node.
- **Agents can notify a person** - "remind me in an hour" - with `notify_person`: a note in the bell, an e-mail where mail is set up, and a push notification on any device turned on under *Preferences → Notifications on this device*. Push needs the server reached over HTTPS.
- **SMPP connections**, and `sms_send` for an agent given one.
- **Copy a connection** from its row on the Integrations page, every field and credential included.
- **`/schedules`** in a chat lists what will run later in the workspace: agents' schedules, the reminders agents set, and scheduled triggers with their next run. Every slash command's answer is now a table or a linked line rather than raw JSON.
- **In Slack, `/goal`** (or `!goal`) sets a goal on a thread as in a chat, and **an agent's multiple-choice question arrives as buttons**. The buttons need *Interactivity* switched on in the Slack app; no new scope.
- **`orknux_create_connection`** lets an agent add a connection the way the Integrations page does. It starts hidden on every agent, existing and new; switch it on per agent.
- **The admin workspace's agent can make workspaces**, where *Make new workspaces* is switched on in its admin tools - off by default.
- **Agents can read an attached SQLite database** - `sqlite_tables` and `sqlite_query`, one read-only `SELECT` at a time - starting at Offer.
- **A chat shows what it has cost** beside its token count, the agents it asked included.
- **A file going up from the chat shows its progress**, and a file over the upload limit says so with a link to the setting.
- **Admin Settings' menu is three levels deep** - section, group, setting - can be widened by dragging its edge, keeps its search box at the top, and its search narrows to single settings. A setting can be linked to by its address, which opens and marks it.
- **Recommended feeds link to their site**, and a feed's preview links to the feed and the site.
- **A report link opened signed out goes to the sign-in page and back** to the report, instead of an HTTP 401 page.

### 🔧 Changed

- **Large stored files are held to a share of the server's memory.** A file read into `code_run`, a plugin or a box counts against *Large files' share of the heap* (30%); one that would not fit waits, then is refused in words pointing at `orkbox_import`, instead of the server running out of memory. `orkbox_import` takes any single file now, not only archives.
- **`code_run` has its own statement count, none by default**, so its time limit (300 seconds) is what stops a program; set *How many statements a program an agent runs with code_run may execute* to bring a count back.
- **The sandboxes' limits are on Admin Settings**: how long a function or tool may run, and how many statements a function, tool or plugin may execute. Each starts from `ORKNUX_SCRIPT_TIMEOUT_MILLIS`, `ORKNUX_SCRIPT_STATEMENT_LIMIT` and `ORKNUX_PLUGIN_STATEMENT_LIMIT`, so an installation that set them keeps its numbers; a change takes the next run, with no restart. The ZIP limits are settings too.
- **A rate-limited model turn is waited out** - 15 seconds doubling to 2 minutes, 5 times - in a chat, a task and an asked agent alike, and an asked agent whose model is briefly unreachable is tried again before it "could not answer". Both are settings under Limits → Agents.
- **Slack's "is typing…" stays on** while asked agents work and through every turn of a goal, and the session records the channel beside who wrote.
- **Folded thinking and tool rows in a chat are slimmer** - as wide as what they say, tinted rather than boxed, dimmer until pointed at - and evenly spaced, and an opened one is as wide as the answers; your own messages are darker, and no longer repeat "Attached: …" under the file they sent.
- **A page opened signed out redirects to sign-in** (`302` to `/login?from=…`); the API still answers `401`.


### 🐛 Fixed

- **A `code_run` program stopped by its statement limit said "the sandbox failed inside itself - running it again may work"**, an `IllegalMonitorStateException` from GraalPy's top-level handler hiding the real stop; it now says how many statements it ran.
- **`code_run` reaching something the sandbox does not have** is told so, with what it can use instead, rather than a bare `SecurityException`.
- **Enter on a slash command typed in full runs it**, instead of completing it into itself.
- **Each group under Admin Settings → Limits appears once**; a section whose settings the server lists apart was drawn two and three times.
- **Admin Reports' Tools and Boxes search** finds what its box says it does.

## 1.5.6

The same product as 1.5.5, which was published in full; this release brings the browser suite back in line with it.


### 🐛 Fixed

- The browser checks follow what 1.5.4 and 1.5.5 changed: Test Connection on an MCP server and its status beside the button, the Block state in a tool's cycle, a new Slack trigger showing that the bot is working, the key question when an administrator exports a provider, the ninth admin workspace tool, and the skills list's catalog in its address.

## 1.5.5

### ✨ Added

- **Tools and Boxes reports.** Admin → Reports lists which agents called which tool, and which agents opened which box, one row per tool (or box), agent and workspace; a row opens to its sessions, each a link to its transcript. Tools can be narrowed by where they come from - built in, a workspace's own, each plugin, MCP servers.
- **Every report exports as CSV or .xlsx** - Usage, Ratings, Errors, Flags, Tools and Boxes - every row under the filters shown, not only the page on screen.
- **A recipe parameter can differ from box to box.** Where an agent meets a recipe on more than one box, each box's parameter has *Overwrite*: off, the boxes share one value; on, that box has its own.
- **A recipe can hold its secret parameter's value**, typed on the recipe's page: stored encrypted, never sent back, shown only through its eye (audited), and given to every agent that sets none of its own.
- **The recipe editor completes and checks parameters.** Typing `{{` offers the recipe's parameters, mistakes are listed under the text by line, and parameters are coloured in the text.
- **Recipe parameters can read a secret another workspace lends.**
- **A model provider can be exported with its API key**, sealed with a password the import asks for.
- **Templates can be filtered by type and by source** - custom, plugin or built in.
- **An admin workspace's agents can change other workspaces' agents**, where *Change other workspaces' agents* is switched on in its admin tools - off by default.

### 🔧 Changed

- **Slack triggers show that the bot is working by default**, and the upgrade switches it on for every existing Slack trigger; untick *Show that the bot is working* on a trigger to keep it quiet. The mark now stays through a whole run, goes while the agent sleeps or has finished, and comes back when it wakes.
- **Test Connection is in the bottom bar** on a model provider, a connection and an MCP server, beside Discard, with what the last test found right before it. An MCP server's *Check* is now *Test Connection*.
- **The recipes on an agent's boxes are listed five at a time**, scrolling to the rest, with a handle to drag the list taller; each recipe's parameters are folded under it.
- **An agent asking what its session cost is told the currency** - US dollars.


### 🐛 Fixed

- **An agent reads a long recipe whole.** `orkbox_recipe` answers were cut in what a later turn of the conversation remembered, so an agent following a long recipe from Slack lost its end; they are kept whole, and a recipe too long for one answer can be read by its lines.
- **A box's Details work with a token typed but not yet saved**, as Test connection did; before, only Save made them work.
- **A recipe's parameters opened on an agent's settings are no longer cut off** by the edge of the list.
- **A hint near the bottom of a page opens upward**, above the save bar, instead of under it; the recipe editor's says `{{param:name}}`.

## 1.5.4

1.5.3 was tagged but never published: its build stopped on two tests, fixed here. Everything below is new since 1.5.2.

### ✨ Added

- **Links in sheets.** An address typed into a cell is a link, Ctrl+click opens it, Ctrl+K inserts one with words of its own, and `=HYPERLINK` works; links survive .xlsx export and import, and an agent reading the sheet is told where each leads.
- **A tool can be Blocked for an agent.** The last state on a tool's row: the tool is out of the agent's grant, and neither a chat nor a task can ask for it.
- **A workspace export says what it holds.** Chat history, memories and feeds can be ticked in, and *Include credentials* seals every key and token with a password the import asks for. A file holding any of these is format version 2, which older installations refuse.
- **Slack shows that the bot is working.** A Slack trigger's *Show that the bot is working* puts "is typing…" under the message, or an ⏳ where the app has no Agents & AI Apps, until the run ends.
- **Plugins can decorate a session's transcript.** With Slack plugin 1.40 a member's id reads as their name beside it; what is stored is unchanged.
- **Plugins can bring workflow templates.** They are offered under *Use template*, marked with their plugin, and follow it. Slack plugin 1.41 brings *Slack agent*: a mention trigger, one conversation per thread, an agent with the Slack reading tools and *Respond in Slack*.
- **The admin workspace's MCP endpoint offers the admin tools.**
- **Feeds recommends sources** in *Add a source*, from the ones already followed, and a button takes a long list or article back to its top.
- **A recipe lists what uses it** - the recipes extending it, the boxes offering it, the agents meeting it - folded under *Used by*.
- **Add Connection links to the plugin catalog** for kinds of connection a plugin brings.

### 🔧 Changed

- **An agent's plugin call reaches only the Slack connections it was granted**, plus the Slack plugin's own, whether it names one by id or by name. An agent that posted through a Slack it was never granted is now refused: grant it that connection on the agent's page.
- **A plugin's own connection parameter fills itself in** where the workspace has exactly one connection of that kind, and connections lent to a workspace can be chosen for one.
- **A question a Slack message asked is signed by its author** in the session, rather than by the node.
- **The open catalog of Skills, Memory and Recipes is in the address**, so a reload or a shared link opens it.
- **The desktop app keeps its port between starts**, so lists keep their page size and panes their width when another program holds 8080.
- The open feed entry is marked more strongly, and recipe cards are plainer.


### 🐛 Fixed

- **An agent edited in the panel beside a workflow is saved.** A model picked or a tool switched there was lost; the panel now saves a moment after each edit and when it closes.
- **The skill and recipe editor shows what is there** after lines are deleted, so deleting what looks like space no longer deletes words beside it.

## 1.5.2

### ✨ Added

- **The feed sources and the article on the Feeds page are dragged to a width.** Their inner edges are handles; each browser keeps the widths, and a double-click puts one back.
- **Agents read feed items from a stretch of time.** `orknux_feed_items` takes `since` and `until`: a date, a date and time, or how long ago (`24h`, `7d`).

### 🔧 Changed

- **Send now beside a queued message is a button.** It is drawn as voice mode's Send now, rather than as a link.


### 🐛 Fixed

- **The desktop app no longer notifies about a chat that is open on screen.** A chat in a visible window, focused or not, or in either half of a split, is left alone; a chat in a background tab or a minimised window still notifies.

## 1.5.1


### 🐛 Fixed

- **Choices in editors' side panels and the model picker under an editor's chat are compact again.** 1.5.0 drew every such choice at a dialog field's size; that size now applies only inside dialogs.
- **Ctrl+F in a sheet always puts the cursor in the find box.** It sometimes opened the box without it.

## 1.5.0

### ✨ Added

- **A plugin can bring a preset of a built-in connection kind.** A plugin's `connectionTypes()` may declare `basedOn: 'SMTP'` or `'IMAP'` with a provider's server - the Gmail plugin's **Gmail (send)** and **Gmail (inbox)** - and Add Connection offers it under **From plugins**: the built-in form opens with the host filled in and locked, the port, security and folder editable, the plugin's guide beside it, and only the account and its password to type. What is saved is an ordinary SMTP or IMAP connection that remembers its preset, so the list says "Gmail (send)"; picking **Email (SMTP)** on its page takes the preset off. A preset holding a credential, a user name, or a field its kind has not got is refused when the plugin is loaded.
- **Quick Chat can be answered by any chat model or agent of the workspace.** **Answered by** at the top of the panel lists the workspace's quick chat model (still the default), every chat model of the workspace, every agent that is switched on and has a model, and My Claude Code where it is offered; the choice is remembered per workspace in the browser. An agent answers as itself - its own instructions, model and tools - with the page said beside them, and the workspace's **Let it make changes** setting for Quick Chat still decides whether anything that writes may run. The picker and what is sent are now one value, so a remembered choice that is no longer offered falls back to the workspace's model in both rather than showing it while asking My Claude Code.
- **Open in Orknux from the file manager.** In the desktop app, Windows Explorer's right-click menu on a file has **Open in Orknux** (under **Show more options** on Windows 11), and a Linux file manager offers Orknux under **Open With** for common document, picture, sound and text files. The files chosen - several at once included - become a new chat with them attached and the caret in the box, in Orknux Client as well; opened before signing in, the chat is made once signed in. The Explorer entry is written by the app on every start and removed by its uninstaller; an AppImage has no Open With entry.
- **Official recipes from orknux.ai.** Admin → Boxes → Recipes → **From orknux.ai** searches orknux.ai's official box recipes, shows what each requires (an image, the internet, a tool) and previews it, and installs a copy into a catalog you pick, General by default. An installed recipe stays editable, wears an **orknux.ai** badge and offers **Update** when orknux.ai has a newer version, asking first where it was edited here. The first, *Chromium in a box*, needs the box to allow the new `orknux/orkbox-playwright` image.
- **An agent can see a box's recipe its own way.** Under **Boxes** on an agent's settings, each box it may use lists its recipes with the box's mark (**Box: Always**) and a control that starts at **Inherit** and can be set to **Offer**, **Always** or **Hide** for this agent alone; the briefing, `orkbox_open`, `orkbox_recipes` and `orkbox_recipe` (which now refuses a hidden recipe in words) all follow the agent's mark. A mark is saved on the press, audited and kept in the agent's history; a conversation already running is told what changed rather than starting over. Exports carry the marks by box name and recipe key. Adds a table (`agent_recipe_mark`).
- **Recipes can be built on recipes, and ask for parameters.** A recipe's page has **Based on**: an agent reads the other recipe whole - as it is now, so a change to it or an update from orknux.ai reaches every recipe built on it - then this one under its name, several levels deep; the page shows the inherited text above, read-only. A loop is refused, and so is deleting a recipe others are built on, naming them. A recipe declares **parameters** (text or secret, with a label, a description, a default for text, and required or not) and writes `{{param:name}}`; a value comes from the agent's settings under Boxes (typed, a workspace variable or a secret), else from a recipe built on it, else the default. A secret is never written into what the agent reads - it is `$NAME` on its box commands, masked - and cannot be typed. **Preview as this agent** on the agent's settings shows a recipe as it will be handed over. `{{var:name}}` keeps working as a parameter nobody declared. Installing an orknux.ai recipe installs what it is built on too. Adds nullable columns (`box_recipe.extends_id`, `parameters`, `bindings`; `agent_recipe_variable.literal_value`).
- **Feeds**, under Explore: a news reader for the workspace. Add a source with the **+** at the top of the sources list - an RSS or Atom address (a site's address is followed to the feed it names, one typed without `https://` is read as a browser reads it, and the dialog shows the feed before you add it), or a workflow whose output is a list of items. Entries are listed one line each - source, title, a line of it, its age - newest first, with unread counts per source; clicking one opens it beside the list, marked read, with the article (the feed's own, or the page reduced to its readable text, cleaned of scripts) and **Open original**. **Summarize** asks a chat model or an agent you pick for the gist, in the language you read Orknux in, and keeps it; the sparkle over the list summarizes everything listed. **Mark all as read** and **Refresh** are at the top right. RSS sources are read every 30 minutes and keep their newest 500 entries (Admin Settings → Limits → Feeds). Agents read the feeds through `orknux_feeds` and `orknux_feed_items`. A new workflow source can start from a template - a morning schedule, an agent asked for the news as JSON, its answer the workflow's output - opened in the editor to finish.
- **Discover, OPML import and export on the Feeds page.** The **+** dialog's **Discover** tab is a directory of some 840 known feeds - by topic and by country, searchable - each added in one click, and **Import OPML** reads another reader's subscriptions file, listing its feeds to tick before adding them; the download button beside **+** exports the RSS sources as OPML. The directory is orknux.ai's, asked by the server and kept for a day; the server keeps no copy, so where orknux.ai cannot be reached Discover says so and offers **Try again**, and an address or an OPML file still adds a feed. Limits: `ORKNUX_TUNING_FEED_CATALOG_HOURS`, `ORKNUX_TUNING_FEED_OPML_FEEDS` and `ORKNUX_TUNING_FEED_OPML_MB`.
- **The Feeds page catches up by itself**, every 5 minutes by default - off, 1, 5, 15 or 30 minutes beside **Refresh** - while its tab is in view: new entries appear in place without moving the one being read, behind a "new entries" pill when the list is scrolled down. **Each RSS source can choose how often the server reads it** - every 15 or 30 minutes, hourly, every 6 hours, daily, or Off (only Refresh) - in its Edit dialog, which also says when it was last read; the rest keep `feed.fetch.minutes`. Adds a nullable column (`feed_source.fetch_minutes`).
- **A feed source's address can be changed.** The pen beside a source now opens **Edit the source** - its name and, for an RSS source, its address, read as it is typed and again before it is kept; the entries it holds stay, with what anybody read of them.
- **Agents can read any RSS or Atom feed with `feed_read`**: a feed's address or a site's that names one, answered with its title and latest entries - title, link, date and a trimmed line - narrowed by `limit` and `since`. It reaches outside, so like `http_get` it is off until switched on for an agent on its Tools list, and **Admin → Settings → HTTP tools** decides where it may go. The workspace's own feeds remain `orknux_feeds` and `orknux_feed_items`, with Orknux access.
- **Email inbox (IMAP) connections: agents read a mailbox.** A new connection kind takes an IMAP server, port, security, user name, password (its own encrypted copy or a workspace secret) and an optional folder - the form gives Gmail's settings in a line, `imap.gmail.com`, 993, with an app password - and **Test Connection** signs in and counts the folder. An agent granted one is offered `mail_list` (newest first, narrowed by `since`, `unreadOnly` and words in `from`, `subject` or `text`), `mail_read` (the message as text, HTML made readable, its links numbered and listed exactly as written, its attachments by index) and `mail_attachment` (an attachment kept in the conversation under a key); an agent with no mailbox is offered none. Read only: nothing is sent, moved or flagged, and a message read here stays unread in the person's own mail program. Opening a link is left to the tools that already reach pages. Proxy rules match it as `imap://host:port`. Adds a nullable column (`workspace_connection.mail_folder`) and `IMAP` to the connection kinds.
- **Plugins can send email, through `MAIL_SEND`.** `orknux.mail.send(connection, message)` sends one mail through an Email (SMTP) connection of the workspace, as that connection's address: text, HTML or both, to, cc and bcc, a name shown beside the address, reply-to, files, and the In-Reply-To and References that thread an answer. The server speaks SMTP and keeps the password - the plugin is handed neither - and the connection's proxy rules and host checks apply as they do to the mail action. A capability of its own, accepted on the plugin's page, and never given to a workspace's functions; a mail's files together are held to the plugin upload limit (`ORKNUX_TUNING_PLUGIN_UPLOAD_MB`). The Gmail plugin is the first to use it.
- **`mail_read` says what a reply threads under**: a message's `messageId` and `references`, and its `replyTo` where answers are meant to go somewhere other than the sender.
- **A web search feed's entries name the site they are on** - `unsloth.ai`, `x.com` - rather than repeating the query on every row; the reading pane says *site · via search “query” · date*, and a workflow's linked entries do the same.
- **A feed can be Reddit**, through Reddit's own API: a subreddit (`r/LocalLLaMA`, or its pasted address), a user's posts, or a search, sorted Hot, New or Top - previewed before it is added. Each post's row shows its score and comments; a link post opens on its article, a self post on its text, and Open original goes to the thread. NSFW posts are left out unless the source keeps them. Reddit answers no anonymous reader, so a workspace needs **its own Reddit app** - a "script" app made at reddit.com/prefs/apps, added under **Integrations** as a **Reddit connection** with its client id and secret, whose Test asks Reddit for a token; a Reddit source names the connection it reads with, the workspace's first chosen, and the Add dialog says so until there is one. New settings `ORKNUX_REDDIT_TOKEN_URL` and `ORKNUX_REDDIT_API_URL` say where Reddit is asked.
- **A feed can be a web search.** The **+** dialog's third kind, **Web search**, takes a query - optionally news only, from the past week - shows what it finds now, and keeps a source the workspace's own web search (Tavily or Brave, under its Search settings) runs on the source's schedule and on Refresh; each result is an entry, read and summarized like any other, and one found again is not listed twice. A workspace with no search set up is told so in the dialog. New settings `ORKNUX_SEARCH_TAVILY_URL` and `ORKNUX_SEARCH_BRAVE_URL` say where searches are sent, for a gateway in front of either.
- **The Feeds list can be searched.** The box above the list keeps the entries holding every word typed, in any case, in the title, the line under it, the author or the article once it was opened - in the chosen source, or across all of them - newest first and scrolling as before; Escape empties it. Agents search the same way with `orknux_feed_items`' new `query`.
- **The digest of a feed list has the summary's choices.** The sparkle over the list opens a digest with its own Summarize again, who writes it and how long - Gist, Brief or Detailed, shared with the reading pane - and folds like an entry's summary; each length and writer's digest is kept while the page is open. In Add a source → Discover, the topic picker is now the search box's size.
- **A feed summary's length is chosen beside who writes it**: **Gist** (a sentence or two), **Brief** (a short paragraph or three bullets, the default) or **Detailed** (the few paragraphs a summary was before). Each is kept on its own, so switching shows the one written for that length; the choice is remembered in the browser, and the list's digest takes it too. Summaries kept before count as Detailed; the summary table gains a `depth` column.
- **A feed's summary folds away.** Its **Summary** header folds it to one line and opens it again, by mouse or keyboard; the fold is remembered in the browser, and a summary just asked for always opens whole.
- **A workflow can return something.** Switch **Workflow output** on in the panel of the node whose answer is the result - one node per workflow - and each run keeps what that node hands on as its output, which the API returns as the run's `output` and a feed reads as its items. Workflows that mark no node behave as before.
- **Tables in sheets**, as Excel's Format as Table makes them: a header in one of five colours, banded rows, and on each header a button that sorts the table on that column or filters its rows by value. A filter is kept with the sheet. Typing just under or beside a table takes it in. **Freeze** keeps the top rows or left columns in view while the rest scrolls. Both go out to an .xlsx as a real Excel table and a frozen pane, and come back in from one; agents make, change and remove tables and freezes through the sheet tools. The sheet editor also has **Ctrl+F** to find cells by what they show or hold, in one tab or all, and a **Refresh** button that reads the sheet again from the server - for a sheet an agent is writing to while it is open - keeping anything not yet saved.
- **Agents can find elements in your Chrome by a CSS selector** (`browser_query`): each match's text, the attributes asked for - a link's whole address, a table's cells, a `data-` value - and a ref the click and type tools take, for what reading the page leaves out. Needs Orknux for Chrome 1.0.7; an older extension refuses it in words. Every agent that holds the browser tools is given it on upgrade.
- **`browser_query` reads a whole list, and a page's embedded data, in one call.** With `collect` it scrolls the page - or the box the matches sit in - from the top to the end and keeps every match once, by its address: a shop that keeps only the products near the view on the page, where an agent scrolled and queried strip by strip, is one call. `textLength` answers a text whole rather than cut at 300 characters, and `json` reads a part of a script's JSON (`itemListElement.*.name`, `products.*.{name,price}`), including the `name = {...}` a page embeds its data as. An answer now says when its texts were trimmed, when its matches look doubled - a product's picture and name linking to one page - and when the page seems to keep only what is near the view. Needs Orknux for Chrome 1.0.8; an older extension refuses them in words.
- **Send now, in a chat.** A message written while an agent is answering still waits for its next step; beside **Queued** there is now **Send now**, which stops the answer - keeping what it said and looked up so far - and sends the waiting message as a turn of its own, answered at once. **Ctrl+Enter** in the composer does the same for what is typed, and can be changed under **Preferences → Send Now Shortcut**. Enter keeps its old behaviour.
- **Desktop notifications in the Orknux app.** While its window is in the background or minimised - or the page in question is not the one open - the app says as a notification of Windows, macOS or Linux what the bell rings for (an issue assigned, a comment, a task waiting or finished), an answer that lands in one of your chats ("Gemma answered in Trip plan"), and an agent in a chat waiting for your answer. Each is said once, however many tabs are open; several within a few seconds come as one ("3 new notifications"); clicking one brings the window back on that page, in the tab already showing it or a new one. **Preferences → Notifications → Desktop notifications** switches them off for this computer, and the tray icon has **Mute notifications**. Needs the app from this release; a server's interface leaves an older app alone.
- A box recipe can name what a workspace must supply with `{{var:name}}` - `git push https://x-access-token:{{var:git_token}}@github.com/...` - and each agent's settings choose, under **Boxes**, which of the workspace's variables or secrets fills it. The agent reads a value written into the recipe and a secret as `$GIT_TOKEN`, an environment variable set on every command it runs in a box and masked in what it prints, so it never sees the token and needs nothing else granted. One not set is left as written and the agent is told to ask for it. Held by catalog and name: a renamed variable is followed, one in use cannot be deleted, and an export or a workspace copy carries the choice but not the value.
- An MCP server's custom header can read one of the workspace's variables or secrets, as a connection's can: each header row has **Value** and **Reference**, on the server's page and in the Add Server dialog. It is read each time the server is called, a variable a header reads cannot be deleted, and a workspace copy points the header at the copy's own variable.

### 🔧 Changed

- An exported connection, MCP server or workspace names the variable each referencing header reads, by catalog and name, and importing it points the header at the importing workspace's variable of that catalog and name. Before, the header arrived empty for somebody to point again. Where the workspace has no such variable, the header still arrives empty and the import lists it as needing a credential.
- `tool_find` ranks the way a full-text search does: each word of a search counts by how rare it is among the agent's tools, so padding such as "the", "read" or "page" no longer outranks the word that names the thing, and every match says how well it matches, in percent. A search for something the agent does not hold now shows low percentages instead of confident-looking unrelated tools. A word also matches inside a part of a name ("box" in `orkbox_exec`) and its plural ("run" and "runs").
- When an agent step fails and its retry policy will try again - a provider's rate limit, say - its conversation now says when: "Trying again at <time>, in <n>s: attempt 2 of 3." Before, the conversation said only that the agent could not answer, and a run waiting out its backoff looked the same as one that had given up.


### 🐛 Fixed

- **Signing in goes back to the page asked for.** A link to a page of Orknux opened while signed out - from a mail, a notification, a bookmark - led to sign-in and then to the account's home, and what it was for was gone. It now goes on to that page, its query and fragment kept.
- **Quick Chat sees the article open on the Feeds page.** Asked "what does this article say" with an entry in the reading pane, the panel answered about the workspace's feed sources: it was told the page, not what was open on it. A page now says what it has open, the question carries it, and the model is handed the article's title, source, link and text - up to 20,000 characters, a limit under Admin → Settings → Limits (`ORKNUX_TUNING_QUICK_CHAT_SUBJECT_CHARACTERS`).
- **Recipe search reads what a recipe inherits.** `orkbox_recipes`, and the search on Admin → Boxes → Recipes, now match a recipe on everything an agent reads of it - its own text, and the names and texts of the recipes it is built on - and a line found only in an inherited part says which recipe it comes from. A recipe hidden from the agent is still never found.
- **Stop in a chat stops the box command the turn is waiting on.** Pressing Stop while an agent waited on `orkbox_exec` ended the turn only once the command finished or its wait ran out, and left the command running in the box. The command is now sent TERM, and KILL three seconds later if it is still running; the tool's result says the person stopped it, with its output so far, so a conversation taken up again knows. Stopping a workflow run does the same to a step's command. A command started with `wait: false`, or one still running when its call came back, is left running.
- **A variable catalog takes more than one new secret or value at a time.** After **+ Add Secret** (or **+ Add Value**) opened a row, pressing it again did nothing, and typing into the new row again only renamed the first, so only one was ever saved. Each press now opens a row of its own; **Save** writes every one with its value, and a refused one - a name already taken - says why under its row.
- A Python script an agent ran with `code_run` that returned its answer from the top level - the way models usually write one - failed with "'return' outside function", and an agent could lose several rounds to it. It now runs, as if its body were `main()`.

- A tool that gained an argument after a conversation began could not be given it there: the agent was told to call it "by name or with tool_run", and by name a local model can send only the arguments the conversation started with, so `browser_query`'s `collect` was dropped every time. The agent is now told to call a changed tool through `tool_run` only.

- A picture or a file sent while the agent was working was refused - "There is nothing to send" - and left an empty bubble: a message written mid-turn carried only its text. It now carries what is attached; the agent is told where each file is kept and, for a picture, to look at it with `picture_view`, and the files are drawn under the message.

- An agent making a sheet could format only cell by cell: a range such as `A1:G1` was refused there, though writing to a sheet took one. Both take a cell or a range now.

- Stop pressed while an agent was still thinking cleared what it had said and looked up from the screen until a reload: the page read the chat back before the server had stopped the turn. It now waits for the stop first.
- A key an agent pressed in your browser (`End`, `Enter`, `Control+A`), or the field it keyed a collected list on (`href`), was shown as `***` in its session, hidden as if `key` named a credential.
- Orknux for Chrome disconnected when you switched Chrome windows. The connection lived in the side panel, which Chrome slows down when its window is minimized or covered, and it stopped asking for work while one command ran - so a slow command, or a screenshot of a window nobody could see, which never finished, read on the server as the browser gone. In 1.0.8 the extension keeps the connection itself, bounds every command, and every window's panel shows the one connection; the browser is lent until the last panel is closed. Scrolling now brings the agent's tab to the front of its own window, since a tab behind another loads nothing as it scrolls.

- A plugin's or function's HTTP call to an address with `[ ] { }` or a space in it - Jenkins's documented `?tree=jobs[name,url]{0,100}` - was refused as "not a url". Those characters are now escaped and sent, as curl and browsers send them; the Jenkins plugin could not list a folder's jobs.
- Stopping a chat part way lost what the agent had already said and looked up during that turn: its remarks and tool calls disappeared from the chat the moment Stop was pressed, and on every reload after. They are now kept, under the question, as they were shown.
- The desktop app had no Chrome pill at all, its window not being Chrome: it now always shows one, grey with a link to get the extension until a Chrome is connected. A connected Chrome is shown in any other browser too.
- An agent's settings open in one tab did not see a connection changed in another - renamed, or switched from Email (SMTP) to an inbox - until they were opened again, so the mail tools stayed greyed out. A connection saved anywhere in the browser is now read again there at once.
- A variable list opened from a field near the foot of a scrolling dialog, or inside an agent's recipe list, was cut off at the box around it. It now opens whole, over the page.
- `orknux_diagram_search` answered an internal error ("Collection contains no element matching the predicate") for a query whose words were all in a diagram's name and none in its description, which is most searches for a diagram by name.

## 1.4.13

### ✨ Added

- An agent can call an API through a connection it holds, at a path it chooses: `http_get`, `http_request` and `http_download` take `connection` and `path`, and the request goes to the connection's address with its headers and credential added on the server. Only a connection ticked for it is called this way: its settings page has **Agents may call it at a path**, off on every connection until somebody turns it on, and under it the methods agents may use - GET and HEAD until somebody adds POST, PUT, PATCH or DELETE. The Add Connection dialog offers both too. The agent never sees the credential, and a path that would leave the connection's address - an absolute URL elsewhere, a `..` - is refused unsent. Admin Settings → HTTP tools and the proxy rules apply as before.
- Admin → Boxes: a remote box's row has Duplicate, which adds a copy beside it under "(copy)" with the same address, label, token and recipes, so a second machine of the same kind is an address away. The local box is not offered it: there is one, inside the server.
- Every agent can find the workspace's variables and secrets by what they are for: `variable_search` matches words in their names, descriptions and catalogs, typos forgiven, best first. It answers only from the catalogs the agent is granted - a secret by name and description, never its value - and an agent holding none is told where catalogs are granted.
- An agent holding secret or variable catalogs is told to read every one's description before it works - before it opens a box, where it has one - and to choose what it hands a command by the description rather than by a name that looks right. The description is the one already on Workspace → Variables.
- A connection's custom header can read one of the workspace's variables or secrets instead of holding typed text: each header row has **Value** and **Reference**, as the token does, and a reference is read every time a request is sent - change the variable and every connection using it follows, with nothing kept in the header column or shown on the form. A variable a header reads cannot be deleted, a workspace copy points the header at the copy's own variable, and an exported file carries the header empty for the importing workspace to point. An existing connection's page now edits its headers too; until now they could only be set when it was added.


### 🐛 Fixed

- A connection's Export dialog opens at Without credentials every time. It used to show the previous export's choice for a moment, and a quick press could export with credentials when you meant without.
- An interrupted desktop release can be run again. Before, orknux.ai refused a package it already held whole, because a rebuild never has quite the same bytes.

## 1.4.12


### 🐛 Fixed

- Two of the release checks failed on a slow build machine without anything being wrong: the test that a workspace copy lets other work through, and the browser check of Test Connection with unsaved changes, which needed a connection CI's workspace did not have. Nothing an installation does is different from 1.4.11.

## 1.4.11

### ✨ Added

- Plugins can write to Kafka: `orknux.kafka.produce` appends records to a topic through a Kafka connection, each acknowledged by every in-sync replica, under a capability of its own, `KAFKA_PRODUCE`, which an administrator accepts separately from reading. The Kafka plugin 0.2.0 uses it for its new write tools.
- Somebody who signs in with a password this installation holds can change it under Preferences → Password, with the card's Change Password or the page's Save; the current one is asked for, what is still lacking is said under the fields, and their other sessions are signed out.
- An administrator can give somebody who signs in through LDAP or an identity provider roles on top of what their directory groups give them, from their page under Admin → Users; the groups' own roles are shown ticked and locked beside them, and sign-in never takes the added ones away.


### 🐛 Fixed

- Workspace Settings → Sharing: a share chosen in the pickers is made by the page's Save Changes as well as by its own Share button, half a share is refused in words rather than silently dropped, and Discard clears it.
- Test Connection on a connection's settings page tries what the form holds: a changed address, credential or field is tested before it is saved, the answer says it is about unsaved changes, and nothing is stored.
- Preferences → Connected clients: Connect a client is as wide as its words again, not stretched across the card.
- On import, a workflow node pointing at an agent, trigger, action or condition the workspace already has no longer offers Leave out on that row; leaving out is for what is missing, and the node keeps pointing at the one here.

## 1.4.10


### 🐛 Fixed

- A list page with Import on it no longer carries a hidden "Reading the file…" loading mark while the import dialog is closed; a screen reader could find it, and anything waiting for the page to finish loading waited for ever.

## 1.4.9

### ✨ Added
- **An export or a template can go without some of what it uses.** "Everything it uses", in Export and in Save as a template, lists what it will carry with a box each, grouped by kind - functions, actions, agents - with a box per group that leaves the whole group out or brings it back. What is exported is listed first, without a box: it is always carried. Untick one and the file names it instead of carrying it - the workspace it lands in supplies its own or leaves it out - and what only that one used is left behind with it.
- **Kafka connections can show a client certificate.** A cluster that asks clients for a certificate - mutual TLS, as MSK with TLS authentication, Aiven or Strimzi do - is reached by pasting the certificate and its private key into the connection, as PEM; the key is kept encrypted like any credential. Either can be read from a workspace secret instead, so renewing a certificate is one edit, and a key under a passphrase is opened with one given beside it - PKCS#8 as openssl writes it now, or its older encrypted RSA and EC keys. The pair is checked before anything is dialled - a key that is not the certificate's, an expired certificate or a wrong passphrase is said as such - and a refused handshake now says which side may have refused it. Needs Kafka plugin 0.1.1.
- **The Workflows list has a Modified column.** When each workflow was last changed - its name, description or graph - and the list can be ordered by it, newest first. Workflows last changed before this release show the date they were last published, or a dash. Next Run can be ordered by too. Pressing Last Run, Next Run or Modified again now turns the whole list round: never run, never scheduled and never changed count as the oldest or the latest, so they move from one end to the other rather than staying last both ways - with few dates in a list, the second press used to change nothing anyone could see.

### 🔧 Changed
- **A webhook trigger no longer needs an expected object.** Without one it takes any JSON body: an object's fields arrive as the run's input, as before, and a list or a bare value arrives whole under `body`. A body that is not JSON is still refused. One with an object is checked against it as before.
- **A form whose button is greyed out says what it is waiting for.** Each field a form cannot be sent without carries a red asterisk, and only while it is required - a webhook's URL path only on a webhook, never its expected object - and hovering the greyed-out button says "Still needed: …", naming each missing field. On the trigger, action, condition and agent forms in the workflow editor, the workspace and workflow dialogs, MCP servers, models, memories, connections and proxy rules; templates and boxes already marked theirs.
- **A column heading a list can be ordered by shows an arrow when pointed at.** Only the column in force drew one, so the others read as plain headings and ordering by them went unnoticed.
- **Opening a chat puts the cursor in its message box**, as starting one already did - unless something else on the page is being typed in.
- **A box command still running moves.** In a box session's log, a command that has started and not finished has a beating dot on its chip and a light passing along its line; a running `orkbox_*` call in a chat or a session has the dot beside its Running.


### 🐛 Fixed
- **"Just now" meant up to 45 minutes ago** on the Workflows list's Last Run and Modified and on the Tools page: the time was counted in the wrong unit, so thirteen minutes read as thirteen seconds.
- **Importing says it is working.** A large workflow's import showed nothing between pressing Import and the result; the dialog now shows a loader while it reads the file and while it imports, and cannot be closed or pressed again meanwhile.
- **A template or file whose workflow points at something this workspace lacks can be imported.** An agent, trigger, action or condition a workflow's node points at, that the file does not carry and this workspace does not have, was a "Not here" row with no way past it but making it first. It can be left out now, and the node arrives with nothing chosen, to be chosen before the workflow is published.
- **Testing a Kafka connection being added works.** Test Connection in the Add dialog answered "the kafka argument is not a connection", because a connection not yet saved has no id for the server's Kafka door to find it by. It is now held for the length of its test and read as typed. Needs Kafka plugin 0.1.1.
- **Kafka trusts the certificate authorities added under Networking.** Kafka's client builds its TLS from its own settings, so a broker certified by an internal authority failed its handshake while that authority was listed as trusted. It is now handed the installation's roots - the usual ones and the added ones. Proxy rules still cannot carry Kafka: a broker one routes is refused, as before.
- **A trigger's action is read whole on the triggers list.** A webhook's address was cut to `/api/webhooks/jira/comme…` with no way to see the rest; the column is wider now, a long address wraps onto a second line, and the whole of it is on hover.
- **Admin → MCP's tables fit their cards.** A client, workspace or token name with no space in it could not wrap, so the sessions table grew past its card and scrolled sideways; a long name now breaks onto the next line.
- **The marketplace's panes reach the footer**, rather than stopping 112px above it - room kept for the Ask AI launcher, which sits in the footer there.
- **The eye that shows a secret looks like an eye.** It was an outline with no pupil, which at its size read as a solid shape.

## 1.4.8


### 🐛 Fixed
- **A PDF with only an owner password is read.** Most "protected" PDFs - reports, papers - open in every viewer without a password, and all of them were refused as "that pdf is encrypted". They are read now, keeping what the document restricts: text is not taken out of one whose author forbade copying it, and one that needs a real password says so rather than that it is damaged.
- **A plugin or function stopped by its statement limit says so**, rather than "took longer than N ms". The limit stops the run by cancelling it, and the cancel was read first, so raising the timeout looked like the fix and never was. The Slack plugin's read of an 8.9 MB PDF failed this way; Slack plugin 1.39.1 no longer spends statements in proportion to the file.

## 1.4.7

### ✨ Added
- A plugin can read a Kafka cluster's metadata - brokers, topics, partitions and offsets, consumer groups and their lag, never a record - under the new `KAFKA_READ_METADATA` capability, through the server's own Kafka client. The Kafka plugin uses it; a broker one of the installation's proxy rules routes is refused, because Kafka's client cannot go through a proxy. How long a read waits is under Admin -> Settings -> Limits (`ORKNUX_TUNING_KAFKA_TIMEOUT_SECONDS`, 15 seconds).
- A plugin can check what it may do before trying: `orknux.granted()` lists the capabilities an administrator accepted for it, and a Slack Web API read now answers the scopes the connection's token holds beside Slack's answer, and may read `conversations.info`. The Slack plugin's new `permissions` tool uses them to tell an agent which of its Slack tools will work, and what is missing for the rest.
- `orkbox_list` tells an agent a box's limits - default and maximum CPUs, memory, disk and processes - the images a session may name, whether a disk limit is enforced, and the container runtime its sessions start with: `sysbox-runc` means a session can run Docker of its own, as a Testcontainers build needs, given an image that has it such as `orknux/orkbox-toolchain-docker`. The limits were promised by the tool's description and never sent; the runtime needs an orkbox that reports it.
- **Recipes: skills bound to boxes rather than agents.** Admin -> Recipes keeps them in catalogs, written and searched like skills; one, General, is always there, given to every box including ones added later, and can be renamed but not deleted. A box's page gives it catalogs and marks each recipe Offer, Always or Hide. An agent that may use the box is told its Always recipes by name before it opens a session there, and is handed their text by `orkbox_open`; it finds the Offer ones with the new `orkbox_recipes`, which searches titles and text and answers with the lines that matched, and reads one with `orkbox_recipe`.
- The skills page can be sorted by name, id, last modified or whether a skill is on, either way round, and remembers the choice. A catalog is ordered by the server, so a catalog of more than one page is ordered whole.
- A Test, Check, Send test mail or function Run button that is waiting can be stopped: pressed again, it gives up on the answer and the form is usable at once. The server still finishes what it started - a test mail may still be sent, a function runs on to its time limit.
- A box label in an agent's settings links to its box, or to the list of boxes where several carry it; for administrators, whose pages those are.
- A box session's log is in colour: each event's kind by what part of the session it is, a finished command green or red by how it went, exit codes and statuses by their outcome, and commands highlighted as shell.
- **A connection can be exported and imported.** Each row on the Integrations page's Connections card has a download button, which asks whether the credentials go too: by default the file holds the connection's settings and none of its credentials, and an imported connection that had one is linked under the heading as needing one; chosen, every credential it can produce - its own, or the value of the workspace variable it reads - is written into the file **as plain text**, and the import keeps them as that connection's own. The card's Import reads such a file into any workspace or installation, and leaves alone a name the workspace already has.
- **A plugin's kind of connection can ask for values of its own** beside the address and the credential: plain-text fields it declares (`fields` on a connection type, at most 8), drawn as boxes on the connection form and settings page, kept per connection, carried by Duplicate, templates and exports, and handed to the plugin with the connection as `connection.fields`. The GitHub plugin 3.0.0 uses them for Organization and Default agent model.
- The Providers card on a workspace's Models page has an Import of its own, which reads back the file a provider's download button saves. It is the same import as the models card's, which had been the only way in.
- A workspace can lend its connections, as it lends variable catalogs and model providers: from Workspace Settings -> Sharing. The borrowing workspace's agents can be granted a lent connection and call through it - Slack, mail, Kafka, plugins, workflow actions - and its Integrations page lists it under who lends it. Nobody there can read its credentials: they stay with the workspace that owns it, and header values are not shown.
- Sharing can lend to every workspace at once, those made later included, as one share. Before, "All workspaces" made one share per workspace the person could see, and only appeared when there was more than one.
- Box pages have a section menu down the left, as Agent Settings does, and a box's Recipes card draws its catalogs and recipes with the same lists an agent's settings use for skills.
- Recipes is a tab of the Boxes page rather than an entry of its own in the admin menu.
- `ORKNUX_SESSION_COOKIE_NAME` names the session cookie, `SESSION` unless set. A browser keeps cookies per host and not per port, so servers sharing one address signed each other out; give each its own name.

### 🔧 Changed
- A new agent carries only the tools marked Always and finds the rest by search: Tools carried at once starts at 0 rather than empty. Existing agents keep what they have, and emptying the field now really goes back to every tool - before, an emptied field was ignored and the old number stayed.
- An app's Slack message - an Opsgenie alert, a CI result, a poll - now reaches agents and triggers with its card: the attachment's title, fields and footer, the blocks' sections, and its buttons and menus said as `Buttons: [Acknowledge] [Close]`. Before, only its notification line arrived, which for most alerts was nothing. This applies to reading a thread, a linked message, a search result, and the text a Slack trigger matches against.


### 🐛 Fixed
- **A tool call read back out of a chat's history shows what it returned.** Only a call watched live drew its result; after a reload the same call showed its arguments and nothing else. The history now carries the result the session recorded.
- **+ New in Chat puts the cursor in the message box.** The new chat opened with nothing focused, so typing went nowhere until the box was clicked; a chat Chat starts by itself already did this.
- An empty skill or memory catalog says it is empty once, in its list, rather than two or three times.
- A browser that has been signed out now says so - "You have been signed out. Reload the page and sign in again." - instead of "Request failed with status 401", which in a connection's Test read as the far service refusing the credential.

## 1.4.6

### ✨ Added
- **A link card's words take a colour and a style.** The side panel's Text row now works on link cards as well - bold, italic, underline, strikethrough and a colour - and an export draws the card's name in that colour.
- **A click on the diagram's map goes there.** The spot clicked comes to the middle of the canvas; dragging the map still moves the view.
- **A plugin can list a Slack channel's members.** The server's Slack door now reads `conversations.members`, which the Slack plugin's new `channelMembers` tool uses; the scopes are the ones listing channels and users already take.


### 🐛 Fixed
- **The diagram's custom colour picker kept the old colour.** A colour picked from the browser's own picker - for a fill, a line or text - was put back to the previous one as it was handed over.
- **A GitHub file's address pasted into a code shape was dropped** unless Enter followed it. It is taken on paste, and when the field is left.

## 1.4.5

### ✨ Added

- **Code from GitHub in diagrams.** A code shape shows lines of a GitHub file, highlighted and numbered. Paste the file's address with `#L10-L40` for a stretch of lines. It reads through the GitHub plugin, with the plugin's token; Workspace → Settings → Code and Jira in diagrams says whether the plugin is ready.
- **Jira issues in diagrams.** A Jira shape shows an issue's key, summary, status, type and assignee, read through the Jira plugin. The same settings choose which of the workspace's Jira connections it reads from, the plugin's own by default.
- **What those shapes read is kept, and read lazily.** A diagram opens on the kept copy at once. Only once it is drawn are the shapes in view whose copy is older than the workspace's minutes read again. Refresh in the side panel reads one now.
- **Pasting an address onto a diagram makes the shape that shows it:** a GitHub file becomes a code shape, a Jira issue a Jira card, and anything else a link card.
- **Text that fits its shape.** A shape's text can be set to fill it, as large as fits, on the canvas and in exports.
- **A line on its own can be cut, copied and pasted.** Pasted alone, it goes back between the shapes it joined.
- **Part of a shape's or a line's words can be styled.** While typing, select words and press Ctrl+B, Ctrl+I or Ctrl+U, or use the bar shown over them for strikethrough and colours; the words show styled as they are typed. The label keeps markdown-like marks (`**bold**`, `*italic*`, `__underlined__`, `~~struck~~`, `[coloured]{#dc2626}`), which agents can write too. Exports draw the words the same way.
- **A shape's whole text can be coloured and styled from the side panel**: bold, italic, underline, strikethrough and a colour. With several shapes selected, the panel sets their fill and text style together.
- **A line's label can be moved along it:** drag the label, and it slides along the line to the point nearest the pointer, on lines of every shape. Double-clicking a line puts its label where it was double-clicked. Exports put it in the same place.
- **A line's end can be pinned to any point of a shape's outline**, not only the middle of a side: drag its grip to the point, or let a new line go there. A line being drawn ends on the point it will be pinned to, marked with a dot. Exports agree.

### 🔧 Changed

- **Holding Space in the diagram editor only looks.** The canvas moves under the pointer, and nothing is selected, dragged or joined until Space is let go.
- **A new line looks like the line made or restyled last**: its style, ends, routing, colour and thickness. The first line of a diagram is still a curved arrow.
- **The text size field steps from the size it shows.** Its − and + buttons, and Up or Down, start from that size in the empty field (14 gives 15), not from the field's least.
- **A diagram shape's or line's text is no longer refused past 500 characters.** It is kept up to 5,000 and trimmed beyond, a number set in Admin → Settings under Limits (`ORKNUX_TUNING_DIAGRAM_LABEL_CHARACTERS`); a long note no longer stops a diagram saving.


### 🐛 Fixed

- A link card's address now follows its text size.
- A link card is easier to select: its open button is smaller, and a click on it selects the card as well as opening the link.
- A link card can be filled with a colour. The colour row was shown for it, but the card stayed white.
- Text fitted to a diamond or an ellipse stays inside its outline; it was sized for the box around it and ran over the slanted or curved sides.
- A selected link, code or Jira card is lit by the selection's ring, as a selected shape is.
- A line is drawn in the colour and thickness chosen for it. Both were saved, but every line was still drawn in the usual grey at the usual width.

## 1.4.4

### ✨ Added

- **A map of the diagram.** A small map of the whole drawing sits in the canvas's bottom-right corner, with the part on screen outlined; drag or scroll on it to move about. A shape with no colour of its own is coloured on the map by its kind, so the map shows what is where. It is shown in View too, and the button beside it hides it - remembered per browser.
- **Text placed and sized inside a diagram shape.** A shape's panel places its text left, centre or right and top, middle or bottom, and takes a size in pixels (6 to 96). Exports and thumbnails draw it the same way, and agents can set it as a node's `align`, `valign` and `textSize`. A shape left alone keeps the placement its kind always had.
- **Suggested lines, as Miro does.** Rest the pointer on the handle on a side of a shape and a faint line is offered to the nearest shape that way, or, where there is none, a faint copy of the shape joined to it. Click to take it: the line is drawn, or the copy is made with its text ready to type.
- **The Add shortcut works in the diagram editor.** The key that opens the workflow editor's Add menu (`A` by default, in Preferences) opens the diagram's at the pointer; a search at its top has the keyboard and finds a shape by name across every category, the arrow keys lead from it into the shapes, and Enter puts the chosen one where the pointer was. Below the search the menu leads with the shapes used last; the rest are under Basic shapes, Flowchart, Architecture and UML, each opening its shapes in a menu beside it as the pointer reaches it, or with the right arrow.
- **Rectangle select in a diagram.** A button in the canvas's corner, or the Select shortcut (`S` by default), turns a drag on empty canvas into a rectangle that selects every shape it touches; the selection moves, recolours and deletes together. While it is on, the middle button moves the canvas. Off, a drag moves the canvas and Shift-drag selects, as before. Remembered per browser.
- **Alignment guides.** A shape being dragged shows a purple line where its edge or middle lines up with another shape's, and snaps to it within a few pixels.
- **Bend a straight or curved line.** A selected straight or curved line has a grip in the middle of each part; drag one to bend the line there. Each bend has a grip of its own to move it and a cross beside it that takes it out, a part between two bends is dragged whole, and the line's panel takes all its bends out at once. A straight line runs from bend to bend, a curved one passes smoothly through them; exports draw them the same way, and agents can set a line's bends as its `points`.
- **A right-angle line's middle runs can be dragged aside.** A selected right-angle line has a grip on each of its middle runs; drag one to move that part of the line, and the bend is kept and exported - the exported picture is framed round a line as well as the shapes, so a run dragged out past them is in it.

### 🔧 Changed

- **The diagram editor's chat is a panel of its own, on the left.** It used to share the right-hand panel with the settings, under them; now the settings have that panel's whole height, and the chat sits left of the canvas, open by default, with its own width and a button that folds it away to a chat button in the canvas's top left corner - remembered per browser. The layers button moved to the top right, beside View and Edit.
- **A new diagram line is curved.** Lines drawn from now on are curved rather than straight; a line already in a diagram keeps its style, and the line's panel still switches it.
- **A dragged diagram shape follows the pointer exactly and settles on the grid when let go**, rather than jumping from grid point to grid point while it moves.
- **Big diagrams keep up with the pointer.** On a diagram of hundreds of shapes, dragging a shape or moving the canvas no longer redraws every shape and line for each pixel moved.
- **A shape's handles are easier to hit.** The handles a line is drawn from and the corners a shape is resized by can be taken hold of from a few pixels off, mostly on the outside.
- **A selected line's properties fit the panel** without scrolling: style and route share a row, and so do the two ends. The values in the diagram's panel are a size smaller, a step above their labels rather than shouting over them.


### 🐛 Fixed

- **A diagram line with no arrowhead no longer shows arrowheads moving along it** when it is lit; only a line that points one way does.
- **A curved diagram line pinned to a side meets it square on**, instead of arriving at a slant.
- **A right-angle diagram line pinned to a side leaves and arrives by that side**, instead of turning back across its shape.
- **The colour row of a diagram shape is no longer cut off** in a narrow panel.
- **A diagram menu's scrollbar can be seen.** On a menu's dark surface it all but vanished, so a long list looked as if it ended at the bottom of the menu.
- **The Recycle Bin's footer counts "entries"**, as the Audit Log does, and is translated.

## 1.4.3

### ✨ Added

- **A recycle bin for a workspace.** Deleting an agent, tool, function, action, condition, trigger, object, variable, skill, memory, document, diagram, wireframe, sheet, picture or issue now moves it to the workspace's new Recycle Bin page (under Workspace) instead of removing it for good, and so does removing a workflow from the workspace. From there it can be restored - re-created with the same name and settings - or deleted for good, and anything left is purged automatically after a while (`ORKNUX_TUNING_RECYCLE_BIN_RETENTION_DAYS`, 7 days by default, also on Admin → Settings). It holds whichever door did the deleting: a diagram, issue or memory an agent removed through its tools is in the bin like one removed in the browser. A restore is refused if something now has the object's name, so free it first. A picture comes back with its file and its layers; an issue comes back with its comments, attachments, links, watchers and history, under its old number where that is still free. A memory catalog or a skill catalog deleted goes in as one entry - the folder, with what it held - and is restored as the folder it was: its memories or skills inside it, and a memory catalog granted again to the agents that had it. A skill or memory restored on its own after its catalog has gone lands in the workspace's default one. What a restored action, condition, trigger or object used - a function, a condition, a connection, another object - is found again by name where its old row is gone, so a function and the condition that calls it can both go through the bin and come back joined; where the thing it used is not there at all the restore is refused, saying what to put back first. A condition or trigger that belonged to one workflow comes back as a shared one. A variable's value is kept in the bin encrypted, as it was in the variable, and comes back with it; a trigger comes back enabled or disabled as it was, without its firing history. Diagram, document, variable and design catalogs can only be deleted empty, and are not kept. Connections, model providers, models and MCP servers still delete as before - each holds a credential, and a deleted credential is not kept - and so do videos, saved artifacts, runs, chats and what a plugin provides.

- **Rotate a shape in a diagram.** The selected shapes turn a quarter turn clockwise on a shortcut - `R` by default, changed in Preferences like the other diagram shortcuts - on the toolbar's new Rotate button and from the right-click menu, and the shape's panel takes any whole number of degrees. A turned shape is resized by its own corners, its arrows meet the outline where it now stands, an end pinned to a side stays on that side as it turns, and exports and thumbnails draw it turned. Agents can set it too: a node's `rotation`, in degrees clockwise. A group is not turned.

- **Drag an arrow's end in a diagram to pin or re-point it.** A connection's ends used to float - each found the side of its box facing the other box, wherever they were. Now an end dragged onto a particular side of a box pins there and leaves from that side; dragged onto another box it re-points the line to it; dragged onto a box's middle it floats again as before. Both ends, the line's start as much as its arrowhead: a line that is selected, or that the pointer is on, draws a round grip on each end, the cursor over it says it can be dragged, and while one is dragged a dashed line and a ring show where it would attach. A selected box, which lights its lines, marks each of them with a dot where it is attached - on the box and at the far end - so a line no longer disappears into the outline of the box it belongs to. Exports and thumbnails draw the pinned sides too. A line that was never touched keeps floating.

### 🔧 Changed

- **A model is now given five minutes to answer by default, not an hour.** The default Model Answer Time Limit drops from 60 to 5 minutes, so a model that has not answered within five minutes is given up on. An installation that set its own limit, or a model with one of its own, keeps it; only installations left on the default change. A local model that thinks for a long time may now be cut off mid-thought - raise the limit on Admin → Settings, or per model, if that happens.

- **Removing a workflow from a workspace puts it in the Recycle Bin, and deleting it from there deletes the workflow.** Removing a workflow used to take it off the workspace and leave the definition in the database for ever, with no way to get it back onto the workspace or to be rid of it. Now the removal is an entry in the workspace's bin: restoring assigns the workflow again with its graph, publications and runs as they were, and deleting the entry for good - by hand, by emptying the bin, or when its retention is up - deletes the workflow itself, unless another workspace still has it. Nothing to do on upgrade; workflows removed before this release are not in a bin.

- **Clients has a page of its own.** The Clients view - who uses the Chrome extension, Orknux for Windows and for Linux, and Orknux Shell - is no longer a report under Admin → Reports; it is its own Admin → Clients page, beside Reports, because it is who connects rather than what was used.


### 🐛 Fixed

- **An empty memory catalog can be deleted.** Every memory catalog is granted to every agent by default, and a catalog an agent is granted was refused deletion as in use - so no catalog could be deleted, empty or not, without first taking it off each agent by hand. An empty catalog is now deleted and its grants go with it; one that still holds memories and is granted to an agent is refused as before, naming the agents.

## 1.4.2

### ✨ Added

- **Copy an MCP server.** Each server on Integrations has a copy button that makes "<name> (copy)" with the same address, description, headers and credential (its own token, or the same workspace secret), so a test copy of a production server needs only its address changed.
- **A search box in documents.** It sits on the document's top bar, left of the page count, in place of the search icon; Ctrl+F still goes to it.
- **A credential that reads a workspace secret links to it.** The ↗ beside a connection's, model provider's, MCP server's or search setting's chosen secret opens it on the Variables page.
- **Quick chat keeps its conversation, with a New conversation button.** It opens on what you last said in that workspace, on any page, tab or computer, and New conversation starts it afresh.
- **Send again in the quick chat.** A question that went unanswered - the model could not be reached, or it was stopped - has a Send again button under it, which asks it again in its place.
- **Clear conversation in the document editor's chat**, over the conversation, and the chat now follows the workspace's compaction: past the workspace's *Compact after* line the older messages are summarised before the model is asked, and the chat shows the summary, marked as one, in their place. With compaction off nothing changes.
- **Who uses which client, in Admin → Reports → Clients.** It lists everybody using the Chrome extension, Orknux for Windows, Orknux for Linux and Orknux Shell in a terminal (and the Claude Code plugin), with the computer (for a browser, the system it runs on), version, when each was first and last seen and whether it is connected now, and counts the people per client. It starts empty: a client is written down the first time it connects after the upgrade.
- **Formatting in sheets.** A format bar over the sheet editor makes the selected cells bold, italic, underlined or struck through (Ctrl+B, Ctrl+I, Ctrl+U, changeable in Preferences), gives them a text colour, a fill and borders (all, outer, one side, or none), aligns and wraps them, and shows numbers as numbers, percentages, currency or dates with as many places as you choose - the value itself never changes. Copy, paste and dragging a corner carry the formatting; .xlsx exports and .xlsx/.xls imports keep it; and agents read and set it through `orknux_sheet` and the new `formats` of `orknux_write_sheet_cells`. Sheets saved before keep reading exactly as they did.

### 🔧 Changed

- **A double-click on a sheet column's edge fits the column to what is in it**, as a spreadsheet's does, and every selected column with it; it used to put the column back to its usual width.
- **A pairing link signs Orknux Shell in.** A credential paired by the Shell now reaches what the Shell's chat needs - GraphQL, the chats, attachments, speech and transcription - as the person who paired it, and is listed and disconnected under Preferences › Connected clients like the others. Credentials paired by the Chrome extension, the desktop apps and Claude Code still open only their own doors.
- **Chat answers survive a restart.** A chat or quick chat answer being written when the server restarts, is updated or crashes is answered again by the server that comes up next, instead of the chat ending on your question. A server that stops on purpose hands its answers over at once; after a crash they are picked up once they have been unheard from for a minute (`ORKNUX_TUNING_CHAT_RESUME_AFTER_SECONDS`), at most three times (`ORKNUX_TUNING_CHAT_RESUMES`). An agent picks up from its last round, so a tool call it was in the middle of may run again; files sent with the message are not sent to the model a second time. A quick chat question is asked again from the start.


### 🐛 Fixed

- **Reloading a document, sheet, wireframe or diagram while its chat answers no longer loses the answer.** The question is kept on the server and answered whoever is waiting; the page opened again shows the question being answered and draws the answer when it comes, taking up whatever the model changed. A question cut off by a server restart says so instead of waiting for ever.
- **A sheet's cells could stay drawn as typed after a save**, a `0.256` where the cell should show `26%`, until the next change - the values worked out for the sheet as it was a moment before the save arrived after it and were taken for the current ones.

## 1.4.1

### ✨ Added

- **An agent can say how the MCP servers are doing.** The new `mcp_status` tool lists every MCP server of the workspace - whether it was reachable at its last check, when, what the check said and how many tools it offered - and whether the agent holds it, including servers it was not given, so a failing MCP tool can be told apart from a server it never had. Asked to, it checks one named server again. It is a row on every agent's Tools list, at Offer.
- **Dismiss on an agent's question.** A question an agent puts to you in a chat can be closed without answering when none of its options fit. The agent is told it was dismissed, so it stops waiting for it and carries on, which means it answers once more.
- **The MCP pages say how to connect an AI client.** Under the title of the workspace's MCP page and of Admin → MCP, a link opens the same instructions as the Orknux MCP corner button, with this workspace's address.
- **Orknux for Chrome 1.0.5 shows where your agent clicks and types**, with a ring and an outline that fade after a second and a half (a switch in its side panel turns them off). With this server, `browser_scroll` also scrolls by an amount, sideways, inside a box of the page that scrolls on its own, or until an element is in view; an older extension asked for those says it cannot, rather than scrolling the wrong thing.

### 🔧 Changed

- **New agents start with the browser tools.** An agent made from now on holds the `browser_*` tools, at Offer, so it can use your Chrome as soon as the extension is connected. Agents that already exist are not changed, and the web fetches and desktop tools stay off until somebody switches them on.
- **Agents know about the desktop clients and about My Claude Code.** An agent without the desktop tools that is walked through a program on your computer by screenshots suggests Orknux for Windows or Linux once, and every agent, asked to hand work to your Claude Code, says it cannot and points you to My Claude Code. This adds up to two short paragraphs to every agent's briefing.
- **Copying a workspace copies its credentials**, so the copy's models, connections and MCP servers work without typing any key again. One that reads a workspace secret reads the copy's secret of the same name. A Slack connection's app-level token is copied too: if the original and the copy are both left listening with the same Slack app, Slack hands each event to only one of them, so switch one off on its connection page.
- **Copying, exporting and importing an agent keep its grants**: the connections it may use, the agents it may ask, its MCP servers, and every tool it must always carry, the `orknux_*` and MCP ones included.


### 🐛 Fixed

- **An agent that asks you something no longer stops answering.** One that asked a question and ended its turn there, as it is told to, sometimes failed with "could not answer" or went quiet until somebody wrote "." to wake it. Its turn now ends on the question, with no empty message under it, and it carries on when you answer - including an answer given while a retry was waiting. In a workflow, the next step no longer runs with an empty answer: the run stops there, and picks up from that step with the agent's real answer once you reply.
- **Copying one model provider or connection keeps its credential.**
- **A Slack connection shows Reconnect as soon as an app-level token is saved**, instead of after a reload.
- **The session page reads properly at half a 1920 screen**: the title is one line rather than two letters per line, and the kind chips wrap rather than running under the side rail.
- **Orknux Shell 1.0.37 names the agent it will use from the first screen** - the one last used, or the one your newest chat was with - rather than "agent", and closing its workspace list no longer leaves blank rows above the banner.

## 1.4.0

### ✨ Added

- **Agents can use your own Chrome.** The new Orknux extension for Chrome ([orknux-chrome](https://github.com/orknux/orknux-chrome); submitted to the Chrome Web Store, loaded unpacked until it is listed) connects your browser to the server from its side panel with a pairing link from Preferences. An agent given the `browser_*` tools can then open pages, read them, click, type, press keys, scroll and take screenshots, signed in as you, in a window of its own that you can watch. Only your own chats, tasks you started and agents they asked can use it. The tools are off for every agent until somebody switches them on, and closing the panel takes the browser back.
- **Agents can use your own Windows computer.** Orknux for Windows, a tray app, connects your desktop to the server the same way. An agent given the `desktop_*` tools can list windows, start programs, read a window through UI Automation, click, type, press shortcuts, scroll and take screenshots, on your real screen as you. A strip at the top of the screen shows while it acts, and Ctrl+Alt+Q stops it at once. The same people may use it as may use the browser, and these tools are also off until somebody switches them on. Three new limits, shared by both clients, are under Admin Settings → Agents: `ORKNUX_TUNING_DEVICE_CALL_SECONDS`, `ORKNUX_TUNING_DEVICE_SNAPSHOT_CHARACTERS` and `ORKNUX_TUNING_DEVICE_CONNECTED_SECONDS`.
- **And your own Linux computer.** Orknux for Linux ([orknux-linux](https://github.com/orknux/orknux-linux)) answers the same `desktop_*` tools, through the same door and the same pairing code, reading windows through AT-SPI, with the same strip and the same Ctrl+Alt+Q. It works on X11 and on Wayland: on Wayland through the desktop's own portals, which ask once to allow remote interaction and remember the answer, with controls clicked and fields filled through accessibility so any letters arrive exactly and a window need not be in front. The tools now describe both systems, and `desktop_windows` says which one the connected computer runs, so an agent uses that system's programs, paths and shortcuts rather than assuming Windows.
- **My Claude Code.** Talk to your own Claude Code session from Orknux through the new Orknux channel plugin for Claude Code ([orknux-claude](https://github.com/orknux/orknux-claude)). It is offered in a chat's agent picker, in the assistant of a document, diagram, wireframe or sheet, and in Quick Chat under *Answered by*. In an editor, Claude Code changes the item itself through the workspace's Orknux tools, which the plugin brings, and the page reloads it. Approvals Claude Code asks for appear where you asked, and you answer them there. Offered to everybody, on every server and in every browser; each message reaches only its owner's Claude Code. Orknux only carries the text: Claude Code makes every model call under its own sign-in, and Orknux never sees a Claude credential. It is a conversation, not a model, so agents, workflows, triggers and schedules never run on it. A chat waits up to `ORKNUX_TUNING_CLAUDE_CODE_TURN_SECONDS` (300) for its reply, and a later reply arrives as a message of its own. New chats in a workspace with no agent start on it while your Claude Code is connected. While channels are a research preview, Claude Code has to be started with `--dangerously-load-development-channels plugin:orknux@orknux`, and only a session started so collects your messages: the plugin checks that its session hears the channel before it takes anything, so a Claude Code opened without it never swallows a message meant for the one that was.
- **Orknux Shell grew into a terminal for the whole conversation.** Between its 1.0.3 and 1.0.35 this release: it updates itself from orknux.ai (`/update`, signed); the status bar shows tokens, cost, the model's reading and writing speed and the chat's subagents; thoughts and tool calls fold to a line and Ctrl+O unfolds them all on the screen; `/sessions` or Ctrl+T lists the chat's sessions and follows a subagent live on its own screen, with Enter or Ctrl+S sending into its turn; typing while the agent works queues, Ctrl+S sends into the turn now and the Shell shows when it was read; `/config` rebinds the shortcuts; `/agent` offers My Claude Code; and it says "Waiting for the model" where that is all it knows. Its own changelog has every step.
- **The corner shows your Orknux clients.** Beside Orknux MCP: the Chrome extension when you are in Chrome, Orknux for Windows or Orknux for Linux for the desktop you are on, and the Claude Code plugin for everybody. Each is a link to the client's page, with a light that is green while it is connected and grey while it is not. Each computer connected has its own pill, lit by its own connection: Orknux for Windows and Orknux for Linux connected at once are two lit pills, and on Windows the Windows pill stays beside a connected Linux one.
- **Recommended integrations.** The Integrations page lists tools your agents can work with - GitHub, Blender, Grafana, KiCad and more as orknux.ai adds them - each with its website and repository, how long setting it up takes, where it has to run, and the steps for doing it by hand. **Ask Claude** opens Claude Code (or Claude Desktop) on your computer with a setup prompt filled in for this workspace; you read it, press Enter, and Claude sets it up with you. The cards come from the marketplace at `ORKNUX_MARKETPLACE_URL`; what is sent there is the server's version and the connection types the workspace uses, never names or addresses. An installation without a marketplace shows none.
- **Connect a client with a code instead of a token.** Preferences has a new Connected clients section, and step 3 of the Claude Code guide has the same button: Connect a client shows a pairing link, `https://orknux.example.com/pair/K7P-4QX`, and the code on its own, to paste into the Chrome extension, Orknux for Windows or Linux, Orknux Shell or your Claude Code session within five minutes; a link opened in a browser explains where to paste it. The code works once. The client trades it for a credential of its own, which opens only the doors the clients use and is refused anywhere else, so it is no access token. Any account can do this, including one from a directory, which cannot have a token. A directory account's client stops working after 30 unused days. Both limits are in Admin Settings (`ORKNUX_TUNING_CLIENT_PAIRING_CODE_MINUTES`, `ORKNUX_TUNING_CLIENT_CREDENTIAL_IDLE_DAYS`). The list shows each connected client and disconnects it. Clients that already work with an access token keep working.
- **Agents can create agents, and a tool can be held only to hand on.** A tool row on an agent's page cycles through a fourth state, Delegate: the agent cannot use that tool itself, but may give it to an agent it creates. Tick models under the new Dynamic subagents models section and the agent is offered `agent_create` and `agent_dismiss`: it makes a temporary agent for the conversation it is in, with instructions, one of those models and tools it holds itself, and asks it like any other. A created agent inherits nothing else, cannot create agents itself, is in no list, and is removed when dismissed or when its conversation has been quiet for a day; how many one conversation may make and how long they outlive it are under Admin → Settings → Agents. `agent_create` takes an optional `question` too: given one, the agent it makes is asked it at once, as `ask_agent` would ask it, which saves the round that only asked. An agent made this way is its conversation's alone - no other conversation sees or asks it - and so is its name: two conversations may each have a "web-fetcher", and a name an agent of the workspace already has, or one the conversation used already, is given a number (`web-fetcher-4821`) and the agent told what it is called. Instructions of a word or two - "placeholder" - are refused, saying why, rather than making an agent that has to be dismissed and made again; a call with no `tools` at all is refused, naming the tools the creator holds, since left out it is the parameter forgotten rather than an agent meant to answer from what it knows - `tools: []` says that on purpose; and `agent_dismiss` stops whatever the agent was still doing for its creator before letting it go. A person watching a subagent work can write into its turn - `postSessionMessageDuringTurn`, what `postChatMessageDuringTurn` is for a chat - which Orknux Shell's send-now key uses while following one - and a session says `working`, exactly whether an ask's turn is going in it, beside `active`, the window around its last line.
- **Goals.** Type `/goal <what> until <condition>` in a chat - with `max <n>` and `reviewer <model>` if you like - and its agent keeps working on it: after each of its turns a reviewer agent judges, strictly, whether the condition is met, and if not the agent is given the reviewer's feedback and another turn, until it is met or the turns run out. A line under the conversation follows it ("Goal · iteration 2 of 5 · not met yet: …"); `/goal` shows it, and `/goal stop` or Stop ends it. An agent allowed to create agents can set itself one with `goal_start`. Every turn and every review is counted in the chat's usage; the default and the most turns a goal may take are under Admin → Settings → Agents. The chat's composer now completes commands and their keywords with Tab, and a word after a slash that is no command is said to be none rather than sent.

### 🔧 Changed

- **Agents without the browser tools suggest the extension.** When somebody keeps sending an agent screenshots of a web page and asking what to do on it, the agent helps with the step and says once that the Orknux extension for Chrome would let it do such steps itself. This adds one short paragraph to every agent's briefing that does not hold the browser tools.


### 🐛 Fixed

- **An agent's commands run on the computer you are writing on.** With Orknux Shell open on two computers under one account, the commands a chat's agent ran went to whichever Shell asked first, so they landed on both in turn. A Shell now says which it is, and a chat's commands go to the Shell it was last written in - or, if that Shell has gone, are refused in words rather than run on the other computer. A Windows and a Linux computer connected at once are two computers too, and the agent chooses between them: `desktop_windows` lists every connected computer's windows under its name ("Windows on DESKTOP-1", "Linux on studio") and system, every desktop tool takes `computer`, and a conversation keeps to the computer it used last until it names another. Shells older than this one, which do not say which they are, keep the chats they write in.
- **An asked agent keeps its hidden tools hidden.** An agent reached through `ask_agent` was offered every built-in tool, including the ones hidden on its own page; it is now offered what its page says.

## 1.3.6

### ✨ Added

- **Tools in Python.** The Create Tool dialog offers TypeScript or Python, and a tool still holding its starter code can switch in its editor; a Python tool defines `main`, runs in the same sandbox with the same limits, and is given the same `orknux` helpers. It cannot import the workspace's JavaScript functions or libraries. A set, a date or a `Decimal` it returns comes back as a sorted list, ISO text and a number. The first Python call after a start takes a second or two while Python loads.
- **Workspace functions in Python.** A new function's editor offers TypeScript or Python while it is still its starter; a Python function defines `main`, runs where any function runs - an action, a condition, a webhook's gatekeeper, the editor's Run - and takes part in no imports, either way.
- **The assistants write Python for Python code.** On a Python tool or function the wand and the function editor's chat are briefed in Python alone, and an offer that does not parse as Python is refused before it is shown.
- **Plugins in Python.** A `.py` file, or a zip with one at its root, that subclasses `OrknuxPlugin` from `orknux` loads like any plugin and is held to the same contract, permissions and capabilities. One file only: a Python plugin cannot ship libraries.
- **`code_run`: an agent can compute over its files.** It writes a short Python or JavaScript program and runs it in the functions' sandbox, over the conversation's scratchpads and keys - a join, a filter, a count or a rewrite of every row of a CSV in one call rather than one call per row. Lent beside the scratchpads wherever an agent has a session, and it can call the agent's own tools in its loop - an MCP query a page of ids at a time - within the agent's grants, bounded by Admin Settings (Code run seconds, Code run tool calls), which the agent is told. Unlike a function, a program makes no web requests and reaches no Slack connection of its own: past the conversation's files, it reaches only what the agent's own tools do.

### 🔧 Changed

- **The server's jar and both images are about 115 MB larger**, which is GraalPy, the Python runtime.
- **On Temporal, a workflow step may run for 30 minutes rather than 5** (`ORKNUX_TEMPORAL_STEP_TIMEOUT_SECONDS`, now `1800`). An agent step is a whole turn and often runs past five; a worker that dies is still noticed within a minute by the step heartbeat. An installation that set the variable keeps its own number. It is also on Admin Settings now, as **Step timeout** under Workflow runs; it bounds a task's turns as well as a workflow's steps, and a change applies from the next step or turn without a restart.


### 🐛 Fixed

- **A table longer than a page no longer runs under the gap between two sheets** in the document editor, hiding the rows there: it breaks between its rows, as a list breaks between its items.
- **An asked agent can read the keys it is handed.** A subagent given the key of a file attached to the chat was told nothing was kept under it; keys of the conversation that asked are now readable all the way down, while what the subagent writes stays its own until it answers.
- **A Slack reply is no longer lost when an agent's turn outlasts its step's time.** On Temporal, a turn past the step limit was written off and the step asked again while the turn carried on; the retry finished with nothing, and the turn's last message - in the transcript, never in the thread - went nowhere. A retry that finds its own step still answering now waits and hands on that answer.
- **Session transcripts no longer hide a file's key as `***`.** `newKey`, `contentKey` and a plain `key` holding a store key such as `attachment.16` or `slack.1m50370` are shown; a `key` holding anything else is still hidden.
- **A CSV that starts with a byte-order mark reads by its column names** in a program or a function: `orknux.session.store.get` and `orknux.scratchpad.text` leave the mark off, so the first column is `id` rather than `\ufeffid`.
- **Scratchpad answers no longer say `"shared": false`.** Every pad has been the whole conversation's since sharing went away, and the leftover flag led an agent to believe the agents it asked could not see its files.

## 1.3.5

### ✨ Added

- **Admin › MCP, and an MCP page in every workspace.** Every AI client connected over MCP: who, with which token and client, from which address and host name, when it was last seen, and every call it made, with its result, how long it took and its arguments cut short. A workspace's page shows only that workspace's clients, to whoever administers it. Both tables sort by any column.
- **Temporary files for AI clients.** A client keeps a file under a key for up to five minutes (`orknux_keep_file`), lists what it is keeping and lets one go before its time; the files are kept in the database. The limits are under Admin › Settings › Temporary files: 100 MB a file, 3 at once in a session, 50 on the whole server.
- **An AI client can upload a file and hand a tool its key.** A tool that sends a file, such as a Jira attachment or a Slack upload, takes the key instead of the file's contents, which a model copying base64 gets wrong.
- **A Custom access token can be held to some workspaces.** Listed under Workspaces on the token form; with none listed it reaches every workspace its owner sees, as before.
- **A Custom token's tools can be filtered by where they come from:** MCP servers, built-in, plugins and a workspace's own tools, one or several at once. An entry that grants a whole MCP server is marked so, on the form and in the token list.

### 🔧 Changed

- **The Variables page saves from the strip at the foot of the window.** One Save writes every changed row in both tables and the rows being added, and Discard puts them all back; the save tick on each row is gone, and Enter in a row is the same Save.
- **MCP clients are recorded.** Each client is handed a session id when it connects, and its calls, with their arguments cut short, are kept for 30 days. The connected window and how long history is kept are under Admin › Settings › MCP clients.
- **The catalog pages are wider.** Variables, Memory, Skills and the Design and Explore catalog pages now end 40 px from the window's edge, as every other page does, instead of 100.
- **The footer stays at the foot of the window on list pages** such as Agents, Tools and Sessions, instead of scrolling away with a long list.


### 🐛 Fixed

- **A refused variable is said once, under its row,** and no longer again at the top of the page; a duplicate name reads "This catalog already holds…" rather than starting with the catalog's bare name.
- **The AI client dialog says how a directory account gets a token:** an administrator makes it under Admin › Users, on the person's Access Tokens.
- **A Custom token's tool lists are drawn whole,** rather than in a box that stopped scrolling short and cut rows at its edges.

## 1.3.4

### 🔧 Changed

- **The desktop app is about 400 MB smaller to download, and the first start of each version takes a few seconds longer.** On that first start it unpacks the server's libraries into its data folder, then removes the previous version's copy. Later starts are as quick as before.


### 🐛 Fixed

- **An installed desktop app is offered updates again.** Since 1.3.1 the full desktop app had grown too big for orknux.ai to accept, so no update after 1.3.0 reached Admin › Updates. Orknux Client was not affected.

## 1.3.3

### 🔧 Changed

- **The diagram toolbar keeps half its quick shapes for windows wider than 1500 pixels.** Below that width those shapes are under More shapes. The toolbar used to wrap onto a second row at 1440 pixels as soon as somebody else opened the diagram, and the canvas jumped down.


### 🐛 Fixed

- **A closed or reloaded editor tab leaves the others' avatars at once.** In diagrams, documents, wireframes, sheets and workflows it used to stay listed, as a second copy of the same person, until the server next wrote to it.

## 1.3.2

### ✨ Added

- **Diagram layers.** A diagram's boxes and lines sit on layers that are shown, hidden, locked, reordered and renamed from the layers button. New shapes go on the current layer. Hiding a layer in View hides it for you alone, and an export leaves out what is hidden.
- **Find in a diagram.** A search box on the canvas finds boxes by their label or notes and lines by their label. The matches are listed down the left, and Enter, the arrows, Up and Down step through them. Ctrl+F opens it, and the key is a preference.
- **More shapes**: subroutine, manual input, delay, display, off-page link, documents, step, callout, stop and star, and an Architecture group of queue, storage, server, browser and mobile. Each is drawn as its own outline, on the canvas and in exports.
- **Text, pictures and links in a diagram.** Text is words alone, with no box; pasting text onto the canvas puts it down as text. Pictures come from a file, a paste, a drop or a web address. A link card leads to another diagram, a document, a wireframe or a web page, found by name. Selecting words and pasting an address makes them a link, opened by a click on the words.
- **Diagram history.** Every version of a diagram is kept, with who changed it, when and through what. A version is opened, compared and restored, and a restore is a version of its own.
- **A diagram is read as well as edited.** View mode moves and changes nothing. A selected box lights its lines. Lines hop where they cross. Clicking somebody's avatar goes to where they point, and a double click follows them. Right-click menus, outline and line colours, Copy link to a box, and scroll and zoom kept per diagram.
- **An agent checks and routes a diagram.** `orknux_check_diagram` lists overlapping lines, lines through boxes and unreadable labels, and `orknux_route_diagram` lays the lines out in right angles around the boxes.
- **Orknux MCP button** beside Ask AI: the workspace's MCP address and what to paste into Claude Code, Codex, Cursor, VS Code or any other client.
- **Orknux MCP offers what agents use.** Besides the `orknux_*` tools, a client now gets the workspace's memories, `find_connections`, its own tools, the plugins' tools and the tools of the MCP servers it has added, plus dates, charts and diagram drawing. A drawn chart arrives as a picture.
- **Custom access tokens.** A token can be given exactly the MCP tools it may call, the ones that read apart from the ones that change something, found by a search. Outside MCP a Custom token only reads.
- **Agents at once.** How many agents one agent may have working for it at the same time is set per agent and for the installation. An agent can stop the agents it asked, and read its own token count.
- **An agent writes skills** with Orknux access, and a GitHub pull request skill (`::github-pr`) reads a pull request's review comments and answers them.
- **MCP servers have a description**, shown on Integrations, searched there and read by agents.
- **Listen to Slack is a setting**: Admin › Settings › Slack switches it on and off without a restart.

### 🔧 Changed

- **A task waits out a model it cannot reach.** A rate limit or an outage parks the task and tries again after half a minute, doubling up to five minutes, six times, without using its turns. It used to fail at the first. Admin › Settings › Limits › Agents sets both numbers; 0 tries keeps the old behaviour.
- **Plugins wait out a service's rate limit.** A plugin tool or function GitHub limited is run again once the limit lifts, up to a minute and a half, twice. Past that the agent, or the step, is told when the limit lifts. Both numbers are under Admin › Settings › Limits › Plugins.
- **Existing access tokens reach more over MCP.** A read-and-write token now reaches the workspace's memories, connections, tools, plugin tools and added MCP servers, with the credentials saved on those servers. **Revoke and make a Custom token** for any client that should not.
- **Ask AI is offered on any chat model by default.** A workspace that never chose a quick chat model uses the first chat model switched on, and shows Ask AI. One that chose None keeps None.
- **`ORKNUX_SLACK_ENABLED` is where a new installation starts.** After that the setting on the screen decides.
- **Tools carried at once may be 0**: the agent carries only the search, and finds every other tool.
- **A diagram's PDF is drawn as vectors**, sharp at any zoom, and every box that links somewhere is a link in the PDF. It was a picture of the diagram.
- **The document chat says when an answer changed nothing.** A turn that could edit and wrote nothing is reminded once of what was asked; one that still writes nothing shows its answer with "Nothing in the document was changed" under it. A plain question costs one more model call.
- **A task carries every setting of its agent**, its connections, MCP servers and limits included. Some were left behind, so a task could not use a connection its agent had.


### 🐛 Fixed

- **PDFs draw Polish letters**, and every other one, in every style; they came out as `#`.
- **A diagram with a WebP picture exports again**, as PNG and PDF; the export failed whole.
- **A diagram's picture is no longer dropped from a PDF**, which left a blank page.
- **A link to a box (`?node=`) moves the canvas to the box**, not only selects it.
- **Charts are titled only where asked**, and bar charts list their bars the right way up.
- **A subagent's files reach the agent that asked**, whatever turn of its answered; a drawing's key could not be opened.
- **A flag shows on the session page as it is raised**, without a reload.
- **A browser tab out of sight lets go of its live connection**, so many open editors no longer use up the browser's connections and freeze Orknux; somebody away is shown as away.
- **Check on an MCP server uses the key on screen**, and a connection with no authentication asks for no token.
- **Scratchpad search finds matches in a fetched page**, kept as one long line, with where each is.

## 1.3.1

### ✨ Added

- **Sheets have catalogs**, like Design's images, wireframes and videos: a General catalog in every workspace, others made beside it, and a sheet filed in the one being looked at and moved between them from its row.
- **The desktop app updates its own package.** Admin › Updates shows the version the app is and asks orknux.ai for a newer one. **Download and install** fetches it, checks it against its SHA-512, stops the server, installs it silently and opens Orknux again. This works for the Windows installer (`Orknux-Setup`), the AppImage and the `.deb`. An MSI install or a store build says it cannot update itself, and why. Orknux Client updates the same way. **Install 1.3.1 by hand once**: an older app has no updater, and from 1.3.1 on it updates itself.
- **A plugin can talk to a WebSocket.** `orknux.http.websocket(url, messages)` opens the socket, sends each message, waits for one reply to each and closes it, all within the call. It needs the same `NETWORK_REQUEST` grant and follows the same proxy rules as a request. It is how a plugin reaches a desktop application driven over a local socket, such as MuseScore's plugin API.

### 🔧 Changed

- **The desktop app no longer replaces its server jar from Updates.** It updates as a whole package instead. In the app, Admin › Updates shows only the app's own package: no official jar list, no upload, no URL and no kept releases. A release chosen there before keeps nothing running: the app runs the jar it came with. The Windows app is to ship its server as a native image, which has no jar to swap.
- **A workspace copy carries what its plugins were told.** Each plugin parameter comes with its value, a secret one too. One that read a workspace variable or named a connection now points at the copy's own. If that variable or connection was left out of the copy, the parameter is listed as needing to be set; it never points at the original's.


### 🐛 Fixed

- **Design's Images, Wireframes and Videos pages no longer open on INTERNAL_ERROR** in a workspace made, or copied, since their catalogs arrived. Its General catalogs were made on first view and the page's two requests both tried. They are now made with the workspace, and the upgrade gives them to every workspace without them.
- **The Updates page no longer misreports a release that did not run.** When the server came back on another version than the one chosen, the page said it "was not started by the image", even where something had just restarted it. It now gives the release's own reason, such as a database migrated past what it can run, and says "Going back to" for a release older than the one running.
- **An update from an older version no longer haunts Updates.** A finished download of a version older than the one running is put away at start; one was shown as "Updating to 1.2.5" on a server at 1.3.0, long after the server had moved past it. A release chosen under an older image is also let go at start once the image is newer - what the launcher already did, but not every start asks the launcher.
- **An MCP tool's pictures and files reach the agent.** A picture, a sound or an embedded file a server sends back is kept in the session under a key. `picture_view` shows a picture, and any tool that uploads takes a file. Before, each was replaced with a sentence saying it could not be read.

## 1.3.0

### ✨ Added

- **Orknux Client**: a separate, smaller Windows and Linux download with no server and no Java inside. It asks for a server's address on first start, remembers it, and signs in on the server's own page; **Disconnect from server** is in the user menu. The existing desktop app is unchanged and runs its own server. Clients and servers work together within a major version, and across majors they refuse each other and say which to update: `GET /api/client/compatibility` is what any client asks.
- **Send now on a message waiting in voice mode**, beside Cancel: it stops the answer in progress and sends the message straight away, rather than when that answer ends.
- **Refresh in a chat's title bar** reads the chat again and picks up any answer still being written.
- **Set voice models from the chat's bar:** where a workspace has no speech or transcription model, the note on the greyed-out voice button offers an administrator the models the workspace holds, and voice mode comes on without leaving the chat.
- **The model's eval and decode speed beside the tokens under a chat**, as `eval speed 1,200 t/s · decode speed 42 t/s`, live and updating while it answers, marked `~` while estimated, and the provider's own figure afterwards where it gives one. On by default; **Speed in Chat** on Preferences turns it off.

### 🔧 Changed

- **`svg_draw` tells a model what its text can hold.** A model unsure of the fonts wrote Polish without its accents inside pictures; it is now told accented letters draw properly, and which signs do not.
- **Voice mode reads the end of an answer sooner.** The last sentence went to speech only after the chat had been saved, renamed and reloaded, and the panel could not listen again until then; neither waits for the rename or the reload now. While the audio is being made the panel says **Preparing speech** rather than Thinking.
- **The reasoning effort under a chat shows its word**, such as `High`, with a chevron rather than a brain icon, and a new chat starts on the level last picked on this machine.
- **A new chat starts in Auto**, so its agent goes ahead without asking for leave at each step; it is still given nothing it was not granted. Existing chats keep their mode, and the switch under a chat changes it.
- **A model must decide whether to show each picture it draws**: `show` is now a required parameter of the drawing tools, so a draft it means to check and redraw can stay out of the chat. A call without it is not refused, and the picture is shown as before.
- **The quick chat can be dragged bigger**, from its left edge, top edge or top-left corner, and remembers the size. A double-click puts it back.


### 🐛 Fixed

- Leaving voice mode while the model was working left the chat on an empty answer until a reload, though the turn went on; the chat now picks the answer up.
- A workspace function can no longer take the name of a built-in one or a plugin's: creating, renaming and importing one under such a name is refused or given another, where it used to shadow what the installation provides.
- The list of a form's field picker opens upward when the Save bar leaves it no room below, where it used to open underneath and out of reach.
- The Standard workspace type on Admin is drawn at the size of its row.
- **The desktop `.deb` could fail to start on Ubuntu 24.04**, where its dependency could be met by a substitute sound library the app cannot use. Installing the new package brings the right one.

## 1.2.9

### ✨ Added

- Desktop app: a window splits by dragging a tab to the edge of a pane, side by side or one above the other and as often as you like, with the line between panes dragged to resize them, or from Split horizontally and Split vertically on a tab's right-click, with Merge on the line's. Panes narrower than 900 pixels draw their page smaller, down to 320 pixels wide.
- Desktop app: Next and Previous Window shortcuts on Preferences, Alt+Right and Alt+Left unless changed, move between panes and on through the app's other windows.

### 🔧 Changed

- Tool Rounds starts at 5000 instead of 100 on an installation that has not saved its own number, and `ORKNUX_CHAT_MAX_ROUNDS` defaults to 5000. An installation that saved a number keeps it; set the variable to 100 to keep the old limit.
- Dragging the corner of one number in a sheet now counts up (1, 2, 3) rather than copying it, unlike Excel. Hold Ctrl to copy.
- The sign-in pages look like orknux.ai: its starry sky and blue wash, a lower-case wordmark, and plain field labels. The version is now shown once, in the footer.
- The copy button on messages in the quick chat and the editors' chats (documents, wireframes, sheets, diagrams and functions) shows only while the pointer is on the message, and no longer leaves a blank row in the bubble.
- Desktop app: with more than one pane or window open, Alt+Left and Alt+Right switch between them rather than going back and forward in the page. Choose other keys on Preferences to keep them.


### 🐛 Fixed

- **A long name no longer wraps an editor's toolbar onto a second row**: the name shortens instead, at a normal window width.

## 1.2.8

Never published: its build failed, so no image or jar came out. What it would have carried is in 1.2.9.

## 1.2.7

### ✨ Added

- **A default completion model for the whole installation**, under Admin → Settings. A workspace whose Completion Model is set to the new **Default** uses it; **None** or a model of its own is left alone. New workspaces start on Default; existing ones stay as they are until somebody chooses it. What is typed in those workspaces goes to the provider of the workspace that owns the chosen model.
- **Sheets in Design**, after Documents: spreadsheets with tabs, formulas worked out on the server (Excel's function names, across tabs), errors shown with their reason, copy and paste with Excel, column widths, live editing with others, a chat beside the grid that fills the sheet in, import from .xlsx, .xls, .ods and .csv, and export as .xlsx or a tab as .csv. Two new limits, `ORKNUX_TUNING_SHEET_CELLS_MOST` (50,000 filled cells) and `ORKNUX_TUNING_SHEET_IMPORT_MB` (25). While typing, an arrow goes to the next cell or picks a cell for a formula, the cells a formula reads are outlined, function names are offered, and dragging a selection's corner continues a series or copies, moving formulas with it.
- **Auto-completion in the function editor**: the workspace's completion model suggests how the code at the caret goes on, a line or a few, drawn grey for Tab to take. On by default, switched beside the wand and remembered per person; it needs a completion model chosen in the workspace's settings.
- **Agents and MCP clients work in sheets** with `orknux_sheets`, `orknux_sheet`, `orknux_create_sheet`, `orknux_write_sheet_cells` and `orknux_change_sheet_tabs`; each answer says what the cells written now show, and which came to an error.
- **Design's Images page makes an image from outside**: Paste takes the picture on the clipboard (Ctrl+V anywhere on the page does the same), Import takes picture files, and a picture dropped on the page is taken too. One picture opens in the image editor; several are kept in the gallery.
- **Catalogs on Design's Images, Wireframes and Videos pages**, as Documents has: a column of catalogs beside the list, a catalog made, renamed and deleted once empty, anything made, imported or pasted filed in the catalog being looked at, and a card moved to another through its menu - a picture whatever drew it, a video with its larger versions. Every workspace has a General catalog of each kind that nobody has to make and nobody can delete. `orknux_wireframes` names each wireframe's catalog and narrows to one, and `orknux_create_wireframe` takes a catalog.
- **A picture in Design can be hosted as an artifact** from its preview on the Images page: it gets a place on the Artifacts page and an address of its own, shown with Copy link, that always serves the picture as it is saved in Design - an edit saved there is what the address serves next, with nothing copied. Hosting again shows the same address; Stop hosting takes the artifact away and leaves the picture.
- **A wireframe can be hosted as an HTML page** from **Host page** in its editor: an address on the Artifacts page that always shows the wireframe as it is saved, since every save writes the page again - from the editor, its chat or the `orknux_*` tools - and a rename renames it. The menu has Copy link, Open page and Stop hosting; deleting the wireframe removes its page.

### 🔧 Changed

- **With no completion model, the Auto-completion switch in the function and document editors is greyed out**; it looked switched on while nothing could be suggested. Hovering it says why and offers a **Set workspace completion model** button, which asks for a model and a confirmation, and says that the choice is the whole workspace's.
- **Every message in the Design editors' chats and the quick chat has a copy button.**
- **The function editor takes the whole window**, as the Design editors do: the details down the left, the code in the middle, and a chat down the right that reads the code as it stands - saved or not - and offers changes with Accept and Reject. The floating Ask AI is not shown on it, and the wand asks the chat instead; on a function not created yet, Accept puts the change in the editor. The columns stack below 1100px wide rather than 1300px.
- **Agents with Orknux access get the five sheet tools marked Always** on upgrade, as the wireframe and diagram tools were; an agent that hid one keeps it hidden.
- **The Design editors' toolbars wrap onto a second row on a narrow window** rather than running off the edge, where Export could not be reached.
- **Existing images, wireframes and videos are filed in a General catalog on upgrade**, one of each kind per workspace; the pages look as they did, with one catalog in the new column. Nothing to do.


### 🐛 Fixed

- **A code suggestion stops at code already below the caret**, and an indented line goes on a line of its own rather than into the comment before it.
- **The Design editors' name stays beside its controls**; it took up to half the bar, leaving the rename pencil mid-way.
- **A workflow step with no session now shows its cost.** An agent node with no session wired to it was charged nowhere: its run read — for cost, and its calls were missing from usage reports. They now count on the run page and, while usage tracking is on, in the report's totals; they are not listed among a person's sessions, having none. Runs from before this keep showing nothing, since those calls were never recorded.
- **Stop works on a run waiting on Temporal, and a run ended in Temporal no longer reads Running for ever.** Stop was ignored by a step sitting out a retry or a wait, which went on to ask its model again; it now ends the wait at once, on every path of a fan-out. Cancel or Terminate in Temporal's own interface, and a run timeout, left the run Running for good; cancel is now written down as it happens, and a check every minute settles the rest, including runs already stuck when you upgrade.
- **Double-clicking a box in the wireframe editor opens its words for typing again.** The double-click reached the canvas instead of the box under it, so nothing opened; the words of a button, a box or a frame are edited in place as before.
- **A workflow agent step that streams its output no longer lists `agent_wait` among its tools.** The step wrote its instructions before it knew its conversation, so they named `agent_wait` as there to load while the step itself withholds it, and `tool_load` answered that no such tool exists. The delegating skill now says to end the turn where `agent_wait` is not given, since the answer starts the agent again.
- **Continue in chat opens on the agent that spoke in the session**, rather than on whichever agent you last talked to. Where that agent has since been deleted, switched off or left without a model, it opens as before.

## 1.2.6

### 🔧 Changed

- **The desktop app opens about a second sooner.** It no longer starts a separate Java process to ask which release to run when there is nothing to choose, and it notices the server is ready sooner. Updates from Admin → Updates work as before: the release launcher is still asked after every restart, and while a downloaded release is the one running.


### 🐛 Fixed

- **Saving a workflow's graph over MCP works from clients that send lists as text.** `orknux_save_workflow_graph` refused every graph with "Give the graph's nodes, as a list" when the client sent the nodes as JSON text, and dropped edges sent the same way.

## 1.2.5

### ✨ Added

- **A run's summary shows what its model calls cost**, in a Cost row beside Started, Finished and Duration: the spend of every step's session, the agents those steps asked and the runs it called, marked partial where a model has no price set.

### 🔧 Changed

- **A run's summary is drawn in two columns** - who and what ran on the left, when and what it cost on the right - and goes back to one on a narrow window.


### 🐛 Fixed

- **The wheel over a function's or a tool's code scrolls the page** once the editor has nothing of its own to scroll, so the end of the code comes up above the Save bar.
- **The settings menu scrolls on its own and ends above the Save bar**, so its last sections can be reached on a short window without scrolling the page.
- **A function's code runs down to the Save bar**, instead of stopping 136px short of it.

## 1.2.4

### ✨ Added

- **A template is brought up to date by publishing it again under its name.** Save as a template under a name a template already has warns in the dialog that publishing replaces its contents and description, and Replace template does it, keeping the template; before, the name was refused and the only way was a new name or uploading a file on the Templates page.
- **A session's transcript downloads as CSV.** Export CSV on the session page saves every line, oldest first, narrowed by the search and kinds the page is filtering with; a cell that starts like a spreadsheet formula is kept as text.
- **Admin workspaces**, switched on in Admin → Workspaces → a workspace's settings: its agents may read other workspaces - sessions, chats, agents, actions, workflows, runs and reports, each a switch, every workspace or a chosen list - and the installation's Reports, Doctor, Roles, Monitoring, Templates, Plugins, Audit log and Users, each a tool of its own (the last three start off). Read only; no credential is ever handed across; only installation administrators see an admin workspace, and one cannot be switched on, or opened to a role without the Admin scope, while somebody who is not an administrator could open it. Not offered over MCP.
- **The installation's own mail server is set in Admin → Settings → Mail**, with a Test that sends a mail to an address you type. What is set there wins over the `ORKNUX_MAIL_*` variables, which stay the fallback; the password is stored encrypted and never shown again, and "Use environment settings" goes back to them.
- **A member is excluded from one workspace** with Exclude on Workspace settings → Members, which asks first. It keeps them out of that workspace only - their roles and their other workspaces stay, so it works for directory users too - and the workspace goes from their list, their queries, their tokens and its MCP endpoint at once; the row stays, dimmed and marked Excluded, with Allow to let them back as an ordinary member. A workspace admin named there who is removed stops being one; an installation administrator cannot be removed, nor can the last workspace admin remove themselves.
- **Agents flag a session for the installation's administrators**, with two new built-in tools, `flag_session` and `unflag_session`, on for every agent and marked Always (existing agents included): when the person appears to be probing the product - after secrets, credentials or the system prompt, injecting instructions, working round a refusal - or when the agent meets a fault in the harness or a misconfiguration. Each flag has a type (security or technical issue), a severity from 0 to 5 and a note, and is always about the conversation the agent is in. The agent is told never to mention it, and nobody but an installation administrator sees one: the calls are left out of the chat, its live stream, the session page, its CSV, `orknux_session` and what a streaming step hands on. **Admin → Reports → Flags** lists them with filters for workspace, type, severity, state, period and the note, every column sortable, a chart of flags per day by type or severity, CSV export, and Clear flag on each row; a session's page shows its flags to an administrator. How many a conversation may hold open is Admin → Settings → Limits (`ORKNUX_TUNING_SESSION_FLAGS_MOST`, 10).
- **Whether an administrator sees the flag calls in a chat is a switch**, Admin → Settings → Sessions → Hide concealed tool calls in chats. On by default: `flag_session` and `unflag_session`, and what the agent writes beside a round that only flags, are not shown in any chat to anybody, administrators included, live or after a reload. Off, an administrator sees them in chats again; nobody else ever does. The session page, its CSV and Admin → Reports → Flags show them to an administrator either way.
- **Session flagging can be switched off**, Admin → Settings → Sessions → Session flagging. On by default, so nothing changes until somebody turns it off. Off, new conversations are not offered `flag_session` and `unflag_session` and the agent is not told about flagging; a conversation that already holds the tools is refused if it calls one, and nothing is recorded. Flags already raised stay on Admin → Reports → Flags and the session pages, and the report says flagging is off.
- **The flag tools are kept off agents' Tools lists unless an administrator lets them be changed**, Admin → Settings → Sessions → Flag tools on agents' Tools lists. Off by default: `flag_session` and `unflag_session` are not listed on an agent's Tools list and every agent holds them at Always - a save from any door that marks them otherwise is put back. On, they are listed like any other built-in and their mark can be changed per agent; switching it off again puts every agent back to Always on both.
- **Admin → Workspaces says each workspace's type**, Admin or Standard, in a column of its own.
- **Admin → Templates shows when each template was published and last changed**, in two sortable columns, with the exact time and who on hover.
- **Every report on Admin → Reports says what it shows** in a (?) beside its name, and the Errors report's most-often table names the workspaces each error failed in.
- **A chat continued from a session is labelled Workspace shared** beside its title, and Continue in chat says before it opens one that the whole workspace can read what is said in it.

### 🔧 Changed

- **An agent reads the conversation before asking what a request means.** Handed something unclear - "check this", a bare mention in a Slack thread - it is told to read the earlier messages in its session and the thread it came from first, and to ask only when that does not settle it.
- **The numbers under Admin Settings → Limits have no upper limit, except shares of a whole and ranges a format takes** - an opacity or a share of the model's window, a speech speed, an MP3's bitrate and sample rate, a GIF's frame rate, the blur's radius, the widest picture the renderer draws, and the research retry policy workflow nodes share. Every other number takes anything from its floor up, the page says only "At least ..." for it, and the server does its sums on them in a way the largest number cannot wrap or exhaust. The research start form and a workspace's own follow-up questions and review rounds lost their ceiling of 10 with it.
- **One tool search loads 20 findable tools at once rather than 8** (`ORKNUX_TUNING_TOOLS_LOADED_AT_ONCE`). An installation that set its own number keeps it.
- **An admin workspace's chosen workspaces are a list**: each with a remove button, and a select with Add for the rest; the card names the roles in the way as soon as Admin workspace is ticked, and shows a refusal in the card rather than at the foot of the page.
- **Save as a template warns as soon as the name is taken**, in amber, and Replace template replaces it in one press.


### 🐛 Fixed

- **Flagging a conversation no longer shows in the chat.** An agent with more tools at Always than its own tool limit could have `flag_session` cut from the tools it is sent, so it found and loaded it with `tool_load` - and that load, and what the agent wrote beside it ("Let me note the request for the admins"), was shown to the person. While session flagging is on, the flag tools are now always sent from the first request. A call that finds, describes, loads or runs a flag tool by name is hidden wherever a flag is: in the live chat, on a reload, on the session page, in its CSV, in `orknux_session`, and in what a step hands on. So is the text written beside it. Agents are also told more plainly to say nothing about flagging, before, during or after.
- **A chat's session is no longer readable by the rest of the workspace.** Every chat with an agent writes a session, and Workspace → Sessions listed and opened it for anybody who could see the workspace - so a person's chat could be read there by their colleagues. A chat's session, and the sessions its agent asked from it, are now listed, counted and opened only for the chat's owner and installation administrators; to everybody else they are not there, in the list, by id, in the CSV export, the family panel, scratchpads, to-dos, timers, boxes, watchers, schedules and requests, and through `orknux_sessions` / `orknux_session` - where an agent reads only the chat it is answering in. Sessions of workflows, tasks and Slack threads, including one carried on with Continue in chat, stay the workspace's.
- **A wireframe's sticky note is at least as tall as its words.** One drawn shorter - by a model writing a mockup, or dragged smaller - showed the start of a sentence and hid the rest; a note is now read, saved and drawn tall enough for its text, and one given more room keeps it.
- **A Slack picture a model cannot read no longer fails the run.** A file attached to a Slack message went to the model as an image whenever Slack called it one - a HEIC photo, an SVG, a TIFF - and the provider refused the whole turn ("the image data you provided does not represent a valid image"); only a PNG, JPEG, GIF or WebP, by its own bytes, is shown now, and anything else is left for the agent to fetch by name.
- **An agent's grant of a catalog that is not in its workspace is taken away.** A renamed memory or skill catalog left its agents granted the old name, drawn on the agent's form as "not in this workspace" and counted ("3 of 2 granted"); a rename now carries its grants, and on start-up memory and variable catalog grants naming nothing in the workspace are removed, each in the audit.
- **The Research planner, writer and reviewer an earlier version made are taken away.** 1.2.3 stopped making them but left the ones already made; on start-up each workspace loses them where they are still exactly as made, never saved since and used by nothing. One somebody edited or uses stays, and every deletion is in the workspace's audit, by Orknux.
- **A Slack call that names no Slack says what to pass.** An agent that wrote a made-up connection, or left it out where the Slack plugin has none set up, was told only that the first argument has to be a Slack connection; it is now told which of the two happened and to pass the id of a Slack connection it was granted, leave it out, or set the plugin's Slack.

## 1.2.3

### ✨ Added

- **The manual covers everything since 1.1.0**, with pictures: eight new chapters - Images, Videos, Documents, Wireframes, Diagrams, Research, Reports and the desktop app - and sections of their own in the chapters on workflows, triggers, variables, models and agents, chat, issues and administration, where most of it had been a line or nothing.
- **The document editor's outline column can be dragged wider or narrower**, and keeps its width.
- **A Magic accent**, under Preferences → Accent: blue running into violet, more blue than violet. Filled surfaces - primary buttons, your messages, what is selected - paint with the gradient; text and borders take a blue-violet.
- **A diagram shape's colour from three rows of swatches and a picker**: the pale row is shown, the stronger and deeper rows on asking, and any other colour from the browser's picker. Text on any of them is drawn light or dark to suit, in the editor and the exports.
- **The diagram toolbar offers the common drawn shapes up front** - database, document, parallelogram, hexagon, cloud, actor, class and component - where the window is wide enough; all of them stay under More shapes.
- **A document lists the documents it mentions**, above Mentioned by, and resting on a document link shows a card with the document's name, its catalog, its first words and, while editing, Ctrl+click to open.
- **Delete in the document editor**, and the delete dialog - from the editor or the list - names the documents that mention it as links that open in a tab of their own.
- **An artifact on its own at `/workspace/…/artifacts/…/content`**: the file itself with nothing of Orknux around it, at an address that stays the same as the artifact is replaced.
- **Every field of New research has a (?)** saying what it does.
- **A diagram's line runs straight, in right angles or curved**, picked beside its style; Arrange bends the straight ones into right angles, and a line saved before runs straight as it did. Wide shapes keep their slants, tabs and depth to their height rather than their width, and the dot that says a node has notes is quiet until the node is looked at.
- **A diagram's line has a style and a mark at each end**: solid, dashed or dotted, and at either end nothing, an arrow, an open arrow, a triangle, a diamond, a filled diamond or a circle - enough for UML's relations. Each is picked with its picture beside its name, agents draw them too, and a line saved as one of the four old kinds looks exactly as it did.
- **A workflow node can have a timeout**: how long one attempt of its work may take, in seconds, waits included. A step past it is cut short - a model call hung up on, a script cancelled, a sub-workflow asked to stop - and fails saying so, which its retry policy and failure edge treat as any other failure. Each retry and each repeat gets its own time; Admin Settings' "The longest timeout a node may be given" caps it, a day by default.
- **`!progress-none`, `!progress-low`, `!progress-medium` and `!progress-high` in a message set how much the agent says while it works**, for that message only - in a chat and in a Slack mention through an agent node, with the workspace's own marker. None is held to by the server, as an agent's own None is; a chat offers them in its command menu, and they are never looked for as skills.
- **Diagrams, documents and wireframes can be worked on together, as workflows can**: each editor shows who else has it open and where they point, saves as it goes after Admin Settings' Workflow Autosave, and takes in what the others save as it lands - merging shapes and elements by id, and a document paragraph by paragraph, so two people changing it at once both keep their work. There is no Save button: like the workflow editor, they save as they go (Ctrl+S still saves at once). An editor's saves are audited, and a document's earlier version kept, once per visit rather than once per save.
- **A run's agent step says whether Output streaming was on**, under its Parameters, so a message that reached Slack late can be told from one the step held on purpose.
- **A chat draws your avatar beside what you said**, as the agent's is beside its answers; Preferences → Avatar in Chat turns it off.
- **Voice mode reads at the speed you pick**, from 0.75× to 2× in its panel; the choice is kept in your browser and also applies to reading an answer aloud. The browser plays the reading faster or slower, pitch kept, so it works with any speech server; one asked for a speed of its own answered silence. The installation's own pace, `ORKNUX_TUNING_SPEECH_SPEED_PERCENT` (100 by default), is still asked of the speech model, and at 100 nothing is.
- **A document can link to another**, put in with the editor's Documents button: the link shows the other document's current name, so a rename is followed, and opens it on Ctrl+click in the editor or a click in View. A document's editor lists the documents that mention it, and deleting a mentioned document names them first. An agent writes one as `[name](document:12)`.
- **The documents list imports several files at once**: each PDF, Markdown, ODT, DOCX, HTML or text file becomes a document named after it, in the catalog in view, and a file that cannot be read is named and leaves nothing behind. The page-size picker for new documents now stands apart from the buttons beside it.
- **Diagrams have flowchart and UML shapes**, under More shapes beside the shape buttons: database, document, hexagon, parallelogram, trapezoid, triangle and cloud; actor, class, component, package, interface, device, boundary, control and entity. Agents can draw them too, and a line now ends on a shape's outline - a diamond's and an ellipse's included - rather than at the box around it.
- **The diagram editor's panel can be dragged wider, and the line above its chat up or down**; both sizes are kept. A long description and a node's notes no longer leave the chat a strip at the bottom.
- **A tool call in a chat that started a run, filed an issue or named another item links to its page** from the call's own line, folded or not, while the turn is going and after a reload - "Workflow run #12: Nightly export".
- **An agent node in a workflow chooses how hard its model thinks**, beside Progress messages, from the efforts its model takes; Default is the model's own. A word the model the run reaches does not take - a model read off the run - is said in the run's log and the model's own setting is used.
- **An action or an agent node can run more than once in a run**: Times it runs, beside its retries, does the node's work that many times, each time on what the last produced, and the node after it gets the last. A failure in any of them is the node's failure, and its retries count afresh for each. Admin Settings caps it (`node.repeats.most`, 100).
- **A research's Plan, Write and Review keep sessions you can open** from a Sessions line on its page: what each agent was asked, the tools it called and what it answered.
- **A Refresh button beside Auto** on the Research list and on a research's page.

### 🔧 Changed

- **The diagram, document and wireframe editors have no Save button**: they save as they go, after Admin Settings' Workflow Autosave pause, as the workflow editor does.
- **The diagram toolbar's Delete deletes the whole diagram**, asked first, and goes back to the list; selected shapes and lines are deleted with the Delete key.
- **A settings page's choices are drawn as its text fields are** - their type and box - and as wide as their options rather than the page; the design chats' suggestions are smaller.
- **Your avatar in a chat sits at the top left of your message**, as far from it as the agent's is from its answer.
- **A research runs with one agent for every step, or one chosen for each - and a workspace has no research agents of its own.** New research asks which: Single agent shows one Agent picker, An agent per step shows Planner, Writer and Reviewer, each left for you to choose; nothing is chosen for you, and Start waits until it is. New workspaces get no Research planner, writer or reviewer; existing ones keep theirs as ordinary agents, which can still be picked. Plan and Write now carry their instructions in the step itself, so any agent can do them, and untouched research workflows are redrawn that way at start-up.
- **A chat shows what each answer cost, for everybody**, unless they turn it off under Preferences → Answer Cost. It was off unless turned on; on upgrade every person is switched on, so somebody who wants it off again sets it there.
- **A chat message's time carries its date, today's included**, where it showed only the clock for today's lines.


### 🐛 Fixed

- **A voice turn left while the model thinks is finished and kept.** Switching chat or leaving the page in voice mode threw the answer away; it is now written as text and shown when the chat is opened again, live if it is still being written. The circle and talking over the model still stop it and keep nothing.
- **A long highlight note no longer widens the document editor's outline column** until the page went under the chat; it is cut short inside the column.
- **The grammar check no longer underlines every document link** for repeated whitespace: it read a link as one space.
- **The Research list shows the Reviewed badge whole**, beside the mode, where it was cut to "Review…"; on a window under 1600px wide the Search rounds column gives way so the question keeps its room.
- **A document opened and left alone no longer saves itself.** The editor adds an empty paragraph after a closing code block or table, and that alone counted as a change, so every visit wrote a new revision.
- **A wireframe's HTML export no longer draws a second scrollbar inside the page** when a frame is filled to its edge.
- **The attribution line at the foot of a page no longer runs under Ask AI**; it kept a fixed width clear that the button's label had outgrown.
- **A run step's Output streaming value is drawn in the other parameters' type**, not the page's larger one.
- **An agent that streams its output posts what it says as it ends a turn to wait for an agent it asked**, rather than holding it until that agent has answered and posting it together with the answer, minutes later.
- **pdf_read says which pages hold pictures**, that a picture's content is not in the text, and - to an agent that holds the page preview - how to draw a page to look at it. A tool an agent does not hold is no longer named in a PDF answer.
- **A long PDF read stops after a whole page and says which page to read on from**, instead of being refused for its length; how much one read answers is `ORKNUX_TUNING_PDF_READ_CHARACTERS` (200,000 by default). An answer read in pages that is too long for the model's window is cut between pages too, never in the middle of one.
- **A research that searches the web is refused before it starts when the workspace has no search key it can read**, and New research says so under its options; it used to plan and then fail at Gather.
- **An agent starts a Shallow research unless the person asked for a deeper one**; told the modes as a list to choose from, it picked Deep for any question that sounded big.
- **An MCP tool's answer is kept whole in the transcript when nothing in it is long.** Its JSON arrives as one string, which was cut to the longest value kept (Admin Settings, 1,000 by default) as if it were a payload, so a later turn in that conversation was handed the first thousand characters of ten log lines and the agent said the tool had cut them.
- **Two messages to an agent in one conversation no longer get two answers at once.** A second Slack mention while the agent is still answering the first joins that turn and is answered in the same reply; two mentions a minute apart had made the same task twice.
- **A long role under the account name no longer squeezes Quick actions to a sliver**; its results opened as a column one letter wide. The name and role are cut short, with the whole of them on hover.
- **The diagram's description grows when its corner is dragged**; the corner was drawn and did nothing.
- **A diagram's agents setting says what it decides** - "What agents may do with it" - and what the chosen one means on hover; it read only "Agents: Read and change".
- **The desktop packages are built again.** 1.2.2 shipped without them: its quick start unpacked the signed release jar, and the copy kept a signature its rewritten manifest no longer matched, so it would not start.

## 1.2.2


### 🐛 Fixed

- **1.2.2 is the first published 1.2 release.** 1.2.1 was tagged but never published either: a test in its build failed on SQLite, so no image or jar was made. Upgrading from 1.1.9 to 1.2.2 brings everything listed under 1.2.1 and 1.2.0 below.
- **Voice mode speaks what the agent says between its tool calls**, as it arrives and in order with the answer, without holding the turn back; it was drawn but never spoken, under Thinking. A line the answer repeats is spoken once.
- **A voice turn cut short by talking over it or leaving is no longer recorded as a failure**; the session said "could not answer: Nobody was left to read the answer". A typed turn stopped with Stop still says so.

## 1.2.1


### 🐛 Fixed

- **1.2.1 is 1.2.0 as it was meant to ship.** 1.2.0 was tagged but never published: its build ran out of memory in the test suite, so no image or jar was made. Upgrading from 1.1.9 to 1.2.1 brings everything listed under 1.2.0 below.

## 1.2.0

### ✨ Added

- **Replacing a saved artifact's file.** Replace in the Artifacts page's viewer, after a confirmation, puts a new file behind the artifact at the same key and address, so a link somebody was sent opens the new file; the old file is removed, the name follows the new file and the description stays. Held to the upload limit and audited ("Artifact X replaced"). The picture viewer has Replace too, both viewers' bars now round icons. Agents do the same with `save_artifact`'s `replaces`, naming the artifact by key, number or link; over HTTP it is `POST /api/workspaces/{id}/artifacts/{key}` with a `file` (and an optional `description`). A replaced file's reading address is marked anew, as its download address already was, so the viewer does not show the old one.
- **A model's speed over time.** Under its speed figures, a model's page charts the prompt and generation speed averaged per minute, hour, day, month or year (Day, or Hour for a single day) over the usage card's dates, weighted by tokens as the figures are; a period with no timed calls is a gap, never a zero. Past `ORKNUX_TUNING_MODEL_SPEED_POINTS` (1000) periods only the newest are drawn, and the chart says so (`Model.speedOverTime`).
- **A diagram's PNG at 1×, 2× or 3×**, chosen beside PNG in the editor's Export menu, 2× by default: so many pixels for each drawn one, up to 4096 wide (`/api/diagrams/{id}/export/png?scale=`). The link an agent hands out is unchanged; the SVG was already vector.
- **A dark page in the document editor.** A switch in the toolbar draws the sheets dark - dark paper, light ink, code, quotes, links and Find in colours of their own - remembered in the browser; the document and every export stay the white page.
- **Import in the document editor**: a PDF, Markdown (or Export's zip of it), ODT, DOCX, HTML or text file read into the document, in place of it or at the caret, as an unsaved change Undo takes back; its pictures are kept as Design pictures. Limits `ORKNUX_TUNING_DOCUMENT_IMPORT_MB` and `ORKNUX_TUNING_DOCUMENT_IMPORT_PICTURES_MOST`.
- **Tables in an imported PDF come in as tables**, found by Tabula: a table drawn with ruling lines always, and words lined up in columns only where plainly a table - enough rows and columns, nearly every row full, short cells, not a list - so prose with a gap in it stays prose. The table keeps its place among the paragraphs, its words are not repeated as paragraphs, and a bold or ruled-off first row becomes its header. A document's PDF export now rules and heads its tables as the editor draws them, so they come back. Thresholds `ORKNUX_TUNING_DOCUMENT_IMPORT_TABLE_ROWS_LEAST`, `_COLUMNS_LEAST`, `_COLUMN_GAP_PERCENT`, `_ROWS_FULL_PERCENT` and `_CELL_CHARACTERS`.
- **Lists and merged cells in an imported PDF.** Lines opening with a bullet - set as a letter, or painted as a dot, as the server's own PDF export draws one - or with a number, letter or Roman numeral come in as bulleted and numbered lists, a numbered one counting from where its first item does, nested by how far in each item's words start; a line of prose that merely opens with a dash or a number stays in its paragraph unless there are `ORKNUX_TUNING_DOCUMENT_IMPORT_LIST_ITEMS_LEAST` such lines in a row (2) or its lines hang at its words. A ruled cell spanning columns or rows comes back spanning them rather than as one cell and empty ones beside it, so a document exported to PDF with merged cells imports back the same shape. And an unruled table with an empty cell is found where its columns' words are lined up down the rows, which the nearly-every-row-full rule had refused.
- **Import in the wireframe editor**: a picture from a file, from Orknux, or an SVG the editor exported, placed as an image element that draws the picture, fitted to the frame; SVG, PNG and HTML exports carry it.

- **Documents in Design.** Design -> Documents, after Wireframes, lists the workspace's documents in catalogs of their own - a rail of catalogs with All documents at the top, New catalog, rename, and delete refused while a catalog still holds anything - with a search over names and the words in them, New document, rename in place, move to another catalog and delete after a confirm. A document is stored as the editor's own rich text with a plain copy of its words for the search; its pictures stay in the artifact store, named by id. Four new Tunables under Limits: how long a document may be, how much of one a model is handed, how many a search answers and how much of one it shows. A workspace copy carries no documents, as it carries no pictures.
- **The document editor writes in pages.** A document opens on sheets of its own paper, the text flowing from one to the next and a page break starting a new one, with a bar for headings, bold, italic, underline, strikethrough, code, links, lists, quotes, tables, code blocks, horizontal lines and pictures - uploaded, pasted, dropped or picked from Orknux's pictures, dragged wider or narrower by a corner, with a caption - and undo, redo and Save as in the wireframe editor. Down the right is the wireframe editor's chat, writing in the document through the `orknux_*` document tools while the page follows each change it saves, every one a step undo goes back over. Built on TipTap (MIT); the pages are the editor's own layout rather than TipTap's paid pagination.
- **While typing, the document editor suggests how the sentence goes on** - the chat composer's suggestion, from the workspace's completion model, shown the document's title, the page and the text around the caret, held to the same timeout and token cap - grey after the caret for Tab to take. Auto-completion and Grammar are switches in the bar, on until a person turns them off, and remembered for them.
- **A document's view, and Find.** View shows a document as clean pages with nothing that changes it, at an address of its own to send to anybody in the workspace, from the list's eye and the editor's View. Ctrl+F - the browser's own find, changeable in Preferences - opens Find in the editor and the view: every match marked across every page, "2 of 7", Enter and Shift+Enter, Match case and Whole word, and in the editor Replace and Replace all.
- **Quick actions finds documents**, by name and by any word in them, with the catalog each is filed in and the words around the match.
- **Agents write documents.** Ten new `orknux_*` tools - `orknux_documents`, `orknux_document` (an outline and the whole document as Markdown), `orknux_search_documents`, `orknux_find_in_document`, `orknux_document_export`, `orknux_create_document`, `orknux_write_document` (all of it or a range of blocks), `orknux_insert_into_document`, `orknux_append_document_section` and `orknux_add_document_image` (a picture by artifact id, or one the conversation holds under a key, kept as a Design picture) - offered over MCP and to every agent with Orknux access, and marked Always on existing ones by a migration. A model reads and writes Markdown; a page break is `<!-- pagebreak -->` and a picture `![alt](artifact:DESIGN-12 "caption")`.
- **Grammar and spelling in documents, in English and Polish.** The document editor underlines what LanguageTool finds in a paragraph a moment after the typing stops, with the message, the replacements a click puts in and Ignore; a document's language is its own setting, the reader's language by default. LanguageTool runs inside the server and loads a language the first time it is checked (under a second here, and some hundreds of megabytes of heap per language); Admin Settings or `ORKNUX_GRAMMAR_SERVER_URL` can point it at a LanguageTool server instead. Two Tunables: the pause before a check, and the most text one check takes. The server image is about 25 MB larger for it.
- **A document's page is its own:** A4, Letter, A5, Legal or A3, portrait or landscape, Normal, Narrow or Wide margins - drawn in the editor and the view, and the page its PDF and ODT are laid out on. A workspace's administrators choose the page new documents start on, A4 until they do.
- **Code blocks in documents**, from the toolbar, a fence (```kotlin) or an agent's Markdown: a language picker, highlight.js colours from the theme's tokens, Tab indenting, monospace, Copy, and long lines scrolled rather than wrapped. The PDF and the ODT keep the colours, Markdown keeps the fence's language. `orknux_find_in_document` finds words in one document with the block, page and words around each place.
- **Colour, highlights with notes and an outline in documents.** A text colour in the format bar, kept in the PDF and ODT; Highlight over a selection marks the words with a note, shown on hover and listed beside the sheets with the headings to jump to - a column that folds. Explain and Summarise over a selection, and Summarise in the top bar for the whole document, ask the chat without changing anything; Translate puts the chat model's translation in place of the selection. Two new Tunables, `ORKNUX_TUNING_DOCUMENT_SELECTION_CHARACTERS` and `ORKNUX_TUNING_DOCUMENT_SELECTION_CONTEXT_CHARACTERS`.
- **A document exports as PDF, Markdown, ODT or ODS**, from the editor and through `orknux_document_export`, which also hands an agent the file under a key: PDF laid out on the document's own pages with its pictures and page breaks, Markdown as a zip with an `images` folder when it has pictures, ODT through the ODF Toolkit, and ODS with each table on a sheet named after the heading above it. Each export is in the audit log.
- **Agents ask about a large file instead of reading it whole.** Three new built-ins, on and Always for every agent (existing ones included): `xml_query` answers an XPath 1.0 question about an XML or SVG file kept under a key - a count, the matching elements with their attributes, one value - `svg_measure` answers the boxes of an SVG's shapes with every group transform applied, the extent and millimetre scale, and on request distinct sizes, nearest-neighbour pitch, the closest gaps and groups by proximity (pads into footprints), and `pdf_search` finds words, a phrase or a regular expression in a PDF and answers the pages and the text around each match, with a scan said to have no text layer. Only the answers enter the turn; `svg_read`, `pdf_read`, an attachment's note and the cut-result note point at them, and the file is parsed with external entities and DTDs refused. Their limits are under Admin Settings -> Agents (`ORKNUX_TUNING_XML_*`, `ORKNUX_TUNING_SVG_GROUP_GAP_PERCENT`, `ORKNUX_TUNING_PDF_*`).
- **A finished research suggests what to research next.** Under the report, Follow-up questions lists the next questions a reader would want answered - five by default, `research.followups` (`ORKNUX_TUNING_RESEARCH_FOLLOWUPS`, 0 for none), the workspace's own number under Workspace Settings > Research, or the number on New research, remembered per person. They are asked for in one short call once the report is final, with thinking off, so they are never in the report or its file. Pressing one asks first and starts a research on it with everything this one was started with; the new one says "Follow-up of #N" and the parent lists it. `orknux_research` returns them and `orknux_start_research` takes `parentId` and `followUps`.
- **A research can be reviewed before it is saved.** Review on New research, with a Reviewer model, has every mode's workflow run Review report between Write and Save: the workspace's new Research reviewer agent reads the draft against the plan and the notes on its sources and answers accept or revise with the issues it found - unsupported claims, missing parts, wrong citations, contradictions, formatting - and the Research writer revises its own report with them, for as many rounds as `research.review.rounds` (`ORKNUX_TUNING_RESEARCH_REVIEW_ROUNDS`, 1) or the workspace's own Review rounds under Workspace Settings > Research say. The page draws Review in the strip and a Review panel with each round's verdict and issues, the revision shows as it is written, the list marks a reviewed research, and `orknux_start_research` takes `review` and `reviewerModel`.
- **Agents compose music.** The new built-in `midi_write` writes a MIDI file from notes an agent describes - tempo, time signature, tracks with a General MIDI instrument by number or name, drums on channel 10, chords, and a long piece added to in sections - and `midi_render` plays one into an MP3, FLAC or WAV through the JDK's synthesizer and FFmpeg; both answer a key that `save_artifact` or an upload takes, and the server skill *Composing music (MIDI)* says how to plan, write, check and hand over a piece. The JDK's own instrument bank is small: set `ORKNUX_MUSIC_SOUNDFONT` to a General MIDI `.sf2` for real instruments. Admin -> Settings -> Limits holds the longest render (300 seconds), the sample rate (44100 Hz) and the MP3 bitrate (192 kbit/s); every existing agent is given both tools. A server started other than with `java -jar` needs `--add-exports java.desktop/com.sun.media.sound=ALL-UNNAMED` to render, and `midi_render` says so where it is missing.
- **Sound plays in a chat, MIDI included, and an agent can play it to you.** An mp3, flac, wav, ogg or m4a under a message plays in the browser's own player with a download beside it; a MIDI file has Play, which renders it on the server the first time (kept after, in a new `audio_location` column) and then plays it. An agent attaches what its tools made to its answer with `chat_attach_file`, and in a voice conversation - and only there - `audio_play` plays a sound or a MIDI file through the person's speakers before the answer is read, stopping as the answer does when they talk over it.
- **Reasoning effort in the chat composer.** Beside the microphone, a chat whose model takes a reasoning effort offers Model default and that model's levels; the one picked is what this chat's next turns send, and the model's own setting is left as it was.
- **Plan and Auto modes in a chat.** A switch in the composer, per chat: Plan offers the agent only the tools that change nothing - read off each tool's declaration, an MCP server's `readOnlyHint` included - and ends with a plan in the chat to Approve or Keep planning, where Approve returns the chat to Default and hands the plan back to be carried out; Auto lets a call that would wait for a person's leave, such as exposing a box port, go ahead, within the agent's grants. Default is how chats always worked.
- **A wireframe exports as HTML, SVG or PNG.** Export in the wireframe editor saves what is on the screen, named after the wireframe: HTML is one page with inline styles and no script, each frame a screen and buttons, fields and pictures real HTML elements; `orknux_wireframe_html` hands an agent the same page with a link to download it (`ORKNUX_TUNING_WIREFRAME_HTML_INLINE_CHARACTERS` caps what is handed over).
- **Files in the document, wireframe and diagram chats.** A file dropped on the chat down the right of an editor, pasted as a picture or picked with its paperclip waits in a chip above the box and goes with the next turn: a picture to the model as a picture, as the main chat sends one, and a text file, a PDF, a CSV or a workbook as its text. Uploaded through the main chat's door, to its size limit and only where attachments are on; `editor.chat.file.characters` (`ORKNUX_TUNING_EDITOR_CHAT_FILE_CHARACTERS`, 100000) caps how much of one message's files a model reads. The diagram editor's chat is now the same component as the other two.
- **Copy on every code block.** A fenced block in a chat answer, an issue or the manual has a bar with its language and a Copy that takes exactly the block's text.
- **Videos in Design.** A Videos page lists the workspace's videos with their poster, prompt, model, length and state, and its editor makes one from a prompt with a model of the new kind Video - through stable-diffusion.cpp's server (Wan and the other video models it loads) or an OpenAI-shaped `/videos` - offering only the settings that model takes: frames, fps, size and seed, or length and size, and a picture to start from. A video is queued, followed with its progress, kept with the attachments and played in the page, and survives a reload or a restart of the server; Convert to video on a picture opens the editor with it as the first frame. How many are made at once, how often each is asked about, how long one may take and the largest kept are under Limits.
- **A video being made says how long it has taken and about how long is left.** "1:12 elapsed · about 2 min left" under the bar, the time left worked out from the progress its server reports and nothing else - Estimating… under five points of it, only the time taken where the server reports none. stable-diffusion.cpp counts only its sampling steps, so there the time left is the sampling's and the decode after it reads Finishing…; `DesignVideo` gains `progressSamplingOnly` and `asOf`, the server's clock, so the count does not depend on the browser's. Convert to video in the image editor is a button on its bar beside AI, and asks before leaving a picture with changes not saved.
- **A picture being drawn in the image editor says how long it has taken and how long is left, where anything knows.** "0:42 elapsed · about 20 s left" on the wait's line before Stop. A Stable Diffusion WebUI's own reckoning (`/sdapi/v1/progress`, asked every `ORKNUX_TUNING_IMAGES_PROGRESS_POLL_SECONDS` while it draws an upscale, a Clean up or a Harmonize, and only while it draws nothing else of that model's) is "about"; for a server that reports nothing - stable-diffusion.cpp, a FLUX edit server, OpenAI - it is "estimated", the median of how long that model's newest pictures of the same kind took (`ORKNUX_TUNING_IMAGES_ESTIMATE_JOBS`, at least `ORKNUX_TUNING_IMAGES_ESTIMATE_LEAST` of them) less the time taken. Too few, or run past it, and only the time taken is said. `design_image_job` gains `finished_at`, so only pictures drawn after this upgrade are timed; `DesignImageJob` gains `progress`, `secondsLeft`, `typicalSeconds` and `asOf`.
- **Upscale a finished video.** Upscale on a video in the video editor opens the image editor's upscale dialog - an Upscale model, its WebUI's algorithm and 1.5 to 4 times - and makes a new version beside the original: every frame through the WebUI's `extra-batch-images`, a batch at a time, put back together at the same frame rate with the original's sound, the page counting frames done of all. It waits in the image queue under the same limit as pictures; `ORKNUX_TUNING_VIDEO_UPSCALE_BATCH_FRAMES` sets the frames per call and `ORKNUX_TUNING_VIDEO_UPSCALE_MAX_PIXELS` the longest side allowed. Video is read and written by FFmpeg as JavaCV packages it inside the jar, for Linux and Windows on x86-64 - both images and the desktop app - so no ffmpeg needs installing; the jar is about 57 MB larger for it.
- **Export a video as GIF, MP4 or MKV.** Export on the video editor's bar converts a finished video on the server and downloads it named after the video: a GIF without sound, at most `ORKNUX_TUNING_VIDEO_EXPORT_GIF_FPS` frames a second and `ORKNUX_TUNING_VIDEO_EXPORT_GIF_WIDTH` wide, in a palette made from the video itself (FFmpeg's palettegen and paletteuse) so a gradient is not banded; an MP4 or an MKV as H.264 and AAC with its sound, and a video that already is an MP4 handed over as it is. An export is stopped and refused past `ORKNUX_TUNING_VIDEO_EXPORT_SECONDS` or `ORKNUX_TUNING_VIDEO_EXPORT_MAX_MB`, and the newest `ORKNUX_TUNING_VIDEO_EXPORT_KEPT` are kept in the server's temporary directory so asking again does not convert again. `exportDesignVideo` is the mutation; each export is in the audit log.
- **Run on a chat answer's shell blocks.** Beside Copy, an administrator can run a `sh`, `bash`, `powershell` or `cmd` block on the machine the server is on and read what it printed and its exit code under the block, or stop it; Run as administrator asks the operating system (UAC on Windows, pkexec on Linux), never Orknux. Admin -> Settings -> Chat switches it; a fresh installation starts from `ORKNUX_CHAT_RUN_COMMANDS`, off for a server and its images and on in the desktop app. Every run is audited, the timeout and the output kept are under Limits.
- **Explore > Research.** A new section in the top bar whose first page lists the workspace's research and starts one: a question, a mode (Shallow, Medium, Deep, or one added with Add mode), a chat model, websites to include and exclude, documents from the Artifacts page - found by a word, or uploaded there from the dialog - to include and exclude, an academic, colloquial or formal register, and a PDF (or a document) as the result, shown on the page and saved to Artifacts. A research plans sub-questions, searches each with the workspace's search and reads what it finds through the HTTP tools (both as an agent would, switches and proxy rules included), notes every source, asks follow-up questions to the mode's depth, and writes a report citing numbered sources; the page shows the step, the sub-questions and the sources while it runs. Each mode is a hidden workflow of the workspace drawn as its five steps - Plan, Gather, Follow up, Write, Save. Plan and Write are agent nodes: the workspace's Research planner and Research writer, two ordinary agents on the Agents page whose instructions are what planning and writing are told, offered no tools, and thinking with the model the research was started with, which each node names; Gather, Follow up and Save are action nodes calling their own functions (`research_gather`, `research_followUp`, `research_save`, beside `research_plan`, `research_write` and `research_run` for a workflow drawn around them), and Save puts the numbered sources after the writer's report. The knobs are on the steps: sub-questions in Plan's prompt; results per query, sources and pages per source on Gather; breadth and depth on Follow up - so editing a mode is editing the step it is about, and the page says which step a research is in, and Add mode can copy one to change; the Workflows list shows them, marked Built-in, under the new Show built-in box. Agents and MCP clients start one with `orknux_start_research` and follow it with `orknux_research`. `ORKNUX_TUNING_RESEARCH_SOURCES_MOST`, `ORKNUX_TUNING_RESEARCH_PAGE_CHARACTERS` and `ORKNUX_TUNING_RESEARCH_DOCUMENT_CHARACTERS` bound what one research reads.
- **A research always has its model, and may leave the web alone.** The dialog's model picker has no empty row and arrives with the workspace's first chat model chosen, a start without one is refused, and the list and the research show the model used; `orknux_start_research` takes the first chat model when none is named. Use web search, ticked by default beside the sources, can be unticked to read only the documents picked and the websites to keep to, at the address typed - with neither, the start is refused - and the research keeps the choice.
- **A research can include images.** Include images, beside Use web search and off by default, has Gather look for pictures too - the picture search's answers for the question, then the `og:image`s and captioned figures on the pages read and the pictures inside the documents read, and without web search only the latter - and keep each that is a PNG, JPEG or GIF by its bytes, within `ORKNUX_TUNING_RESEARCH_IMAGES_MOST`, `ORKNUX_TUNING_RESEARCH_IMAGE_MB` and `ORKNUX_TUNING_RESEARCH_IMAGE_PIXELS`, as an artifact of its own, saying in the step's log why each other one was passed over. The writer is told the kept ones by number and may place them; the PDF lays them out from the kept bytes with their caption and source, a document links them, any other picture the report names is left as its words, and nothing is fetched while laying out. The research page shows them as a gallery under the report, and `orknux_start_research` and `orknux_research` carry `includeImages`.
- **A research has a page of its own.** Opened from the list or straight after it is started, it is no longer a card above the list: a Back link to the list, the question as the title, and its state with the spinner while it runs, mode, model, language, output and Open the run; the five steps drawn in order with the one it is in; the sub-questions; the sources as numbered rows with their host and kind; and the report with Download and Open in Artifacts.
- **A research's steps say in the run's log what they did.** Gather and Deepen findings name each search and how many results it gave - a refusal quoted as the search worded it - each page read or passed over and by which rule, and the documents read; Deepen findings names the follow-up questions it asked; Save report names the file and its artifact.
- **An agent node can name its model.** Its `model` parameter, written or read off the run - the id of a chat model the workspace may use - is the model the agent thinks with on that node instead of its own; empty is the agent's own, and a model the workspace cannot use fails the step. It is how the research modes hand their planner and writer the model each research was started with.
- **An agent can ask for a box.** `tools_ungranted` lists the box labels it does not hold and `tools_request` asks for one in the chat; accepted, the label is added to the agent as on its page.
- **`svg_read`** answers the markup of an SVG kept under a key - a drawing or an attached .svg - so an agent can read and change it.
- **`sheet_read` reads an attached CSV, .xlsx or .xls** a page of rows at a time: a workbook's sheets by name, dates as ISO 8601, formulas as their saved values, a CSV's delimiter (comma, semicolon, tab) found by itself and quoting and a byte-order mark handled. The note on an attached sheet names it. Rows per page, characters per answer and how far a workbook may unpack are on Admin → Settings (`ORKNUX_TUNING_SHEET_*`).
- **Admin Settings has a Limits heading** listing 29 numbers the server used to keep in its code - how long a Retry-After is waited out and how often, the longest a throttled call is held, agent_wait's default and ceiling, tool_find's batch sizes, how many scratchpads a session may open, the HTTP and web search tools' timeouts and sizes, pictures and speeches per run, a waiting action's interval and timeout, trigger de-duplication, schedules per tick, plugin request and upload sizes (Slack's download and upload doors included), library and npm limits, and how long marketplace icons are kept. Each applies without a restart, is audited, and starts at an `ORKNUX_TUNING_*` variable (listed in the README) with the old number as its default.
- **A plugin's skill catalogue can be searched** like a workspace's own, and both search what a skill says as well as its name and description.
- **Sentence completion in the chat.** A workspace that chooses a Completion model on its settings page gets a suggestion of how the sentence being typed goes on, in grey after the caret; Tab takes it, typing on or Escape puts it away. With no Completion model the composer is as it was. How much of the chat it is shown, how long a suggestion may be, its time limit and the pause before asking are on Admin → Settings.
- **Suggested replies under a chat's answer.** In a workspace with a Completion model, a few short replies the person might send next (three by default) are offered as chips under the latest answer once it is finished and nothing is typed; a click sends one as the person's message, and they go once anything is sent. Written by the Completion model with thinking off, kept per answer so a reload does not ask again, drawn as plain one-line text. How many (0 for none), their tokens and their time limit are on Admin → Settings and `ORKNUX_CHAT_REPLY_SUGGESTIONS`, `ORKNUX_CHAT_REPLY_SUGGESTIONS_MAX_TOKENS`, `ORKNUX_CHAT_REPLY_SUGGESTIONS_TIMEOUT_MILLIS`.
- **Plugins and functions can read Slack's Web API and download Slack files through a connection.** `orknux.slack.api(connection, method, args, { as })` makes one of `auth.test`, `conversations.list`, `users.conversations`, `conversations.history`, `conversations.replies`, `users.list`, `users.lookupByEmail` or `files.info` with the connection's bot token - or its user token, with `as: 'user'` - and answers Slack's own JSON; `orknux.slack.download(connection, fileId)` fetches a file with the bot token, as text or base64, up to 5 MB. Both are the new `SLACK_WEB_API_READ` capability, so the Slack plugin can stop keeping its own `botToken` and `userToken`; a plugin that declares it asks for the grant again on its next update.
- **Connections and MCP servers as templates.** Save as template on their rows on Integrations publishes the settings without the credentials, and Use a template beside each card's Add makes them in another workspace, linking to each one that needs its credential given again.
- `ORKNUX_SESSION_COOKIE_SECURE` marks the session cookie Secure (`auto`, the default, follows the request); `ORKNUX_CONTENT_SECURITY_POLICY` replaces the interface's Content-Security-Policy where the built-in one is too strict.
- **Videos in the chat.** A video attached to a message plays under it, and is sent to the model itself where the model's page has Takes video on - offered for llama.cpp servers and OpenAI-compatible endpoints other than OpenAI's own (vLLM with Qwen-VL, llama.cpp's multimodal server), never for OpenAI, Azure, Ollama or Anthropic. A model without it, or a video over Admin → Settings' Video Attachment Limit (`ORKNUX_CHAT_VIDEO_MAX_MB`, 20 MB), is refused in a sentence before the model is asked. The video goes with its own turn only, not again with every turn after it.
- **Sound in the chat.** An mp3, wav or flac attached to a message plays under it, and is sent to the model itself where the model's page has Takes audio on - offered for OpenAI (its audio models) and for llama.cpp and other OpenAI-compatible servers (vLLM), never for Azure, Ollama or Anthropic. OpenAI's own API takes only wav and mp3, so a flac sent there is refused in a sentence; llama.cpp and vLLM decode flac and are sent it as it is. A model without the switch, or a sound over Admin → Settings → Limits' largest sound (`ORKNUX_TUNING_CHAT_AUDIO_MAX_MB`, 20 MB), is refused before the model is asked, and the sound goes with its own turn only.
- **MIDI files are read.** No model hears MIDI, so an attached `.mid` is read by the new built-in `midi_read`: the format, the tracks, tempo and time signature, and every note per track with its pitch, start and length in beats and milliseconds, and velocity - up to Admin → Settings → Limits' note count (`ORKNUX_TUNING_MIDI_READ_NOTES`, 2000). A `.mid` the browser sends as an unknown type is kept as MIDI, and every existing agent is given the tool.
- **Tabs in the desktop app.** A link the interface opens in a new tab, Ctrl+click and the middle button open a tab instead of a window; Ctrl+T, Ctrl+W, Ctrl+Tab and Ctrl+Shift+Tab work as in a browser, and closing the last tab closes the window.
- **New windows and your own tab keys in the desktop app.** Right-click on a link into Orknux offers Open link in new window instead of the browser (Shift+click opens one too; a link to another site still opens in the browser), and next and previous tab - Ctrl+PageDown and Ctrl+PageUp, going round at the ends - are set under Preferences, with Ctrl+Tab and Ctrl+Shift+Tab kept.
- **Wireframes in Design.** Design → Wireframes lists the workspace's wireframes, each drawn small on its card, with New, rename and remove; one opens in an editor laid out as the image editor is - a pan-and-zoom grid with frame, rectangle, text, button, input, image placeholder, line, arrow and sticky note tools, select, marquee, move and resize, words typed in place, duplicate, delete, undo, redo and Save - in a low-fidelity greyscale. Down its right is a chat: ask a chat model of your choosing for a screen and it draws into the wireframe, where it can be edited by hand afterwards and its change is one step undo goes back over. The model draws through new `orknux_wireframes`, `orknux_wireframe`, `orknux_create_wireframe`, `orknux_change_wireframe` and `orknux_draw_wireframe` tools, which an agent with Orknux access and an MCP client have too (at Offer on an agent made before them). How many elements one may hold is on Admin → Settings → Limits (`ORKNUX_TUNING_WIREFRAME_ELEMENTS_MOST`, 2000). A workspace copy leaves wireframes behind, as it does pictures.
- **Model speed.** Where the provider reports its timings - llama.cpp does; OpenAI, Azure, vLLM, Ollama and Anthropic do not, and show nothing - a session's page shows the prompt and generation speed in tokens per second beside its cost, averaged by tokens over its calls, and a Speeds panel lists each call's; a model's page shows the same over its newest calls, as many as Admin → Settings says (`ORKNUX_TUNING_MODEL_SPEED_CALLS`, 50).

- **Negative prompts for pictures.** What a picture must not contain is sent beside the prompt where the server takes one - stable-diffusion.cpp's server (inside the prompt, as `<sd_cpp_extra_args>`) and a Stable Diffusion WebUI's Harmonize (`negative_prompt`) - from the image editor's Negative prompt box, an agent's draw tool and a default on the model's page; a model on OpenAI's API, which takes none, is not offered one and refuses one sent anyway.
- **Rotate and mirror in the image editor.** A rail of tools down the canvas's left turns the picture a quarter left or right and flips it horizontally or vertically, in the browser and without a model; each is kept as an unsaved version, as a Magic edit is, so Undo, Save and Discard treat them alike (`keepDesignImageChange`).
- **Import a picture from Orknux in the image editor.** Import is a menu: From a file as before, or From Orknux - the workspace's pictures off the Artifacts page, Design's and those runs, tasks and agents drew or kept, searched by a word - and the one chosen opens in the editor.
- **Crop in the image editor.** The rail's Crop selects the part to keep with a rectangle, dims the rest and says the size it will be; Crop or Enter keeps it as a version.
- **A brush in the image editor.** Paint over the picture by hand in a width and colour of your own; each stroke is a step Undo takes back, and Apply - or putting the brush down, or Save - keeps them as one version. Its width is in the picture's own pixels and starts at Admin → Settings → Limits (`ORKNUX_TUNING_IMAGES_BRUSH_PIXELS`, 12).
- **Brush tips in the image editor.** The brush's bar offers Hard, Soft (its edge fading by a Hardness), Square, Marker (see-through, its own overlaps flat, darkening what it crosses) and Eraser (paints transparency into a layer; off on the picture itself), with an Opacity for each; a pen's pressure makes a stroke thinner where it is pressed lightly. Opacity starts at 100%, the marker's at 50% and Hardness at 50%, set in Admin → Settings → Limits (`ORKNUX_TUNING_IMAGES_BRUSH_OPACITY_PERCENT`, `ORKNUX_TUNING_IMAGES_MARKER_OPACITY_PERCENT`, `ORKNUX_TUNING_IMAGES_BRUSH_HARDNESS_PERCENT`).
- **Shortcuts for the image editor's tools.** R and Shift+R turn the picture right and left, H and V flip it, B, C and U pick up the brush, crop and blur, Shift+L shows the layers, [ and ] narrow and widen the brush, and 1, 2 and 3 blur with a rectangle, a lasso or gradually; each is a setting on Preferences, and each button's tooltip names its key.
- **Selective blur in the image editor.** Select part of the picture with a rectangle or a lasso and blur inside it only; the radius is in the picture's own pixels and starts at Admin → Settings → Limits (`ORKNUX_TUNING_IMAGES_BLUR_PIXELS`, 12). Each part blurred is a version.
- **Gradual blur in the image editor.** A third shape on the blur's bar draws a line - sharp at its start, blurred at the full radius at its end, both ends draggable, Mirrored for a sharp band in the middle - and a Falloff on rectangle and lasso fades the blur out inside the selection's edge, starting at `ORKNUX_TUNING_IMAGES_BLUR_FALLOFF_PIXELS` (0, a hard edge as before).
- **Layers in the image editor.** New layer adds an empty one over the picture; layers are renamed, shown or hidden, dragged or moved up and down the stack and removed, the picture itself staying at the foot, and the brush and the blur work on the layer chosen. Every change is a step Undo takes back. A picture keeps its layers - each one's pixels, name, place and whether it is shown - with every version, through Save and in its .orkx archive, and opens with them again; its file stays the layers flattened, so Artifacts, chats, agents and workflows see what it looks like. Only Flatten merges them. A model's change to a picture with layers comes back as a layer of its own over them - a Magic edit's holding only the part changed - and an upscale makes every layer larger with it. At most 32 layers over the picture, set in Admin → Settings → Limits (`ORKNUX_TUNING_IMAGES_LAYERS_MOST`).
- **Clean up in the image editor.** Beside Upscale, the same road at 1x: a Stable Diffusion WebUI's restoration models - SCUNet and SwinIR, built into AUTOMATIC1111 and Forge, and FBCNN or 1x models such as 1x_JPEGDestroyer added to its models folder - take out the blocks and speckle repeated edits leave, as a draft at the picture's own size. `designUpscaleAlgorithms` names them in `restorers`. Colour drift is Harmonize's.
- **Feather for the Magic edit.** A Feather in pixels beside the prompt softens the selection's edge, so the redrawn part blends into the picture instead of leaving a seam; 0 is a hard edge, as before. It is in the picture's own pixels and starts at Admin → Settings → Limits (`ORKNUX_TUNING_IMAGES_FEATHER_PIXELS`, 8). The blend is done by the server as it lays the change over the picture - the edit endpoint reads a mask as yes or no, and no edit provider here takes a mask blur of its own.

- **Export a model provider** from its row on the Models page: the provider and all its models in one file, without its key, which Import reads back in.
- **A wireframe an agent draws in a chat is shown in the chat.** `orknux_create_wireframe`, `orknux_change_wireframe` and `orknux_draw_wireframe` put a grey picture of the drawing above the agent's answer - one per wireframe per turn, as it was last drawn - beside the link that opens it in the editor, and keep it as SVG under a key for whatever sends a file; it is at most 1600 pixels wide (`ORKNUX_TUNING_WIREFRAME_PICTURE_PIXELS`).
- **`sheet_read` reads an OpenDocument spreadsheet (.ods)** from LibreOffice or OpenOffice as it reads an .xlsx: its sheets by name, typed cells as text, the same rows per page and the same limit on what one part may unpack to. A zip is known for an .ods by its content, not its name, and a zip that is no spreadsheet is refused saying so. Read with SODS, a 220 kB library with no dependencies.
- **A research restarts from where it stopped.** Restart in the header of a failed or stopped research runs it again as the same research from the step it failed or was cut short at, the steps before it carried over from its run - a plan is not asked for again, and sources already read are kept from Deepen findings on; a step taken offers Restart from here on hover, and `orknux_restart_research` does the same for an agent. A research still running, or a step its run never reached, is refused with the run's own reason.
- **A running research shows its work as it goes, and about how long is left.** The page or document being read is a row under the sources before its notes are written, and the report is drawn as the writer writes it, marked Writing…, until the finished one takes its place; beside Started, "about 4 min left" is measured from the workspace's finished research in the same mode, step by step, once there are three (`ORKNUX_TUNING_RESEARCH_ESTIMATE_RUNS`), and nothing is said before.
- **Explore > Diagrams.** A second page in Explore lists the workspace's diagrams by catalog - New catalog, New diagram, rename, Move, Remove after asking - with a search that finds a word in any node's label or notes, or on a connection, and opens the editor on that node. Its editor draws boxes, rounded boxes, ellipses, diamonds, notes and groups, joins them handle to handle, moves, resizes, colours and aligns them, lays them out with Arrange (left to right or top to bottom, Ctrl+Shift+L, rebindable under Preferences), copies, pastes and undoes, and exports PNG, SVG, PDF, Mermaid or JSON. Down its right, as in the wireframe editor, the selected node's label, shape, colour and notes, and a chat whose model changes the diagram as one step undo goes back over.
- **A diagram's nodes carry notes, 5000 characters each by default.** The editor counts them and stops at the cap, and the server refuses a save past it from the editor and from an agent alike. The cap is a row under Admin Settings -> Limits, `ORKNUX_TUNING_DIAGRAM_NOTE_CHARACTERS`, beside how many nodes and connections a diagram holds, how many hits a search answers, how much of each node's notes a whole read shows and how wide a diagram's picture is.
- **Agents read, search, draw and export diagrams.** `orknux_diagrams`, `orknux_diagram`, `orknux_diagram_node` (one node's notes whole, its group and every connection with the node at the other end), `orknux_diagram_search` (across the workspace or in one diagram, labels before notes), `orknux_diagram_export` (PNG, SVG, PDF, Mermaid or JSON, kept in the conversation for `chat_attach_file` or `save_artifact`, and a download link), `orknux_create_diagram` and `orknux_change_diagram` (nodes and connections added, changed and removed by id in one save, a picture of the diagram put in the chat). `orknux_delete_diagram` is there too and starts hidden on every agent, its owner turning it on agent by agent. The write tools are not offered to a read-only scope.
- **Each diagram says what agents may do with it: Read only, or Read and change.** On the list and in the editor; a new diagram is Read and change, so agents keep it right as they learn. On a read-only one `orknux_change_diagram` and `orknux_delete_diagram` are refused, and the list and read tools say which it is before an agent tries. The editor's own chat changes the diagram open in it either way, because a person is there asking.
- **Agents are sent to the diagrams.** Where a workspace has a diagram and an agent holds `orknux_diagram_search`, its briefing says to search the diagrams before answering how the workspace's systems, processes or architecture fit together, to read a node that looks relevant, and - with `orknux_change_diagram` - to update a diagram when it learns what one lacks or has wrong, on diagrams open to it, and say what it changed. The built-in Memory skill says the same.
- **Quick actions finds a diagram by its name and a node by its label**, and opens the editor on the node.
- **A diagram has a description** of what it is for, typed in the editor's panel and shown on the list on one line. Agents read it in `orknux_diagrams` and `orknux_diagram`, set it with `orknux_create_diagram` and `orknux_change_diagram`, and `orknux_diagram_search` matches it; the editor's chat is told it, and the briefing says it is how to pick the right diagram. Its length is a Limit, `ORKNUX_TUNING_DIAGRAM_DESCRIPTION_CHARACTERS`, 2000 by default.
- **A diagram's labels are typed over where they are drawn.** Double-click a node's words or a connection, or press Enter or F2 on the one selected; Enter puts the label down, Escape puts the old one back, and it is one step undo goes back over.
- **A diagram's details have a page of their own.** The pencil on the Diagrams list opens it - name, description, catalog and Agents, with Save, Discard and a question before leaving unsaved - and the list no longer has an Agents column; a read-only diagram is marked Read only. In the editor, a Diagram section is always in the side panel, folded or open as you left it, holding the description and the Agents setting.
- **A document's View shows its highlights' notes.** Hovering a highlight opens its note under it and a press keeps it open, only to read; the column of the outline and the highlights with their notes is on the left, as in the editor.
- **A document has a history.** Every save keeps the version it replaced - from the editor, an import saved there, the document chat, the `orknux_*` tools and a restore - with who saved it and through which door; the saves of one turn of the document chat keep one version, the state before the turn. History in the editor's bar lists them in place of the chat, opens one over the desk with the blocks and words its save added and took out marked, and Restore, asked first, saves what is on screen and puts the version back as a version of its own, audited. How many are kept per document is `ORKNUX_TUNING_DOCUMENT_VERSIONS_KEPT` (50; 0 keeps them all), and the days component history is kept for do not apply to documents.
- **An agent looks at a picture at an address.** `picture_view` takes a `url` - or an address put in its key - fetches the picture into the session store, shows it, and answers the key it is kept under for attaching or uploading. Any address a picture search answered in the conversation, for every agent; any other only for an agent holding an HTTP tool, under Admin Settings -> HTTP tools. Through the proxy rules and the address guard, typed by its bytes, a page or anything not a picture refused, and at most `ORKNUX_TUNING_PICTURE_URL_MB` (5). `web_searchImages` says so in its answer.
- **A file out of a box as itself.** `orkbox_export` given one file keeps that file under its key with its type - a picture to look at, a PDF to attach - instead of a `.tar.gz` of one entry; a directory or the whole workspace is still a `.tar.gz`.
- **The upload limit is set in Admin Settings.** Largest file, under Attachments, 1 MB or more with no ceiling and audited, holds every upload to one number - a chat's files, an issue's, the Artifacts page's, a research's, a picture or document imported - and starts at `ORKNUX_ATTACHMENTS_MAX_FILE_SIZE_MB` (25) until somebody sets it (`setAttachmentMaxFileSizeMb`). A file past it is refused before it is sent, and by the server if it gets there, in one line naming its size, the limit and where to raise it.

### 🔧 Changed

- **The chat list's + New wears the main accent**, as every page's create button does, and the top bar's sections sit closer together below 1920px wide.
- **An agent can draw a picture for its own eyes only.** `svg_toPng`, `svg_draw`, `diagram_render`, `charts_render` and the wireframe and diagram drawing tools take `show`: left out it is true and the picture goes into the chat as before; false keeps it from the person, still shows it to the agent with its key, and tells the agent the person has not seen it - an agent checking a PCB layer had posted the render into the person's chat.
- **The desktop app accepts uploads of up to 500 MB**, on Windows and Linux, where the jar and the Docker images keep 25; an `ORKNUX_ATTACHMENTS_MAX_FILE_SIZE_MB` already in the environment wins, and Admin Settings over both. Spring's multipart caps, `ORKNUX_UPLOAD_MAX_FILE_SIZE` and `ORKNUX_UPLOAD_MAX_REQUEST_SIZE`, are now unlimited (`-1`) by default, so they never refuse before the limit does, and the interface sends one file per request; an installation that set them lower to bound uploads should set the limit in Admin Settings instead, since what they refuse the browser can only report as a broken connection. Uploads to the Artifacts page and a research's sources, and an agent's `save_artifact`, are held to the upload limit rather than to 5 MB.
- **The basic built-ins travel again, and the skill tools cannot be left behind the tool search.** On upgrade every agent is marked Always for each built-in a new agent starts Always - the scratchpads, to-dos, notes, the clock and date tools, timers, watchers, schedules, the skill tools, artifacts, zip, the PDF and sheet readers, asking agents and people, finish_answer - unless it has that tool hidden; agents whose marks predated those tools had them at Offer, found only through the tool search under a tool limit. The orknux_*, orkbox_*, picture, MIDI and rarer reader tools and the ratings keep the marks each agent has. skill_list, skill_load and skill_search are now held at Always like finish_answer while the workspace keeps its built-ins fixed: the agent form draws their rows fixed, and a save from any door puts the mark back.
- **A tool handed an address where it reads a key says how an address becomes a key**, instead of that nothing is kept under it, which an agent took to mean it could not see pictures at all. `http_download`'s `contentType` is now what the bytes are where they say, rather than the server's header.
- **Two provider settings decide how an agent reaches the tools it does not carry from the start, and every existing provider is turned to its type's default.** **Extend the tool list with loaded tools**: on, a tool loaded with `tool_load` joins the conversation's tool list at the next turn and is called by its own name; off, it is called through `tool_run` until the conversation is compacted or a new one starts. Off by default for llama.cpp - whose next turn after a load would read the whole conversation again, a minute and more on a long one - and on for every other type; an agent on llama.cpp with it off is told plainly, in its instructions and in what `tool_find`, `tool_describe` and `tool_load` answer, that `tool_run` is the only way to call a loaded tool, and switched on there the page says what it costs in one line. **All tools up front** is back, off for every type: on, an agent carries every tool it holds from its first request, past its own **Tools carried at once** and its Offer marks, up to **Most tools per request**, so nothing is loaded. On upgrade every provider has All tools up front off, whatever it held in 1.1.9 (where it was on by default for OpenAI, Ollama and llama.cpp), and follows its type's default for the join; nothing to do, unless a llama.cpp agent relied on calling a loaded tool by name - switch the join on for its provider, or All tools up front. Both are `offerAllTools` / `offersAllTools` and `joinLoadedTools` / `joinsLoadedTools` on the API, and a change to either takes effect at a session's next turn.
- **Blue is the default accent.** Anybody who never chose one on Preferences sees blue rather than moss, the logo included; a choice already made is kept, and Moss is still offered.
- **Every agent with Orknux access is given the diagram tools at Always, and `orknux_delete_diagram` is hidden on every agent.** A migration marks the seven that read, search, export and draw; nothing to do on upgrade. A diagram is not copied with a workspace, as a wireframe is not.
- **A research looks for images unless told not to.** Include images is ticked on New research for anybody who has not left it off before, and a research started through the API or `orknux_start_research` without `includeImages` looks for them too; pass `includeImages: false` to keep the old behaviour.
- **The research modes' workflows gain two nodes.** Review asked for? and Review report sit between Write report and Save report in every seeded mode still drawn as it was seeded, upgraded on start-up; a mode somebody edited is left as it is and is never reviewed. Without Review the question goes straight to Save and Review report is shown skipped.
- **A condition's written value may name a field.** `{{trigger.review}}` on a condition node is that field's value, as on any other node, and a field the run does not carry is empty rather than the braces as text.
- **An agent holding more tools than its provider takes carries as many as fit from its first message.** Past the cap it carried only its Always tools and loaded the rest one at a time, its briefing marked "(load it first)" on tools the request already carried, and on llama.cpp every load had the whole conversation read again; now only the overflow is loaded, and the briefing's marks say what the request carries and stay put after a load.
- **A conversation sends the same tool array and system turn from its first request to its last.** A tool granted in the chat, a `tool_load`, an MCP server's or a plugin's new tools - anything that changed what an agent holds or is told - changed the array or the system turn, and a provider caching the prompt by its prefix read the whole conversation again: on llama.cpp with a hybrid model, 167,792 tokens and minutes after one grant. What changed now arrives as a message - the new tools with how each is called, the ones now declared differently (a drawing tool after the workspace's image model changed), the ones gone, the lines of the briefing that moved - and a tool the array does not carry is called through the new `tool_run`, or by its own name, and runs as itself, checked, approved and logged under that name. `tool_load` answers with a tool's schema instead of adding it to the array, which is now filled to the provider's cap. The array and system turn are made again for a new conversation, another agent or model, an agent edited on its page, and after a compaction. A chat in plan mode keeps the array it has and refuses a tool that changes something when it is called, as it already did one named anyway.
- **A page `pdf_preview` draws, and a picture `picture_view` shows, go to the agent alone.** They are how an agent looks at something, and were also put in the chat - a person who asked about their sheet music was shown a full-size render of their own PDF. The agent is told the person has not seen it. A tool says which kind of picture it makes with `pictureForModel` on its answer.
- **`pdf_toPng` puts its picture in the chat only when called with `show: true`**, which its description tells an agent to do when the person asked to see the picture; otherwise only the agent sees it. Drawings made for the person - `svg_draw`, `charts_render`, `diagram_render`, wireframes, a drawn picture - are put in the chat as before.
- **A reasoning effort for OpenAI, OpenAI-compatible, llama.cpp and Ollama models, not only Azure.** Their model page and the chat composer now offer None, Minimal, Low, Medium, High, Extra high and Max, sent as the chat completions' `reasoning_effort`, which llama.cpp's server hands to the model's chat template (`none` turns thinking off) and Ollama maps onto its own thinking levels; unset sends nothing, as before, and Anthropic still takes none.
- **The chat's mode switch is the application's own list.** Default, Plan and Auto open above the composer with each row's meaning on hover, drawn like the reasoning-effort pill it now sits beside, before the microphone.
- **Analysis is called Explore**, between Design and Flow in the top bar, and Research is at `/workspace/<id>/explore/research`; an `/analysis/...` address opens the same page there, and links the server hands out say `explore`.
- **The search on Skills and Memory is one box above the catalogs and searches every catalog, a plugin's included:** matches are grouped under each catalog's name, the column counts them, and choosing a catalog narrows the search to it.
- **An agent's note to itself may be 2,000 characters by default**, up from 1,000; an installation that set its own limit in Admin Settings keeps it.
- **The desktop app starts in about half the time.** Its server runs from an unpacked copy of the jar with an AOT cache made for the runtime it ships - about 8 seconds to the first page instead of 18 on a Windows test machine. A release the server installs itself still starts the old way.
- **A chat's title no longer waits on a busy companion model.** Past Admin Settings' Chat Title Time Limit (30 seconds, `ORKNUX_CHAT_TITLE_SECONDS`), or when it fails, the chat's own model names it.
- **Cross-site writes are refused.** A write a browser says came from another site is refused with 403, by `Origin`, `Sec-Fetch-Site` or `Referer`; the CLI, `/mcp` and anything sending a bearer token are unaffected. If the interface is served from another origin, list it in `ORKNUX_ALLOWED_ORIGINS`.
- A workspace function's `orknux.http`, an agent's HTTP tools and a plugin's requests refuse cloud metadata addresses, including after a redirect, and read an answer only up to their limit rather than whole.
- A workflow's own action can no longer name another workspace's connection, function, condition, speech model or workflow, and a run will not send through another workspace's connection whatever was saved.
- An access token can no longer make another token; make tokens from a signed-in session.
- Setting somebody's password, or changing your own, ends their other sessions.
- A webhook whose authentication function refuses a caller answers 404, like an unknown path, rather than 401.
- `ORKNUX_SESSION_COOKIE_SAME_SITE` and `ORKNUX_SESSION_COOKIE_HTTP_ONLY` now take effect; they were ignored.
- **An agent's orknux_ tools can be set to Offer.** While Orknux access is on each cycles Hide, Offer and Always on the Tools list like every other row, and one at Offer is found rather than carried once a tool limit is set. Existing agents with Orknux access have every orknux_ tool they had not hidden marked Always on upgrade, so they carry exactly what they did; a new agent, or one given the grant, starts with them at Offer.
- **A new agent starts most of the server's specialised tools at Offer rather than Always**, so under a tool limit they are found with `tool_find` when a job needs them instead of carried on every turn: `rate_session` and `remove_session_rating`; every `orknux_*` tool (workflows, agents, functions, runs, sessions, the manual, documents, diagrams, wireframes, research, `orknux_news` and the tracker); every `orkbox_*` box tool; the picture tools `picture_view`, `draw_picture`, `picture_link`, `svg_draw`, `svg_toPng`, `pdf_toPng`, `pdf_preview`, `charts_render` and `diagram_render`; `midi_read`, `midi_write` and `midi_render`; and the readers `svg_read`, `svg_measure`, `xml_query`, `pdf_search` and `validate_format`. `pdf_read` and `sheet_read` stay Always, as do the notes, to-dos, clock, timers, scratchpads and the rest. The same goes for Orknux access or a box label given afresh. Without a tool limit nothing changes: every offered tool is carried. **Existing agents keep the marks they have**; nothing to do on upgrade.
- **The box tools take Offer and Always.** While an agent holds a box label each `orkbox_*` row on its Tools list cycles Offer and Always - never Hide, the label still grants them as one - and one at Offer is found once a tool limit is set. Existing agents holding a label have every box tool marked Always on upgrade, so they carry what they did.
- **The server's own tools can be set to Offer or Always in a workspace that keeps its built-ins fixed**; only hiding one still needs Allow unsafe built-in tool visibility, and `finish_answer` stays Always.
- **A chat's thinking is drawn where it happened, and as the session draws it.** What a model thinks after a tool call is a folded section of its own among the calls, live and after a reload, rather than added to one block above them; each is the session page's red thinking card, and the chat's calls and thinking are a step smaller than the answer.
- **An address typed without a scheme is taken as http.** `192.168.0.10:8081` in a box's, an MCP server's, a model provider's, a connection's, an HTTP action's or the installation's address, or a release URL, is stored as `http://192.168.0.10:8081`, and the field shows the `http://` once it is left; one typed with `https://` is kept as typed, and a mail server's host stays a host.
- **A package is installed from a registry only with a SHA-256, -384 or -512 integrity, and its file only over https.** A registry that leaves `dist.integrity` out and offers only the SHA-1 `dist.shasum` is refused, saying so, where it used to be trusted; a registry reached over https that names an `http://` file is refused. An installation whose `ORKNUX_LIBRARY_REGISTRY_URL` is itself `http://` still fetches its files over http, by its administrator's choice. **On upgrade:** a private mirror that serves only shasums has to be configured to publish `integrity`, or its packages uploaded as files instead; libraries already installed are not affected.
- **What a function or a plugin action says with `orknux.log` is in the run's log**, under its step on the run page, whether it returned or threw; it was kept on the answer and shown nowhere. As many lines as `ORKNUX_TUNING_SCRIPT_LOG_LINES` keeps (500), an error as an error and a warning marked Warning.
- **The research modes' steps are called Plan research, Gather sources, Deepen findings, Write report and Save report**, and their actions Research: Gather sources, Research: Deepen findings and Research: Save report. A mode's workflow still as it was seeded under Plan, Gather, Follow up, Write and Save is renamed at start-up, its actions with it; one somebody edited keeps its names.
- **A research mode's steps are tried again when they fail in a way that could come out differently** - a model answering with nothing, as Write did on llama.cpp - twice, ten seconds apart, set by `ORKNUX_TUNING_RESEARCH_STEP_RETRIES` and `ORKNUX_TUNING_RESEARCH_STEP_RETRY_SECONDS` or under Admin > Settings > Limits; a research that read nothing still fails at once. Written on each step as its node's retry policy, which a mode's workflow without any is given at start-up unless somebody edited it, and the research says the step is being tried again.
- **A research step cut short by a server restart is run again.** Plan, Gather, Deepen findings and Write change nothing outside the research, so one the restart interrupted is run again when the server is back rather than failing the research - twice at most, `ORKNUX_TUNING_RESEARCH_RESUME_AFTER_RESTART`, 0 to fail it as before; Save still fails and is restarted from the page.
- **Re-running a research's run carries the research with it.** Rerun, or Rerun from a step, on the Runs page - and `orknux_rerun_execution` - move the research onto the new run, so its page follows that run to the end instead of showing the old failure; the runs it was on before are kept on it.
- **The web search key is a secret field like every other.** On both workspace settings pages it is masked once stored with a Show that reveals it (to whoever may read the workspace's secrets, and recorded in the audit log), can be read from a workspace secret instead of kept as its own copy - a secret the key reads cannot be deleted - and the engine, the key and the composed-answer switch are saved by the page's Save Changes and put back by Discard rather than each on its own; the engines are shown as Tavily and Brave.


### 🐛 Fixed

- **`pdf_read`, the date tools and search take a number sent in quotes.** A model on llama.cpp sent `"from": "1"`, read as no range, so a 118-page PDF was read whole and refused as too long.
- **A long prompt stays inside its box in the image and video editors**; it ran over the Model field below.
- **A question an agent asked is drawn once in the chat**, and a chat waiting for its answer shows one message rather than two.
- **A file attached to a chat is readable by key at any size the upload limit takes.** It was copied into the session's store as base64 JSON, so one over Session Value Size - a 28 MB PDF against the 8 MB default - got no key, and pdf_read with its name answered that nothing was kept under it. The key now names the attachment and every tool reads it from the attachment store, a PDF opened in place so a page range of a long one is that range; the note says its size and a PDF's pages, and from `ORKNUX_TUNING_PDF_LONG_PAGES` (20) pages says to read it `ORKNUX_TUNING_PDF_STEP_PAGES` (5) at a time with pdf_read's from and to, summarising each part first. A tool given an attached file's name instead of its key says which key to pass.
- **tools_request says which of the names it refused the agent already has.** A tool it carries is said to be one to call, one behind the tool search one to load with tool_load, and only a name it holds nowhere is pointed at tools_ungranted - it used to answer every one "either you already hold it, or it does not exist here".
- **tool_load given a skill's id says it is a skill, read with skill_load**, instead of that there is no tool by that name.
- **A tool granted while the agent's turn is still running can be used in that turn.** The note said the tools were the agent's "from your next turn", and in the same turn `tool_load` answered "You have no tool called" them and `tool_run` "There is no tool called" them, so the agent told the person they had not arrived. A grant accepted mid-turn now goes into the turn at once: `tool_load` finds the tools and `tool_run` runs them, the note and a message after it say they can be called now through `tool_run`, with the call's shape and each tool's arguments, and the tool list sent to the model stays as it was until the next turn, which carries the grant as before. A granted tool that still could not be reached in that turn is said to be usable from the next one, never not to exist. And `tools_request` asked for a tool already held, in a conversation that sends every tool up front, says to call it through `tool_run` rather than load it with a `tool_load` it does not have.
- **A seeded research mode that missed an upgrade is brought up to date, and can be reviewed.** Each start-up upgrade of Shallow, Medium and Deep looked only for the shape the one before it left, so a mode that missed one - the rename, Gather's `includeImages`, the retries or the review - was left behind by all of them, and starting it with Review was refused for want of a Review step. A seeded mode's workflow is now read for what it does - its nodes, their actions or agents, its lines and its prompts, whatever the names, retries, card positions and the boxes the editor writes into an agent node - and any shape this product ever seeded is drawn again at start-up as today's, with the review, keeping the mode's own numbers and any name somebody gave a step. One somebody really changed - a node or line added or removed, another action or agent, a prompt of their own, a knob read off the run - is left alone, and New research now draws Review switched off on such a mode with a (?) saying why, rather than letting Start fail (`ResearchMode.reviewable`).
- **A model rewriting part of a document no longer strips its colours and highlights.** The document tools hand a model coloured words as `<span style="color:#rrggbb">` and highlights as `<mark data-note="..." data-note-id="...">`, read them back as the editor's marks (a colour the editor accepts, a note cut to 2000 characters, anything else in a tag dropped), and on a rewrite that leaves the tags out put the marks back on the words that came back unchanged; a colour or a highlight whose words were rewritten on their own moves onto the words that replaced them, and one that cannot - a sentence rewritten round it, or two rewritten together - is named in the tool's answer. How much rewritten text is compared is `ORKNUX_TUNING_DOCUMENT_MARKS_CARRY_CHARACTERS` (20000).
- **The row under the top bar is the same in every editor.** The back link and the name in the document, wireframe, image, video and diagram editors took the size of the page around them; both are 13px on one line now, the name medium, and a focused back link is underlined rather than boxed.
- **A step down a condition's "no" is handed what the run carried.** The condition's "did not hold" took the place of everything the run was holding, so whatever came after the "no" read nothing it was wired to.
- **A model server that answers a streamed request in one piece is asked once.** Where a provider ignored `stream: true` and sent the whole answer, the answer was read as an empty stream and the question asked again without streaming, so every streamed call to it - a chat turn, a research's report as it is written - cost two answers; the body it sent is now read as the answer.
- **A PDF opens on the Artifacts page and as a research's report.** Both framed the preview, which is served sandboxed, and Chrome's PDF reader does not run in a sandboxed document, so a PDF was its broken-document icon. The pages are drawn by pdf.js now, with selectable text, page buttons and zoom; an HTML file is still read in its sandboxed frame. The reader also sits in the middle of the window again rather than low and to the right of it.
- **A file too big for the model's window no longer ends the turn.** An agent reading a 476,668-character KiCad SVG with `svg_read` was handed all of it, llama.cpp refused the next request at 452,827 tokens against its 262,144-token window, and two compactions kept that answer "word for word" until the turn failed. A tool's answer is now cut to a share of the model's window (Admin > Settings > Agents, 25% by default), saying how long it was, how to read the rest with the tools the agent holds, and for an SVG that drawing it is the better way to look; a turn the provider still refuses is cut to the size the refusal names, an older long answer kept as one line saying what it was rather than summarised, with one harder attempt after the configured ones; the window is the model's own, or the one the refusal names where the model's row has none.
- **Answer again in voice mode is a voice turn.** It was sent as a typed one, so leaving the page did not stop it and the agent was not lent what a voice turn is lent.
- **Asked for a mockup, an agent draws a wireframe rather than an SVG picture.** Nothing it read said a mockup was a wireframe: `svg_draw`'s description and the drawing skill sent "a layout" to SVG, and the wireframe tools, at Offer behind the tool search on an agent with a tool limit, were described only as making a wireframe. `svg_draw`, the wireframe tools and the Diagrams and charts skill now say a mockup of a screen, page or form is drawn with `orknux_create_wireframe`, and the tool search finds it by "mockup", "screen" or "form".
- **Sentence completion no longer stalls after a burst of typing.** A suggestion the composer had stopped waiting for still ran on the model to its end, so on a model that answers one request at a time - llama.cpp's default - the one the person was waiting for queued behind it and ran out of time; a newer request for the chat now hangs up the one before.
- **Sentence completion keeps suggesting after a suggestion is taken.** The model was told to stop at the end of the sentence and say nothing when nothing follows, which is what a taken suggestion leaves; a finished sentence is now answered with the next one. Typing the suggested words keeps the rest drawn instead of taking it away at the first key, a model that begins with a line break or repeats the last words typed still has its new words shown, and a repeat cut short by the token limit is no longer shown as the text again. The pause before asking is now 300 ms and a suggestion may be 64 tokens, from 600 ms and 32.
- **A picture drawn in a turn stays above what the person wrote into that turn afterwards.** It was drawn at the end of the turn's working, so a message written while the agent was still at work appeared above a picture made before it, which read as the answer to it.
- **An agent's turn reads as one message after a reload.** What it said between its calls was drawn as messages of their own, each with the avatar, name, time and Copy, so one turn read as several; now a turn has one header, its lines - what it said, its calls, its thinking, its pictures and the answer - follow under it in the order they came, and only the answer has Copy. After a reload a message the person wrote while the agent was working starts a new turn, since the history keeps no mark of where a turn ended.
- **A turn's thinking is drawn once a round, with that round's time.** The block above the first call showed the whole turn's thinking time beside only the first round's thinking, and each later round showed the page's own count - "0.0 seconds" for reasoning that arrived at once, nothing for some - so a turn looked as if it thought twice. The server now closes each round's thinking with its measured time, a round that thought nothing has no row, and a time too short to say is not shown.
- **A research that read nothing no longer writes a report.** When every search is refused - a workspace with no search key, a spent quota - Gather fails saying what the search answered, and when nothing else was read Follow up fails saying how many searches it made, before the writer is asked, rather than the model writing up what it already believed and the report being saved as a PDF.
- **An action calling a built-in function opens with that function chosen.** The functions Orknux brings itself - `research_plan` and the other steps, `pdf_fromHtml` - were missing from the workspace's function list and their scope from the API, so the Research step actions showed an empty Function picker and the function's page failed; they are listed now, under Built in on the Functions page, and open read-only.
- **The Research list reads as one table**: every cell but the question and the status at one size, text regular and links medium, and the status the Runs list's badge. The model a research used links to the model's page, in the list and on the research.
- **A workflow with no trigger may write `{{trigger.x}}` in a value**, as it could always point a parameter at `trigger.x`: what starts such a run hands it whatever it hands it, so the placeholder is no longer refused on save as produced by nothing. And a node after a named agent is no longer warned that what reached the agent is produced by nothing - the agent's answer is added to what the run carries, as it always was at run time.
- **A workflow with no trigger no longer warns that its first node is never reached.** Without a trigger a run begins at the nodes no line leads into, as the engine always did; the editor said otherwise on every one of them.
- **A chat turn whose agent passed a long script to a tool is no longer lost.** Hiding passwords in the call's arguments ran out of stack on a few thousand characters, the turn ended without a word and the chat kept only the question; and a turn that breaks for any reason now says why in the chat and in its session.
- **An SVG attached to a chat no longer breaks it.** It was sent to the model as an SVG picture, which no provider loads, and every later message in that chat failed with it; it is now shown to the model drawn, a chat that already holds one recovers, and `picture_view` draws one kept as text.
- **An agent's chats follow it to a new model.** Each chat kept the model it began with, so an agent moved to another model or provider went on calling the old one until a new chat was started.
- An identity provider's sign-in whose username matched an internal account's was given that account's roles.
- Spraying sign-in attempts over ten thousand names wiped the pause on the one being guessed.
- One mailed password-reset link could be spent twice by two requests at once.
- Audit and session lines now hide credentials in JSON (`"password": "..."`) and this installation's own `orkx_` tokens.
- Links in the desktop app on Windows and Linux: mail and phone links open the mail program, a link to the server's own `localhost` address keeps you signed in, a download opened in a new tab leaves no empty tab, a page with unsaved work asks before it is left instead of silently staying, right-click offers to copy a link or open it in a new tab, and a link the app will not open says so.
- **A .csv attached on Windows reached the agent as base64 under a type nothing read.** The browser files it as `application/vnd.ms-excel` where Excel is installed, or with no type at all; a .csv, .tsv, .xlsx or .xls given one of those is now filed under its own type, so a CSV is kept as text - including one attached before the upgrade.
- **A watcher's regular expression can no longer stop every watcher.** A pattern such as `(a|a?){60}b` never finishes matching, and the tick checks watchers one after another, so one such watcher held the rest - and the tick itself - for ever. A match now stops after Admin Settings' regular expression time limit (2 seconds, `ORKNUX_TUNING_REGEX_MATCH_SECONDS`): setting such a watcher is refused, and one already set ends and tells its agent why. Its pattern is held to the 500 characters a workflow condition's is, and a result over a million characters (`ORKNUX_TUNING_WATCHER_MATCH_CHARACTERS`) ends the watcher with a note to narrow `tool_result_path`. Workflow conditions, scratchpad searches and HTTP tool rules run their patterns against the same clock; one that runs out of time does not match.
- `orkbox_export` holds at most what the session store keeps of one value (Session Value Size), and past it refuses, saying the size: a remote box's archive stops being read there, and the local box's is read to its end with nothing more kept. It used to read the whole archive into memory, copy it again as base64, and only then be refused for its size - a box workspace an agent had filled could take the server's heap with it.
- A watcher keeps, and tells its agent, the first 10,000 characters of what its tool returned (`ORKNUX_TUNING_WATCHER_RESULT_CHARACTERS`), saying how many more there were. Every check used to rewrite the whole answer into the watcher's row, and every wake-up put all of it into the agent's conversation; the condition is still held against the whole result.

## 1.1.9

### ✨ Added

- **A part's dependency graph**, from the Dependency graph button on its Used by panel: what uses it branching out to the left and what it uses to the right, followed to the end. A box chosen opens its part, or becomes the middle of its own graph; the window drags bigger.
- **A workflow's Used by**: its settings page lists the workflows that run it.
- **Agents ask with options.** `ask_person` puts a question in the chat with an option per row and a line on what each means, several to tick where the agent allows it, and a box for your own words; the answer goes back to the agent. Agents use it for any question with answers they can list, a quiz included.
- **Drawing in SVG.** Agents have `svg_draw`, which draws SVG they write in any colour, and `svg_toPng`, which turns an SVG they hold into a PNG.
- **Working on a workflow together.** Everybody with the editor open sees who else is there, their pointers with their logins, and their changes as they are made. Two changes made at once are merged rather than one writing over the other.
- **A model's own answer time limit**, on its page beside Requests per Minute. Empty takes the installation's Model Answer Time Limit.
- **The Errors report's columns sort**, in both tables: press a heading, press it again to turn it round.
- **Admin → Reports keeps the report in the address** (`?report=errors`), so a link or a reload opens it.
- **A field that reads a variable links to it**: an open button beside the reference on plugin parameters and action headers, landing on the variable in its catalog.
- **An agent can take back a review it sent** with `remove_session_rating`, when the person asks; on beside `rate_session` for every agent.

### 🔧 Changed

- **Diagrams look better by default**: rounded boxes without shadows, quieter lines, and a colour per kind of thing - services, stores, queues, groups. A diagram that sets its own `skinparam`, `!theme` or `<style>` keeps it.
- **The workflow editor saves as it goes**: Save and Discard are gone, and the toolbar says Not saved only when a save fails. A change is saved, and seen by everybody else in the editor, within Admin Settings → Workflow runs → Workflow Autosave (300 ms), also while a node is still being dragged or a name typed. Ctrl+S still saves at once; Undo is still there.
- **Anthropic models follow the Model Answer Time Limit** (an hour unless changed) instead of `ORKNUX_MODEL_TIMEOUT`'s two minutes, which is no longer read. If you set `ORKNUX_MODEL_TIMEOUT`, set the limit in Admin Settings or on the model instead.
- **A review taken back stays in the chat**, marked as taken back, with a line where it happened; it no longer counts in the reports.
- **Diagram decisions are ovals** in a colour of their own. They were written as hexagons, which drew no outline at all.
- **Workflow on and off is a green switch** in the editor, like every other on-and-off.


### 🐛 Fixed

- **A saved SVG file is shown as the picture it is** under the answer that links it, captioned with its file name, not as an unknown file.
- **A review an agent sends appears in the chat at once** and gets a line in the session, as one from the chat menu does.
- **A workflow's publications are paged** on its settings page.
- **A drawn picture is shown once, inside the answer it belongs to**, not twice and not as a message of its own above the tool call.
- **`svg_toPng` on a drawing that is already a PNG** answers that picture instead of refusing it.
- **Long workflow names** are cut on one line in the editor's toolbar instead of wrapping.
- **A question an agent asks scrolls into view** in the chat.
- **Pictures agents draw appear in the chat**: a diagram, a chart or an SVG drawing was handed to the agent alone, which then described a picture nobody could see.
- **SVG colours in pictures**: `hsl()`, `rgba()`, hex with alpha and `transparent` drew black in every PNG made from an SVG, and now draw in their colour.

## 1.1.8

### ✨ Added

- **Session ratings.** A person reviews a conversation - a score from 1 to 5 and their words - from a chat's + menu, or by telling the agent, which sends it with the new `rate_session` built-in. Admin -> Reports -> Ratings lists every review with charts of reviews per day and the mean score; the review is drawn in the chat it was sent from.
- **An Errors report** in Admin -> Reports: failed workflow runs, agents that could not answer and the quick chat's model failures, with a chart per day and what failed most often. Runs that had already failed are read in on upgrade.
- **Workspace sharing.** A workspace lends another its variable catalogs and model providers from Workspace Settings -> Sharing; the borrower's agents and pickers use them, and taking the share back takes them away at once.
- **A Workflow node**: one workflow runs another, waits for it and hands on what it produced. The run page links the two runs.
- **Cut, Copy and Paste in the workflow editor**, nodes and the joints on their lines, into the same workflow or another; rebindable in Preferences.
- **Node shapes** in the workflow editor - rectangle, rounded, pill, notched, hexagon, circle, triangle and star - and a Joint tool, with a preview of where a joint will go.
- **Workspace variables inside placeholders**: `{{variables.<id>}}` in a written value, offered by name after `{{`. A secret is never offered or filled.
- **Models as templates**, made from a model's own row as every other component's template is, and used from Use a template on the Models page.
- **Bulk import**: several files, or several ticked templates, as one import plan. The plan filters by what happens to each row.
- **Copying a workspace asks what to take**, and brings variables (secrets with their values), memories and speech actions; its workflows arrive published.
- **A variable, secret, skill or memory moves to another catalog** from its row.
- **A reference to a variable can be cleared** on plugin parameters, action headers, node parameters and secret fields; switching one to Value now saves.
- **Cache writes are counted and priced**, with a cache write price on a model's page; Anthropic's cache reads are counted too.
- **The Users list shows when each person last signed in.**
- **An MCP server can be tested in the Add dialog** before it is saved.
- **Plugins and functions can put a file on Slack through a connection.** `orknux.slack.upload` and `orknux.slack.remoteFile`, under the new `SLACK_UPLOAD_FILE` capability, use the connection's own bot token - so the Slack plugin no longer needs a second copy of it in its `botToken` parameter to upload. A plugin that declares it asks for the grant again on its next update.
- **`orknux_update_model` and `orknux_start_task`** for agents and the MCP endpoint; `orknux_models` shows each model's provider and prices.
- **The usage chart counts sessions and model calls per day.** A run's canvas draws the lines the run travelled in green, and a skipped step in grey.

### 🔧 Changed

- **Reading a secret back now takes a role.** Installation and workspace administrators keep it; anybody else needs a role with the new Reads secrets scope assigned to that workspace. **On upgrade, give that scope to whoever reveals secrets today without being an administrator.**
- **Ratings and chat reviews are on by default.** Their switches, and usage tracking, moved from Admin -> Reports to Admin -> Settings -> Reports; a report says in one line when its recording is off. Two reviews per conversation by default.
- **Boxes carry a required label again, and an agent is granted boxes by label.** Existing grants keep working; a box with no label must be given one the next time it is saved.
- **Providers send up to 200 tools at once by default**, except Azure and OpenAI's own API, and an agent may carry up to 1024. A local model's prompt cache holds across turns.
- **An agent may ask 25 other agents in a conversation by default**, not 10. An explicit value in Admin Settings or a workspace still wins.
- **Talking while the model thinks no longer stops it** unless the workspace turns that on.
- **Basic auth sends a secret that is already base64-encoded as it is**, rather than encoding it twice.
- **Every choice in the interface opens the application's own list**, themed, with the keyboard and a filter on long lists; an option's label is its name, and what it means is a hint beside it.
- **Test on a model provider checks the form without saving it**, and duplicating a provider no longer copies its models.
- **Removing a provider, a model, a trusted certificate, a saved file or a picture asks first**, naming what goes with it.
- **Use a template offers only templates made from that page's kind.**
- **Models are no longer offered as issue assignees**; Start by AI follows the assignee picker.
- **The import dialog opens wider and can be resized from any edge**, and remembers its size.
- **The manual says what this release added**, and its search no longer freezes after typing stops.


### 🐛 Fixed

- **A task that lacks something stops and asks again.** Since agents may ask for more tools by default, a task's agent asked a chat nobody was in and the task never stopped; a task now asks only through its own permission request.
- **The Design image editor kept its undo, redo and name** after a picture finished drawing; they were lost since 1.1.5.
- **The Objects page paged only the workspace's own objects** while drawing every plugin shape under them; it now pages both as one list.
- **The workflow editor's Save saves an agent edited in the panel beside it.**
- **An imported agent brings its variable catalogs**, made empty where missing.
- **`agent_wait` is no longer offered in a streaming step**, where it could not wait.
- **A variable moved into a catalog that already holds its name is refused by name** rather than failing in the database.
- **A Workflow node's link opens the called workflow's editor**, and the Variables page keeps its catalog in the address.

## 1.1.7

1.1.6 was tagged but never published: its build failed on two tests that held only on the machine that cut it. 1.1.7 is 1.1.6 with them fixed, and everything listed under 1.1.6 below arrives with it.

### 🔧 Changed

- **Progress messages None is held to by the server.** What an agent writes beside its tool calls is kept in the session's log and no longer shown in the chat or handed on to the next node, whatever the model does. Each level's instruction to the model now says plainly how many lines it may write and that each one is sent at once.


### 🐛 Fixed

- **A long manual section read through `orknux_manual_section` could come in a part one character over its limit.**

## 1.1.6

### ✨ Added

- **Harmonize in the image editor.** Redraws the whole picture lightly through a Stable Diffusion WebUI, so the seams a Magic edit leaves blend in. Its strength and the size it redraws at (`ORKNUX_IMAGE_HARMONIZE_STRENGTH`, `ORKNUX_IMAGE_HARMONIZE_SIZE`) are in Admin -> Settings; a larger picture is scaled down to that size and back.
- **A picture waiting or being drawn in Design can be stopped**, an upscale and a Harmonize included. The WebUI is asked to interrupt; a WebUI busy with more than one picture stops whichever it is drawing.
- **Progress messages, None to High.** How much an agent writes while it works is set on the agent, and an agent node can set its own; every existing agent is on Medium, which is what agents were told until now.
- **Output streaming on an agent node.** On by default: what the agent writes between its tool calls goes on to the next nodes as it is written, so a Slack reply goes out while it is still working. Off, the node finishes first and hands everything on together.
- **A workspace's own Tool Rounds**, in Workspace Settings, between an agent's own number and the installation's.
- **A price for cached input** on a chat model's page and in Add Model; costs use it, and fall back to the input price where there is none.
- **Charts on the usage report**: day by day, tokens by kind (input, cached input, output) or cost. Sessions under Tokens by person show when they ran and what each cost.
- **An agent can read the Orknux manual** with `orknux_manual`, `orknux_manual_section` and `orknux_manual_search`, offered over MCP too.
- **An agent may ask to use one of the workspace's connections**, which the person accepts or declines in the chat.
- **A Box Code Reading skill**: answering questions about code from a checkout with ripgrep, ctags and ast-grep, which the box toolchain image now carries.
- **History says what each save changed** and shows a version as JSON against the one before. An agent's history now keeps which agents it may ask.
- **Use a template can leave an agent's model out**, and the agent arrives with none chosen. Its dialog and the import plan can be resized from their corner.
- **The image editor numbers its pictures** in the order they were asked for, and its history of a picture survives a reload.

### 🔧 Changed

- **Asking an agent again in the same conversation continues the conversation it had**, with what it answered before; `fresh: true` starts a new one. A follow-up does not count against Subagents Per Conversation.
- **`agent_wait` no longer holds back messages in a workflow step's conversation.**
- **An asked agent's calls are booked in the usage report to whoever prompted the conversation that asked it**, rather than to nobody.
- **A plugin tool's connection argument offers only connections of its plugin's kind**, and says it may be left out - agents had been inventing a Slack connection id.
- **An agent is listed as used by the agents that may ask it.**
- **A chat model's prices are edited on its own page.** Costs from a dollar up are rounded to cents.
- **Publishing a template closes its dialog** rather than opening a message to close. A template's name opens it.
- **Agent settings**: Tool Rounds and Tools carried at once are boxed numbers on one line; Add a model is a green plus beside the model's link.
- **Session side panels explain themselves behind (?)**, and the Thinking filter is no longer red while off.


### 🐛 Fixed

- **Workspace Settings wrote a late load over what was typed** in its first seconds, and the save then sent the old value.
- **The workflow editor's pickers held only the first hundred** actions, agents or conditions.
- **Design's gallery showed a picture's published version where it had a draft.**
- **The image editor's Drawing… and Stop broke over two lines**, and a large picture being upscaled pushed them out of view.
- **Watchers jumped on auto-refresh.**
- **A returned tool call's status sat halfway along its row** instead of beside its time.
- **Save as a template cropped its description**, and its chosen option showed no dot.
- **A hint opened by itself when a dialog did.**

## 1.1.5

### ✨ Added

- **Schedules: a reminder an agent sets that comes back on its own.** `schedule_set` takes a note and either `every_seconds` or a five-field `cron` (with a `timezone`), and optionally an end time or a number of runs; each run is left in the session's inbox the way a timer rings, and runs missed while the server was down are not replayed. On every agent by default, listed on a workspace's AI -> Schedules page and a session's panel, where a person can stop one; bounded by `ORKNUX_SCHEDULE_MIN_INTERVAL_SECONDS` (five minutes) and `ORKNUX_SCHEDULE_MAX_PER_AGENT` (ten; `0` switches them off), both overridden in Admin -> Settings.
- **An agent can read, make and configure agents.** `orknux_agent` reads one in full and `orknux_models` lists the workspace's models; with write scope, `orknux_create_agent` and `orknux_update_agent` go through the agent page's own save, so its refusals, audit entries and versions are the same. Agents with Orknux access are offered the two writing tools on upgrade; hide them on the agent's page to withhold them.
- **`app_link` and an installation address in Admin -> Settings.** Every link the server sends out - mails, `orknux_*` answers, `app_link`, pictures handed to a model - is absolute and built on Admin -> Settings -> Address, which falls back to `ORKNUX_BASE_URL`.
- **Placeholders in any written node value.** `{{ field }}` is checked on save and refused when nothing in the graph answers it; in the editor typing `{{` suggests fields, placeholders are highlighted, and each draws the green dependency line a reference does.
- **A run's step shows its parameters** - an agent's prompt, an action's arguments - worked out from what it received, above its input. Workspace variables are left as written.
- **A run of an older version says so.** A run that started while the draft had changes the publication it ran did not is marked Older version above its graph, and the graph drawn is the one it ran, not the workflow as edited since.
- **Upscaling through a Stable Diffusion WebUI** (AUTOMATIC1111, Forge, SD.Next) as its own provider type, with the algorithms each model offers.
- **Pictures imported, dropped or pasted into the image editor, and exported** as PNG, JPEG or `.orkx`, an archive of the picture with its prompt, name and parameters. New, beside Discard, opens a blank canvas.
- **Models exported and imported between workspaces**, providers included and API keys left out; enter the keys again after importing.
- **A connection may be granted to every new agent**, chosen on the connection.
- **A Building workflows skill** that tells an agent how to wire a graph so it runs and opens as a readable drawing.
- **Each tool call in a chat shows the time it was made**, to the second.
- **Every quick-edit panel in the workflow editor links to the component's own page**, in a new tab.
- **Cached input on the model page and in Tokens by person**, read from Azure's and OpenAI's Responses usage.

### 🔧 Changed

- **A run begins only at a trigger.** In a workflow with a trigger, a node the trigger does not lead to is skipped, where it used to run beside it. A workflow drawn without the line from its trigger does nothing until the line is drawn, and its run log opens by naming the trigger and saying to draw it. A workflow with no trigger at all runs as before.
- **A reminder an agent sets no longer holds its workflow step**, and neither does waiting on an agent it asked: the step answers at once, so the Slack reply goes out, and the reminder or the asked agent's answer wakes the agent later in the same session, its reply following the first.
- **Message times are shown in every chat by default.** Upgrading turns them on in every workspace; Workspace Settings turns them off again.
- **A chat is named once at its start and again every N exchanges**, N an Admin setting, rather than after every answer.
- **An agent's model has to be one that chats.** Saving an agent with a newly chosen embedding, transcription or speech model is refused; an agent already holding one is left as it is.
- **Node text fields are dragged taller** instead of opened in a larger box, and a run step's input and output are too. Lines a run travels in the workflow editor are animated; dependency lines stay still.
- **The workflow list is ordered by a press of its column headings** - Workflow, Description, Last Run - and the sort selector is gone. Triggers can be ordered by Last fired, and a trigger's execution history is open by default and paged.
- **A trigger's line in a run's log reads "<trigger> fired with: ..."**, the payload it started the run with, for every kind of trigger.


### 🐛 Fixed

- **A condition that could not be answered went both ways**, the "no" side handed what the "yes" side produced. It now ends the run there and says why.
- **Two custom actions in a workflow mixed their parameters** when switching between them in the editor.
- **The Azure prompt cache read as 0%.** Cached tokens are counted from now on; earlier usage stays at zero.
- **Tokens by person listed a Slack member twice, left names unresolved, and called live sessions "Removed session".**
- **A trigger's firing was marked Failed when its workflow did start**, because other workflows it reaches were switched off or never published.
- **A skipped step said "the condition before it went the other way" in workflows with no condition.** It now says what happened before it.
- **Every trigger step logged "TRIGGER nodes have no runtime yet".**
- **An error inside a streamed answer was shown as "200: ...".** It reads "The provider stopped part way: ...".
- **A failed picture change hid the picture.** It stays, with the model's reason and the picture's size.
- **The executions table jumped on each refresh**, and a run's log now follows what it writes.
- **A schedule's note was cut off at 180px.**
- A wait an agent step parked on was written twice in the run's log.

## 1.1.4

### ✨ Added

- **Design, a new section with an Images page.** Every picture a model drew in the workspace, as a gallery that keeps loading as it is scrolled. A picture opened shows its name, its prompt and what it was drawn with - model, size, quality, style and who drew it - with Remove and Edit beside it, and the gallery scrolls on its own down its left.
- **An image editor.** The canvas, and beside it the prompt, the image model and that model's own parameters. Generate queues the picture and is drawn behind it, so several can be asked for and the editor left: queued and drawing pictures show in the gallery, marked, and open in the editor from there. Zoom in and out with Ctrl+= and Ctrl+-, undo and redo, and name a picture before or after it is drawn.
- **Magic edit: select part of a picture and say what to change.** Rectangle, lasso and select all - M, L and Ctrl+A, each changeable in Preferences. The change is asked of the image model through the standard `/v1/images/edits`, and every pixel outside the selection comes back exactly as it was.
- **Changes are a draft until saved.** Save writes them over the picture, whatever drew it; Save as copy keeps them as a new picture and leaves the original as it was; Discard throws them away. A draft is kept through leaving the editor and restarts, and its picture is marked Draft. Ctrl+S saves.
- **Open in Design** on a picture on the Artifacts page.
- **A stable-diffusion.cpp provider type**, whose picture edits send the mask that server reads, and an **Edit mask** setting on a provider to say which way its server reads one.
- **Longest image prompt** and **Images drawn at once** in Admin › Settings, with `ORKNUX_IMAGE_MAX_PROMPT` (2000) and `ORKNUX_IMAGE_DRAWS_AT_ONCE` (1) where a fresh installation starts.

### 🔧 Changed

- **The top bar is in the alphabet's order**, with Design in it: AI, Chat, Design, Flow, Workspace.
- **OpenAI-compatible, Ollama and llama.cpp providers work without an API key.** A server on your own machine usually checks none; one that does answers 401, and the provider's card says so. Anthropic and Azure still need one.
- **An OpenAI provider whose server is stable-diffusion.cpp's is saved as that type**, recognised by its `/sdcpp/v1/capabilities`. An existing one changes the next time it is saved; until then its edits are sent the standard mask, which that server reads as "change nothing".
- **How long a picture's description may be is one setting** for chat, tasks, workflows and Design, where each had its own fixed limit. It starts at the same 2000 characters.
- **A chat's header has one link to its session**, not two.

## 1.1.3

### ✨ Added

- **Orknux on the desktop, for Windows and Linux.** The orknux-one server in a window of its own, with its own Java and a SQLite database in your profile: a `.exe`/`.msi` installer and a `.deb`/AppImage, built and attached to each release after the images are published. It keeps running in the tray when the window is closed, updates itself through the same signed releases as the server, and names its one account after the person at the machine.
- **Network access for the desktop app, in Admin › Settings.** Switch between this computer only, with nobody signing in, and anyone on the network, with everybody signing in: going to the network sets the password you sign in with, and the app starts again to apply it. Only the desktop app's server shows the card.
- **A fresh installation starts with a workspace.** The first start on an empty database - the desktop app, a new orknux-one, a new server - makes one called Default, set up as the admin page sets one up, so chat works straight away. An installation that already has workspaces is not given one, and removing every workspace later does not bring it back.
- **An agent can ask for the tools it lacks.** Instead of saying it cannot do something, an agent lists the tools it could be given - built-ins switched off for it, the workspace's and plugins' tools, MCP servers, Orknux access - and asks for the ones it needs. The question in the chat names each tool, its kind and what it does, with Accept and Refuse; accepted, the tools are the agent's for good, recorded as a change to the agent. An agent may also ask for them to be loaded at once, so it can call them on its next step.
- **Unread answers beside each chat.** The chat sidebar shows, beside a chat's name, how many answers arrived since it was last open - a silver pill and a bold name, so news stands out in a long list - and opening the chat clears it. An answer that finishes in a chat you left counts at once, and one that lands in the open chat while the window is in the background waits for you to come back. Existing chats start as read.
- **Attached files reach the agent.** A PDF, a log or any other file attached to a chat message is kept where the agent's tools can read it, and the agent is told how - before, only pictures reached it, and it could only guess at the rest.
- **Drop files on a chat to attach them**, any kind and several at once, as the attach button does.
- **A chat being named says so**: "Naming this chat…" stands in the title and a spinner turns beside it in the list until the name comes.
- **The chat list can be dragged wider** by its edge; the width is remembered, and a double-click puts it back.
- **Chat opens a new chat by itself** when the workspace has none yet.
- **Chat answers render LaTeX maths.** `$x$`, `$$x$$`, `\(x\)` and `\[x\]` are set by KaTeX wherever the product draws markdown - chat, task outcomes, issues - while a price like "$5 and $10" and anything inside code stay as written.
- **A model's page says what uses it.** Used by on a model lists the agents that think with it, the workspace settings that name it, the actions that speak with it and the workflows whose image or decision nodes use it; a provider's page lists its models. Removing a model still in use is refused with that list, and so is removing a provider while any of its models is in use.
- **Test a connection before adding it.** The Add Connection dialog has Test Connection, which checks what is typed and stores nothing.
- **A plugin's connection kind can bring a setup guide, a check and a default address.** The guide is shown beside the Add Connection form; Test asks the plugin whether the address really is its service, not only whether something answers; and a kind with a default address may be added with the URL left empty. The Anki plugin's AnkiConnect uses all three.
- **Picking a model a llama.cpp server offers fills its context window**, the one the server runs it with, and puts 0 in both prices.
- **"+ New function" opens a panel** with a name and a description, beside the node panel in the workflow editor and as a dialog on the action, condition and trigger pages; the function is made at once and chosen.
- **Save and Discard along the foot of every page that saves**, always in the same place, off until something has changed.
- **A menu down the side of an agent's settings**, as the settings pages have.
- **An "Add a model" link under an agent's Model**, opening the Models page with the Add Model dialog.
- **Used by is paged** where it runs long.
- **The Updates page says why a chosen release was not started** - one built for a newer Java than the desktop app carries - where it used to say so only in the log.
- **The top bar shows your display name** where the installation has one, rather than your username.

### 🔧 Changed

- **Every agent may ask for more tools, existing ones included.** Asking grants nothing until a person accepts. To stop an agent asking at all, untick **May ask for more tools** on its page.
- **New agents start with Orknux access on** - asking Orknux about Orknux. Existing agents keep what they had.
- **A box has a name only.** The label is gone; an agent's box grant names the box, and existing grants were moved from the label to the boxes that had it on upgrade. Renaming a box moves the agents granted it.
- **An agent's Boxes grant is a list of ticks**, as Connections is.
- **Test Connection sits beside the status line under the form** on a provider, connection, MCP server and box page, rather than in the page's header.
- **Voice mode is always on the chat bar.** Where the workspace has no speech or transcription model it is drawn off instead of hidden, and hovering it says which model is missing and links to where it is chosen. A workspace that wants it gone ticks **Hide the voice mode button** in its settings' Voice card.
- **The release launcher skips a release built for a newer Java** than the runtime it has, and keeps running the one it has, rather than restarting into a release that cannot start.


### 🐛 Fixed

- **Function pickers showed only the first hundred functions.** A workspace with more could not find or choose the rest, even by searching.
- **Testing a new provider emptied the API key** and left Create switched off.
- **A function name refused as taken stayed refused** after it was changed, and a node's panel stopped saving.
- **"Writing the answer…" stayed under an answer** that was already showing.
- **Admin pages pushed their footer off the screen**, and a long admin menu now scrolls in its own column.
- **A settings page opened at `#section` lands there**, and long menu entries wrap instead of being cut off.
- **Tool calls in a row sat a whole message apart**; they are one stack now.
- **Table headings and cells mix fonts no more**: every heading in a table is drawn alike, the sorted one included, and a cell no longer falls back to a larger size; every pager is the same pager.
- **Ctrl+Q closes the quick actions** it opened.
- **The notification bell said "Nothing yet." when its list could not be loaded**; it says it could not load, and drops a count it could not refresh.
- **The connection type filter shows** even when a workspace has one type.
- **In the desktop app, a dropped file replaced the window**, and a link meant for a new tab threw away unsaved work; such links open a new window.

## 1.1.2

### ✨ Added

- **Admin > Reports: tokens by the person who prompted them.** A usage tracking switch, off until an administrator turns it on and recording nothing at all while off; what was recorded stays readable after. The report filters by period, workspace and source, lists people biggest first, and opens each to their sessions with their share of every one - two people in one session are two people. Slack members and Orknux users for now; Jira is left for later.
- **Workspace members.** A Members section on a workspace's settings lists everybody whose roles open it and makes any of them a workspace admin, or an ordinary member again. Somebody let in by a directory group alone is listed once they have signed in.
- **An object inside a property.** The object editor's type list offers `object`: fields of its own, drawn as rows inside the row, as deep as the installation allows. An object can also be made from a pasted JSON Schema, from the Objects page and from the workflow editor's Create Object panel: the schema is read as it is typed - Valid or Invalid, the details on hover - and a key a reference could not follow (`issue-related-events`, `2fa`) is written with underscores, the key it came from kept in the description. A field an Object node names for itself may be an object defined in place too.
- **Rectangle select on the workflow canvas.** A switch at the left of the editor's toolbar, or `S` on the canvas: on, a drag over empty canvas selects every node the rectangle touches instead of panning; the keystroke is rebound in Preferences. Shift-drag selects as before, and Escape lets a selection go.
- **The Add menu opens at the pointer and takes the arrow keys.** `A` over the canvas draws the menu where the mouse is and puts the node there; Down steps onto the first entry, the arrows wrap, and Enter adds the entry under focus.
- **An Object node's fields are drawn as a tree**, an object's own fields folded under it until unfolded, and a later node can point at one inside by its dotted name.
- **Type filters** on the providers, models and connections lists, and the providers table says each row's type; the triggers list is narrowed by where a trigger listens.
- **Reports can be searched by person, sorted by any column and exported as CSV.**
- **A menu down the side of both settings pages**, read off their headings, with a search that narrows the page to the settings whose words match; the settings scroll under the top bar, the sidebar and that menu, which stay put.
- **A row of the Users list opens the user**, and saving a user keeps the page open, with a Saved note beside the button.
- **Object Depth** in Admin > Settings: how deep an object may nest and how deep a value is checked against one. `ORKNUX_OBJECT_MAX_DEPTH` is where a fresh installation starts, 30.

### 🔧 Changed

- **Talking over the answer waits a second by default**, not half of one: half a second still let a word said to somebody else in the room stop the answer. A workspace that set its own value keeps it.
- **A workspace's settings are its admins' to change.** Every setting on a workspace's settings page used to be changeable by anybody who could see the workspace; each now needs somebody who administers it - a role marked as administering in Admin, or a member made a workspace admin on the page itself. The Settings entry is offered in the menu only to them. On upgrade, somebody who changed a workspace's settings without administering it will find the page refused until an administrator makes them a workspace admin.


### 🐛 Fixed

- **A list that refreshes itself no longer jumps.** The audit logs and the triggers list drew a spinner above the rows on every reload, so with auto-refresh on the table moved once a second.
- **A sortable heading starts where its column's cells start.** The Roles table drew NAME centred over left-aligned names.
- **The line under a table starts where its first heading starts.** The pager sat ten pixels to the left of every list it was drawn under.
- **An object node's Shape panel draws an object defined in place** as the object's page does. It asked for a type on every nested field and showed none of their fields; the panel's rows are also laid out evenly, the name and description boxed and the remove in the card's corner.
- **Back from a user's page leaves in one press.** Opening a row pushed the page twice.

## 1.1.1

### ✨ Added

- **An access token can be read-only.** Chosen when it is made, beside its name: a read-only token answers queries and is refused every mutation, is offered only the MCP tools that read, and is refused any other request that is not a read. Existing tokens stay read and write.

### 🔧 Changed

- **Access tokens are a table** - name, access, created, last used, and Revoke under Actions - and a new token's secret can be dismissed once it is copied.


### 🐛 Fixed

- **The first session on a freshly started local box keeps its workspace.** The box's clean-up of what a previous run left could take a session opened as the box came up for a leftover and delete it, and its first command answered that the workspace was gone.
- **Stopping a run mid-step on SQLite records the step as stopped.** The interrupt that ends the call could arrive after the step had already ended and break the write recording it, so the step failed instead of stopping.

## 1.1.0

### ✨ Added

- **A node's Action and Condition pickers offer what the plugins bring**: every loaded plugin's actions and functions beside the workspace's own, each marked with its plugin - and in a condition, the functions that answer yes or no. Picking one makes the node's own definition around it, which used to take Custom, a subtype and the plugin's entry.
- **Shift+click selects several nodes** in the workflow editor. They move together, the panel says how many are selected, and Delete removes them all - Delete now works for one node too, not only Backspace.
- **Quick filters in a node's Action and Condition pickers**: All, Workspace and each plugin, several at once.
- The **field picker marks the row that hands on a whole object**, with its fields indented under it, so it is not missed among them.

### 🔧 Changed

- **Creating a workflow opens its editor**, as duplicating one already did.

## 1.0.9

### ✨ Added

- **A node parameter can reference a workspace variable.** The Reference picker has a Workspace variables group, read when the step runs. Secrets are not offered and never resolve there: a parameter is handed on as text, into a message or a prompt, and a secret referenced into one would be published.
- **An agent can build a workflow** through the orknux tools, over MCP or granted in its settings: read one (`orknux_workflow`), list what its nodes can point at (`orknux_workflow_parts`), read what every field means (`orknux_workflow_reference`), create the workflow and the triggers, actions and conditions it needs, save its graph and publish it. Everything goes through the checks the editor uses and is audited under the agent's name. Saving over a draft somebody has not published is refused unless the agent says so.
- The **workflow editor has a Refresh button**: it reads the graph and the lists its nodes pick from again, so something made in another tab appears, and asks first when there are unsaved changes.


### 🐛 Fixed

- **A plugin parameter's pickers wait for Save** like its text boxes: choosing a connection, an option or a variable stored at once, while typing waited.
- **A session's cost meter is shown even before anything was counted**, at nought with the reason on hover. It hid itself, which read as switched off on every session from before 1.0.7.
- **A condition switched to Function can be saved.** One that had been a Value, Slack or Jira condition kept the old type's check and was refused with INTERNAL_ERROR.
- The **function editor's return type follows the code**: `: Promise<number>` written in the declaration moves the Return Type field, and choosing one there rewrites an annotation already in the code.
- **An action that sends a message offers only Slack connections**, and saving one on another kind is refused. A Jira or HTTP connection could be chosen before, and every run skipped the step with "cannot send messages yet". An action already saved that way keeps skipping until it is pointed at a Slack connection.
- **Duplicating an agent no longer fails** when it is still granted tools that are gone, such as those of a plugin switched off since. The copy arrives without them, and the audit log says which.

## 1.0.8

### ✨ Added

- **The sessions list shows each session's tokens and cost**, and sorts by either. The columns follow the workspace's switch for showing a session's cost.

### 🔧 Changed

- **Memory catalogs and plugin skills are granted to agents by default.** A new agent holds every memory catalog its workspace has and every plugin's skill catalog; a memory catalog created later, or a plugin that brings skills for the first time, is granted to the agents already there. Each can be unticked on the agent, and re-uploading a plugin does not hand back a catalog somebody took away.
- **A session page's side column has no scrollbar of its own**: it grows with its panels and the page scrolls to them, while a long list still scrolls inside its panel.
- **Save is at the top** of Preferences, beside the title with the count of unsaved changes, and at the top of a connection's General card.

## 1.0.7

### ✨ Added

- A **session page shows what the session has cost**: the tokens every model call made into it was charged - in, out and cached - and the money where the models have prices. A workspace setting, on by default. It counts from this release on; earlier calls were not recorded.

### 🔧 Changed

- **Preferences has a Save button.** A change there is held until you press Save, and the page counts what is waiting; before, each one took effect the moment it was made. The email address no longer has a Save of its own.


### 🐛 Fixed

- The **Integrations tables line up** again: an MCP server's name was centred and drawn in the wrong weight, and the Auth heading sat over the Status column, which had no heading. A connection's description now has a column of its own.

## 1.0.6

### ✨ Added

- A **connection has a description** - what it is for, such as "production Jira, the support project". It shows under the name in the Connections list and in full on hover, the list's search finds it, and an agent is told it beside the connection's name and can search by it, so two connections to the same system are told apart. An inherited connection takes its admin default's.


### 🐛 Fixed

- A plugin parameter could not be emptied by saving - deleting a value or a revealed secret from its box left Save disabled, and only Clear removed it. Saving an emptied box now clears it.

## 1.0.5

### ✨ Added

- An answer **read aloud shows how much of it has been heard**, as a bar and a percentage beside the speaker and under voice mode's caption.
- A plugin's **secret parameter can be shown** on the workspace's Plugins page once it is stored, with the eye beside it; the workspace's audit log records that it was read.
- A **chat timer chimes** when it reaches nought in the open chat. A workspace setting, on by default; an agent can make one timer sound or stay silent when you tell it to.


### 🐛 Fixed

- **A SQLite installation - the all-in-one `orknux-one` image - that upgraded to 1.0.4 did not start**: 1.0.4 changed a schema file such an installation had already applied, and the migration tool refuses that. Upgrading to 1.0.5 starts it again, with nothing to do by hand; one made fresh on 1.0.4 is put right on its first start, keeping its settings.
- A workspace's own connection can have its **URL changed** on its page - and a mail connection its server, which could not be changed at all. Before, only the URL override could move one.
- Saving a plugin's secret parameter left the page saying "1 unsaved" with Save still pressable, and the typed secret in the box; it now clears once stored.
- After sending a message, a chat sometimes stopped short of the end of the answer; it now follows the answer to the bottom, and leaves you where you are if you scroll up while it arrives.

## 1.0.4

### ✨ Added

- **Mute yourself in voice mode**, with a button on the panel or a shortcut - Alt+M unless you choose another in Preferences. Muted, nothing you say is heard, transcribed or sent, and the answer being read aloud goes on.
- In voice mode, a message **waiting** for the next turn can be cancelled before it goes.
- In voice mode, **talking while the model is still thinking stops it**, as talking over the answer does, and what you said is the next turn. On by default; the workspace's Voice card can turn it off, and then what you say waits for the turn after.

### 🔧 Changed

- **An agent node hands on everything its agent wrote**, not only its last message: what it said beside its tool calls, round by round, then its answer, separated by a blank line - across every pass of a step that slept and was woken, and in what a watcher's follow-up hands on. Its thinking, tool calls and notes are still left out. A workflow that posts an agent's output to Slack will now post its progress remarks too; an agent that should send only its conclusion has to be told to write nothing beside its calls.


### 🐛 Fixed

- A session page's side column no longer makes the page scroll when its panels are taller than the window; it scrolls inside itself, so an open scratchpad fits the page again.

## 1.0.3

### ✨ Added

- A session's page lists the **watchers** and **timers** its agent set, below Notes. Running watchers come first, each with what it is for and where it stands, and a row opens the Watchers page. Timers are one row per reminder, saying when it is next due and how often it rang - so a reminder the agent re-arms on every ring stays one row.
- `timer_list` and `timer_cancel`: an agent can see the reminders it set and call one off before it comes up, so told to stop something it keeps re-arming, it can. `timer_set` now answers the reminder's id. Both are on for every agent, like `timer_set`.

### 🔧 Changed

- A session's **Sessions** panel is always shown, listing the session alone where it asked no other agent, like the other panels beside the transcript.

## 1.0.2

### ✨ Added

- **Free sessions on a box.** Admin → Boxes shows each box's free sessions of the most it takes, and splits active sessions into working and idle. Agents see the same in `orkbox_list`, so they can pick a box with room.
- **Widgets** in a chat: timers and stopwatches an agent puts above the message box with its new `widget_*` tools, ticking as you watch and appearing mid-turn without a reload. You can pause, resume, reset, lap and remove them yourself; a timer the agent asks to be woken by tells it when it ends. **Widgets Per Chat** (8) and **Longest Chat Timer** (a day) are Admin settings.
- **Time Zone** in Preferences: every date and time the interface shows is drawn in the zone you choose, kept with your account. Left unset, your browser's own zone is used as before.
- A chat that ends on your own message with no answer under it - the turn died, was stopped, or the page lost it - offers **Answer this** under the message, instead of making you type it again.

### 🔧 Changed

- **A watcher's own looks back off exponentially.** The agent no longer has to choose an agent check: the first look comes after 5 min, each wait after that doubles, and none is longer than a day. Admin Settings sets the three numbers and shows when the agent would look on watchers from 10 min to a week. An agent check the agent gives must now be shorter than the watcher's timeout, and running watchers set without one get looks at their next check.
- Retry notes in a conversation and step retries in a run log say when the next attempt is, in the working timezone, and the Watchers page shows times on hover in your own time zone rather than UTC.
- **A box's session limit counts only sessions at work** - being made or running a command. An idle session no longer takes a place; it takes one when it starts a command, and is refused while none is free. This applies to the local box and to a standalone orkbox once it is upgraded.
- **Subagents share box sessions with the agent that asked them**, both ways, the way they share scratchpads: either can run commands in a session the other opened - on the grant of whoever opened it, so a subagent needs no grant of its own for that box - and `orkbox_sessions` lists them with who opened each. A conversation outside the family still cannot reach them.
- A watcher that times out tells its agent the wait is not settled - set another watcher with a longer timeout or a better condition, or tell whoever it was working for - instead of letting it finish quietly.
- Admin → Boxes reloads itself on the shared refresh interval, so health and sessions stay current.
- A session's Boxes panel lists the box sessions it shares with the agent that asked it or the subagents it asked, marked **shared**.
- A chat whose model gives no usable title is named from its first words, and says for a moment that the model could not name it.
- "Reading the prompt…" shows only once a llama.cpp server has been reading for five seconds, so the short reads a warm prompt cache makes no longer flash a card; **Reading Progress Shown After** in Admin Settings changes it, and 0 shows every read as before.


### 🐛 Fixed

- **Continue in chat** opened an empty chat when the session's newest line was longer than the memory allowance.
- An answer's "Thought for" counted more than its own turn, and a turn still running showed one.
- Times shown on hover - session lines, box events and expiry, trigger firings, watchers - were raw UTC timestamps.

## 1.0.1

### ✨ Added

- A **llama.cpp** provider type: spoken to as OpenAI is, and asked how far it has read a prompt - the chat and the session page say "Reading the prompt…" with how far it has got, and the tokens read and cached under it, while a long session is read, which was minutes of nothing on the screen. Move a llama.cpp server registered as OpenAI to the new type to see it.
- A chat's running total says how much of its input the provider reused from its cache, where it reports it - every round sends the whole conversation, so a long chat on a local server read as millions of tokens it mostly never read again.


### 🐛 Fixed

- A round asked again because a person wrote mid-turn was left out of the turn's token count.
- Pinning a chat took two or three seconds to show: the chat list loaded every chat's agent and model one by one. It moves at once now, and the list itself loads in a fraction of the time.
- A box call whose answer could not be read because part of the server's code would not load - a server updated under itself - now says the call may have taken effect and to check before retrying, rather than that it failed.

## 1.0.0

### ✨ Added

- **Boxes - sandboxes where agents work.** An agent can open a session on a box, clone a repository into it, run commands, edit files, build and test, and hand back what it made - on a box built into the server or on remote orkbox instances. Everything below about boxes is part of it.
- **Boxes**, the replacement for shells: an Admin → Boxes page lists the orkbox sandboxes agents can run commands in, with remote ones added by address and token, their health, active sessions and what each offers.
- A local box built into the server, on by default, configured in Admin Settings - where its sessions live, the local or docker runtime, how many sessions it holds and how long they last; it runs commands as the server's own user.
- An agent's **Box labels**: it may use a box whose label it was given, and none by default - the local box included.
- Box tools for agents - opening a session on a box, running commands, reading and editing files, searching, reading the session log and moving archives in and out - with how long a command is waited for, how long it may run and how much output an agent is handed set in Admin Settings.
- A box edit can replace lines by number or a regular expression's matches, and `orkbox_undo` / `orkbox_redo` take back and put again an agent's edits and writes in a session - refusing a file something else changed since - with how many steps are kept per session set by **Box edit undo steps** in Admin Settings (10 by default, 0 to switch it off; held in memory, so a restart forgets them).
- A conversation's **Box** panel: the box sessions its agents opened, whether each is still running, and each one's event log.
- An agent can ask to expose a port of a running box session with `orkbox_expose`, and nothing opens until a person allows it: the chat and the session transcript ask with **Allow** and **Reject**, and a **Ports** panel below Boxes lists every port asked for - its box label, whether something answers on it, and Allow or Enable, Disable and Delete at any time. The agent is told the outcome, with the URL, as a message that also wakes it. Admin Settings sets how many ports a session may expose (5) and how often and how long whether one answers is looked at; a box forwards a port through `docker exec`, so it works on Docker Desktop too, and listens on `ORKBOX_PUBLISH_HOST` (every interface by default).
- An agent's **Secret Catalogs** and **Variable Catalogs** grants: `variable_list` and `variable_get` read the plain values of the second, and `orkbox_exec` / `orkbox_open` take secrets and values by name and set them as environment variables for the command - a secret is never shown to the model, and anything a box prints that holds one reads `***` in the tool's answer, the session log, the chat and the Box panel.
- `orkbox_import` takes a .zip as well as a .tar or .tar.gz, and a secret handed to a box is set upper-cased too (`github_token` is also `$GITHUB_TOKEN`), with the answer naming what was set.
- An agent puts a draft into a box straight from a scratchpad (`orkbox_write` with `from_scratchpad`), and a saved artifact into a box with `orkbox_fetch_artifact`, unpacked if it is an archive: a box cannot reach this server, so it could not download one itself.
- You can write in a chat while its agent is working: the message goes to the running turn, the agent reads it at its next step, and it shows in the conversation where it was read.
- While a model writes a long tool call or its answer, the chat and the session page say what it is writing and how much has arrived, so a model putting a file into one call no longer looks stalled.
- A model provider can hand an agent **all tools up front** - every tool it holds from the first round, nothing to find or load - so the tool list never changes mid-turn and a local server such as llama.cpp keeps its prompt cache; on by default for Ollama and OpenAI-type providers, and a provider's **Most tools per request** caps how many one request carries (the type's own limit by default, 128 for OpenAI), past which the rest are still found as needed.
- A reminder or watcher set by an agent another agent asked now wakes that agent when it goes off, after its answer, and what it then says reaches the agent that asked - which a chat or a task is woken for; a workflow step that has already finished reads it on its next turn in that conversation.
- A conversation's **To-do** and **Notes** panels, below its boxes: the plan its agent keeps with the todo tools, done items ticked off, and what it wrote down with `note_to_self`, both updating as it works.
- How big one value an agent keeps in its session may be, and how many it may keep, are Admin settings: **Session Value Size** (8 MB by default, up to 256 MB, so an exported project can be handed to an upload tool) and **Session Store Keys** (200 by default).
- A chat links to the session it is answered in, from its header, from the moment its first turn starts; the session records which agent setup each turn ran under, as a workflow step's and a task's always did.
- A picture pasted into the chat composer is attached as an uploaded one is, and a message may be sent with only an attachment.
- What an agent writes beside its tool calls - how it reports progress - appears in the chat as it is written, and every agent is told to say what it is about to do and post a line every few calls.
- A long block in a session or a tool call folds from an icon at its top right, which says its size in characters and tokens; the session page's side panels scroll instead of growing past the page.

### 🔧 Changed
- A chat's files are shown under the message they came with - yours, or a picture the agent drew - instead of in a strip above the composer.
- A question waiting for your answer (an agent asking to expose a port) sits at the bottom of the chat; once answered it moves to where it was asked, between the calls around it.
- A message written while the agent works says Queued until the agent reads it, then Read.
- A chat in a workspace with no companion model is named by its own model rather than staying "New chat".
- A model's thinking is drawn in red, apart from its answer, and a thought longer than a minute says how long in minutes.
- Chat rows in the sidebar drop their icon; a chat nothing was said in sorts by when it was made.
- A box session an agent opens now stays up through two hours with no command, not the box's own fifteen minutes - an agent waiting for you to try what it served no longer comes back to a stopped session. Box Session Idle Timeout in Admin Settings changes it; an agent can still ask for its own.
- How often the "Writing…" line is updated and how long it is believed without a new report are Admin settings, Writing Progress Interval (1 s) and Writing Progress Forgotten After (30 s).
- Agents on Ollama and OpenAI-type providers - which includes llama.cpp and other OpenAI-compatible servers - are now handed every tool from their first round, past their own **Tools carried at once** limit and up to the provider's per-request limit; to keep the old behaviour, switch **All tools up front** off on the provider.
- Shells are removed: agents can no longer open a shell on a machine, and the Admin → Shell pages are gone. Existing shell definitions stay in the database untouched, but nothing uses them any more.
- A conversation's next turn now sends the model exactly what the last turn sent - every tool call, its reasoning and its result - and adds to it, so a provider with a prompt cache (llama.cpp, and hosted ones that bill cached input less) reads only the new message instead of the whole session again. What was sent is kept, encrypted, per session; once it outgrows half the model's context window it is started again from what was said, in one step. Notes, to-dos, a task's turn count and a memory count no longer sit in the system prompt, where they changed it every turn. Nothing to do on upgrade: existing sessions switch over on their next turn.
- An empty answer from the model is asked again up to 5 times by default rather than twice, and both that and how often an unusable reply goes back to the model are Admin settings, **Empty Answer Retries** and **Unusable Reply Retries**. Each retry now says which attempt it is and how the provider stopped.
- A call to a model may take up to 60 minutes by default, where it was cut at a fixed 10 minutes - a slow local model thinking at length was stopped mid-thought and reported as unreachable. It is an Admin setting, **Model Answer Time Limit**.
- A compacted turn's summary may run to 5,000 tokens by default rather than 500, so less of what the turn did is lost. An installation or workspace that saved its own number keeps it.
- A model provider no longer gets the model's earlier thinking echoed back in later requests, for every existing provider too: a new **Send thinking back** switch on the provider's page, off by default, turns it back on; after upgrading, turn it on for any provider that relied on it, such as a reasoning model that loses its plan without it, or Azure's Responses API. The thinking is still captured and shown as before.


### 🐛 Fixed

- On Postgres, every chat nothing had been said in sorted above the one being talked in, and reopening Chat opened one of those.
- A box label granted to an agent while its turn was running reached the watcher but not the box tools, which refused the box the watcher had just found.
- The lines an agent wrote between tool calls showed no time after a reload.
- A finished command's long output was read to the limit at once and could not be paged by scrolling.
- An agent repeating a cycle of different calls, rather than the same call twice in a row, was no longer stopped by the repetition guard.
- A tool whose code could not be loaded ended the agent's turn; it now answers as a failed call.
- A new secret could not be typed into until its value was revealed; an open to-do's checkbox was barely visible; the chat's Upload files menu wrapped over the input.
- Editing a box file with Windows line endings failed to match text the agent had just read.
- A message written while the agent works is drawn where the agent read it, after the calls it made before reading it - and on a chat reopened mid-turn it is no longer drawn above the whole turn.
- The memory tools name the agent's catalogs. An agent holding more than one was told the catalog was optional, left it out, and was refused - frontier models included.
- On SQLite, naming a chat no longer holds the database's one writer while the model answers - a slow model used to stall every other write, and on a dropped connection left later writes failing to commit.
- A chat's thinking is now in its session's transcript, as a task's and a workflow step's always was.
- When a turn outgrows the model's window and is summarised, the session's note of it carries the summary the model was given.
- Two Orknux servers on one machine no longer delete each other's local box sessions when one starts: each cleans up only the workspaces it made, and a session whose workspace was removed says so instead of calling every path outside it.
- A conversation that filled a llama.cpp model's context window failed with "no message" after empty retries, because llama.cpp stops for length rather than refusing; it is now summarised to fit and carries on.
- Deleting a directory in a local box while a process still held files in it - a running jar in `target/` on Windows - reported success and left it there; it now says what was left and why.
- A chat's agent now has the same session tools as a workflow step or a task - notes to self, the to-do list and the clock - where it had only scratchpads, timers and watchers.
- A chat whose answer took longer than five and a half minutes stopped updating and showed the answer only after a reload, because the server closed its stream at the async request timeout; a chat's stream now lasts as long as its turn, and a page whose stream ends early picks the turn up again.

## 0.9.9.32

### ✨ Added

- How many notes to self one conversation keeps is an Admin setting, **Notes Per Conversation**, a hundred by default where it was a fixed twenty.

### 🔧 Changed

- A chat's files are drawn under the message they came with - the person's, or the answer of the turn that filed them - rather than in one strip above the composer, and appear there without a reload. A question still waiting for an answer is the last thing in the chat; once answered it sits between the calls it was asked between.
- An agent setting a watcher must say how often it looks at the result itself (`agent_check_interval_seconds`), and can no longer switch that off with 0; a condition guessed wrong no longer runs silently to its timeout. Watchers already running are left as they are.

## 0.9.9.30

### 🔧 Changed

- How often a watcher's agent looks at the result itself has a column of its own on the Watchers page, a dash where it never does.

## 0.9.9.29

### ✨ Added

- How long a note an agent writes to itself may be is an Admin setting, **Note Length**, a thousand characters by default where it was a fixed five hundred; the tool tells the agent the limit before it writes.

### 🔧 Changed

- A fresh installation gives an agent 100 tool rounds rather than 8, and Tool Rounds - in Admin and on an agent - goes up to 10000 rather than 100. An installation that saved its own number in Admin keeps it; one relying on the default gets 100 unless `ORKNUX_CHAT_MAX_ROUNDS` says otherwise.
- A watcher's description has a column of its own on the Watchers page.


### 🐛 Fixed

- A watcher set by an agent in a workflow run wakes that run's agent and reaches the run's next node - the Slack thread - even after somebody opened the conversation with **Continue in chat**; the chat took those over, so the agent's news answered into it and the thread never heard. Only a chat with no run behind it is woken as a chat.

## 0.9.9.26

### 🔧 Changed

- An agent woken by its watcher is told, last, that its answer goes to the person: news in plain words, its own bookkeeping kept in a note, and `finish_answer` when nothing has changed - so a thread no longer gets "still in_progress, watcher #66 active" on every look.

## 0.9.9.25

### 🔧 Changed

- An agent woken by its watcher after its workflow step has finished now has its answer delivered the way the step's answer was: the run carries on past the agent with the new answer and the nodes after it run again, so a Slack reply reaches the thread. The agent can end with `finish_answer` and no answer to send nothing.

## 0.9.9.24

### ✨ Added

- A watcher can carry a short description, at most 100 characters, which the Watchers page shows above its tool call so whoever is debugging can tell watchers apart.


### 🐛 Fixed

- An agent woken by its watcher after a rate limit or an outage is now asked again under the retry policy of the workflow node that set the watcher, instead of the turn being dropped.
- Switching workspace while on the variables page no longer fails with "No catalog with id"; it opens the other workspace's catalogs.

## 0.9.9.23

### 🔧 Changed

- An agent now checks its skills before starting a piece of work: its briefing tells it to call skill_list once per conversation and load the ones that fit, where it used to say to look only when a request needed one - which agents almost never decided it did.

## 0.9.9.22


### 🐛 Fixed

- An MCP tool parameter that is not text - an array of items, an object of variables - reaches the model as what it is rather than as a string, so the model sends the array and the server stops refusing the call. One a model still sends as the text of an array or object is parsed back before the call.

## 0.9.9.21

### ✨ Added

- A watcher can wake its agent to look at the result itself while the condition has not matched: `agent_check_interval_seconds` on `watcher_set`, and a new `watcher_update` tool to change the condition, arguments, interval or note afterwards. Admin Settings → Watchers sets how often, at most, an agent may be woken this way - five minutes unless `ORKNUX_WATCHER_MIN_AGENT_CHECK_SECONDS` says otherwise. The Watchers page shows it on the row.

### 🔧 Changed

- A workflow agent that sets a watcher no longer holds its step until the watcher ends: the step completes with the agent's answer and the run goes on to the next node. When the watcher fires, times out or is stopped, the agent is woken in the same session for a turn of its own and tells people with its tools.

## 0.9.9.20

### ✨ Added

- An agent can read the documents an MCP server it was granted offers as resources: two more tools appear under the server's name, `list_resources` and `read_resource`, where the server advertises any. A document that is not text comes back as a key, like a drawn picture.
- An MCP server's prompts are skills: granting the server puts them in a `<server>_mcp` catalog, listed and loaded like any other skill, and `skill_load` passes the arguments a prompt takes.
- The MCP endpoint offers the workspace's skills to outside clients, as prompts and as resources - so Claude Code and similar tools can use them as slash commands or attach them as documents.


### 🐛 Fixed

- An MCP server whose tools have a parameter with no description no longer loses all of its tools: listing them failed outright.

## 0.9.9.19

What 0.9.9.18 was to be: that tag was never published, its build having stopped on a test the new memory guard refused. Everything below under 0.9.9.18 is in this release.

## 0.9.9.18

### 🔧 Changed

- A plugin bigger than 1 MB of code gets an engine of its own for each call, thrown away after it, instead of the shared engine that keeps every script it parses: a 4 MB bundle held 340 MB that way from its first call. `ORKNUX_PLUGIN_SHARED_ENGINE_MAX_KB` sets the size.
- The Temporal worker keeps 50 runs in memory between steps instead of Temporal's default of 600, and holds up to 100 workflow threads instead of 600. A cached run keeps its input, every step's output and a thread of its own, and one that parks stays cached for hours - so an idle server filled its heap. A run that is not cached replays from history at its next step, which costs a moment and nothing else. `ORKNUX_TEMPORAL_WORKFLOW_CACHE` and `ORKNUX_TEMPORAL_WORKFLOW_THREADS` set them.


### 🐛 Fixed

- An agent's settings page could take most of a minute to open or save. An agent was read in one query that joined all ten of its lists, so one with a few names in each came back as every combination of them; "where is this used" read and parsed every workflow in the workspace; and a save rewrote every list it had not changed. Each list is now read on its own, the dependants come from three queries whatever the number of workflows, the history lists without its snapshots, and the agents and workspaces lists no longer ask once a row.

## 0.9.9.17


### 🐛 Fixed

- Pages listing plugins read every plugin's code; they read it only where it runs. A workspace's or an agent's settings no longer loads a multi-megabyte plugin bundle to draw a list.
- Thirty-six foreign keys had no index on their referencing side, so deleting an agent, a function, a session or an issue scanned whole tables, and lookups like the chats of an agent or the actions calling a function had nothing to use. They are all indexed now.
- A plugin installed from the marketplace and later dropped from it - PlantUML, which moved into the server - could not be unloaded: its only bin was on a listing that no longer exists. Admin → Plugins → Local now lists it with its bin.

## 0.9.9.16

### ✨ Added

- Admin → Settings → Bulkheads: walls that keep one agent turn from taking the server down - how many turns run at once and how long one more waits, a limit on the heap left after a collection beyond which a turn stops with a sentence saying why, and how much one turn may hold of tool results. Each can be switched off, which restores exactly what happened before.
- `ORKNUX_DB_POOL_SIZE`, `ORKNUX_DB_POOL_WAIT_MS` and `ORKNUX_DB_POOL_LEAK_MS` size the database connection pool, and can log whoever holds a connection too long.
- A GraphQL request slower than `ORKNUX_GRAPHQL_LOG_SLOW_MS` (3 s) is logged by its name, time and size, never its content - so a page that takes the server down says which of its requests did it. `ORKNUX_GRAPHQL_LOG_LARGE_KB` does the same for size, off by default.

### 🔧 Changed

- The bulkheads are on by default: four agent turns at once, a turn stopped above 85% of the heap after a collection, 48 MB of tool results per turn. Raise or switch them off in Admin → Settings → Bulkheads if a busy installation needs more.
- The images exit when the JVM runs out of heap, so the container restarts instead of limping on half-broken. `ORKNUX_EXIT_ON_OOM=false` keeps the old behaviour, for taking a heap dump.


### 🐛 Fixed

- Resolving an agent's skills - on every briefing and every `skill_load` - read every installed plugin whole, source and icons, to look at the skills they declare. An agent with several skills set to Always did that over and over in one turn. It reads only the declarations now, and only when a plugin has changed.
- An agent's settings page could run the server out of memory on an installation with a large plugin - PlantUML's bundle is about 4 MB. Its tool, action and connection pickers read every plugin whole, source and icons, to look at what each declares; they read only the declarations now.

## 0.9.9.15


### 🐛 Fixed

- Duplicating or importing a workspace did nothing on an installation opened over plain `http://`: the page made its progress key with a browser call that exists only on HTTPS or localhost, failed before the request was sent, and left the copy looking stuck with nothing in the server's log. The server now also logs a copy the moment it is asked for.
- Screens and timers that read a whole growing table to answer something small read only what they need: the audit page's user filter, editing or removing an issue comment, the nightly scratchpad sweep, and offering an agent its plugin tools, which loaded every plugin's bundle. A deleted Slack connection and a model nobody calls any more are no longer remembered in memory for good.

## 0.9.9.14

### 🔧 Changed

- `agent_asks` counts an ask as still working only while its transcript has an open line. A finished ask no longer shows as working for a while after it answered.


### 🐛 Fixed

- Every request an agent's HTTP tools, a web search or a function's `orknux.http` made built an HTTP client of its own, each keeping a thread and native buffers until a full collection - a long run of requests held hundreds. They share one client now. The Slack SDK's own record of every call it makes, kept for rate-limit numbers nothing reads, is switched off too.
- Two providers at the same address - two workspaces on api.openai.com, say - shared one client, so the second was called with the first one's key, and a rotated key was not picked up until a restart. Each provider has its own client now, rebuilt when its key changes.
- More memory a long-running server kept for good: every agent's answer to `ask_agent`, a lock per conversation, a seven-day timer each time a task parked, a Slack client each time a Socket Mode connection reopened, and model clients replaced without being closed.

## 0.9.9.13

Tagged and never published: its build stopped on a test that expected a call the release had removed. Everything it held is in 0.9.9.14.

## 0.9.9.12

### ✨ Added

- Watchers: an agent can ask the server to call one of its own tools on an interval and wake it, in the same conversation, when the result matches a JSONPath or a regular expression - with what matched and the whole result in the message. New built-ins `watcher_set`, `watcher_list` (the agent's own) and `watcher_finish`, on for every agent. `watcher_set` takes a required `tool_result_path` naming which part of the result the condition is held against (`$` for all of it, `$.body` for an `http_get` body), and a condition already true when it is set sets nothing and shows the agent what matched. A watcher fires once; its agent is told when it times out, is stopped or loses its tool. Watchers live in the database and survive a restart.
- AI -> Watchers lists a workspace's watchers - session, tool call, condition and the part of the result it watches, interval, timeout, when it last looked (with what the tool returned, on hover) and when it looks next - with Stop, and the ended ones under Finished.
- Admin -> Settings -> Watchers: the longest a watcher may run (a week), the shortest interval (15 seconds) and how many one agent may have running (10; 0 switches watchers off), defaulting from `ORKNUX_WATCHER_MAX_SECONDS`, `ORKNUX_WATCHER_MIN_INTERVAL_SECONDS` and `ORKNUX_WATCHER_MAX_PER_AGENT`.
- Preferences -> Access Tokens: anybody with an account on this installation makes, sees and revokes their own `orkx_` tokens. Directory and single sign-on accounts get no section. Making and revoking a token is written to the admin audit log.
- Several server replicas can share one Postgres: a lease (`ORKNUX_CLUSTER_LEASE_SECONDS`, 30, with an Admin Settings field) decides which one runs the sweeps, the model, connection and MCP checks and the Slack sockets, and another takes over within one lease when it dies. The Doctor says which holds it. Attachments still need one shared volume and the load balancer cookie affinity; `docs/horizontal-scaling.md` lists what is covered.
- Admin -> Settings -> Server updates: how many broken attempts a jar download gets (5) and the wait before it resumes (2 seconds, doubling to 60).
- Admin -> Settings -> Agents: how long to wait out a rate limit that arrives inside a streaming answer and names no time (5 seconds, doubled on the next attempt, 1 to 60).

### 🔧 Changed

- The Watchers skill is Always for every agent, new and existing, except one that hid it: each conversation starts with the agent loading it, one extra tool call.
- Agents are told to wait for something a tool can see with a watcher rather than by ending the turn with `finish_answer` and `wake_after_ms`: the briefing, `finish_answer`, the woken note and `timer_set` name `watcher_set` first. A workflow agent step that finishes with a watcher running parks and is woken when it fires.
- Update and Fetch on Admin -> Updates answer at once and the jar downloads in the background, with a progress bar, each step and the reason if one fails; a broken download resumes where it stopped. `installServerRelease` and `installServerReleaseFromUrl` now answer a `ServerReleaseDownload`: a script calling them must poll `serverReleaseDownload` until `DONE` or `FAILED`. The download time limit now means how long a connection may go without a byte (60 seconds); a changed value is kept with the new meaning.
- On the inline engine (`ORKNUX_TEMPORAL_ENABLED=false`, as in `orknux-one`) a second server started on the same database refuses to start, and a server restarted after a crash waits up to forty seconds for the old lease to run out.
- A new agent starts with every enabled plugin's skill catalog granted. Existing agents, and agents when a plugin is installed later, are left alone: grant those catalogs by hand where they belong.
- Admin -> Updates: every offered release's changes start closed; one opened stays open.
- Clicking a label on the issues page shows exactly the issues carrying it, no longer those that mention it; `workspaceIssues` takes a `labels` argument.
- A new token's secret is shown with a copy button instead of a Done link.
- An agent's Tools count no longer counts `http_allowList` beside the HTTP tool that brought it.


### 🐛 Fixed

- A chat page now draws an answer the server starts by itself - a watcher firing, an agent it asked answering, a reminder coming due - as it is written; it used to appear only after a reload. A chat left while the agent was thinking and opened again picks the answer up live too, and Stop still stops it.
- Copy buttons copied nothing over plain http at a LAN address; they fall back to the older copy command.
- Importing components: leaving out a tool no longer leaves out every agent holding it, and an action calling a plugin's function is no longer refused as missing where the plugin is installed.
- A model's usage was lost or under-counted when two answers landed at the same moment (on Postgres, with `HHH000099` in the log).
- An update through a proxy that cuts long requests failed with a bare "Failed to fetch"; the interface now says the server could not be reached.
- The install key sent with an official jar download followed redirects to other hosts, and the download had no time limit.
- A Slack connection seen from a replica without the lease says another server listens to it, instead of "not connected yet".

## 0.9.9.11

### ✨ Added

- Admin -> Settings -> HTTP tools: switch the agents' `http_get`, `http_request` and `http_download` off (grants are kept and come back as they were), or limit them to an allow list of URL patterns and methods, with a tester that answers from the same matcher the tools use. Agents holding one of them also get `http_allowList`, which says what the policy allows. Functions, JavaScript tools and plugins calling `orknux.http` are not affected; on an existing installation the tools stay on and allow any URL until somebody changes it.
- `orknux.connections.query({ type, name })` lets a function, JavaScript tool or plugin list its workspace's connections - id, name, type, address without its query string, auth kind, status and header names, never a credential. A plugin needs the new `CONNECTIONS_QUERY` grant, accepted by an administrator.
- A model's page links to its provider, beside the Provider field.

### 🔧 Changed

- An agent calling a plugin function or tool may pass only a connection it has been granted, by id or name; the tool's description and any refusal list only those of the kind, and an agent holding none is told to grant one in its Connections setting. Any connection of the right kind in the workspace used to do. Workflow nodes are unchanged. On upgrade, grant each agent that uses the Prometheus or Jenkins plugins the connections it should reach.
- `find_connections` is offered to every agent that has not switched it off on its Tools list, whatever the number of connections it holds; it used to appear only past six. An agent holding none is told so, and where connections are granted, instead of not having the tool. Every existing agent now holds it as Always, except one under a tool ceiling in a workspace that allows demoting built-ins. The briefing still lists a short grant up front.
- The bootstrap administrator from `ORKNUX_BOOTSTRAP_ADMIN_USERNAME` / `_PASSWORD` is created before the server opens its port, so a script that signs in the moment a new container answers is no longer refused for the first half second.


### 🐛 Fixed

- An Azure rate limit that arrives inside a streaming answer ("200: Your requests to ... have exceeded token rate limit") failed the agent step on the spot. It is a rate limit: waited out - for the time the provider names, or a short doubling backoff when it names none - and the call is asked again.
- A run whose agent step was waiting on its model when the server died now carries on and answers the message, without Rerun. On Temporal the step heartbeats, so a dead server's step is retried on a live one within `ORKNUX_TEMPORAL_STEP_HEARTBEAT_SECONDS` (default 30) rather than after the whole five-minute step timeout; on the inline engine (`orknux-one`) the step is asked again instead of failing as interrupted, up to `ORKNUX_INLINE_RESTART_ATTEMPTS` goes (default 3). Both are on Admin -> Settings under Workflow runs, as Step heartbeat and Agent step goes after a restart; the variables are where a fresh installation starts, and a run already going takes a heartbeat change up from its next step. Other kinds of step a restart cut short still fail as interrupted, and the retried agent's question is no longer written into its session twice.
- A plugin update whose download did not match what the marketplace published showed only INTERNAL_ERROR and an id; it now says what happened and to try again in a few minutes.
- A URL typed into a field is drawn as typed: the monospace font joined `://` into one glyph, so `http://` read as `http: /`.

## 0.9.9.10

### 🔧 Changed

- Admin -> Updates shows only the newest offered release's changes open; the others fold to their version line, and clicking a version opens or closes its changes.


### 🐛 Fixed

- A release stored on Admin -> Updates could not be started on Kubernetes: with the manifest's `emptyDir` and `fsGroup` the launcher was refused (`/tmp/orknux-release: Operation not permitted`) and marked the release failed. The launcher runs from the image, so the fix arrives with the new image; activate the release again after upgrading.
- An agent calling a plugin function or tool may pass only a connection it has been granted, by id or name; the tool's description and any refusal list only those of the kind, and an agent holding none is told to grant one in its Connections setting. Any connection of the right kind in the workspace used to do. Workflow nodes are unchanged. On upgrade, grant each agent that uses the Prometheus or Jenkins plugins the connections it should reach.
- `find_connections` is offered to every agent that has not switched it off on its Tools list, whatever the number of connections it holds; it used to appear only past six. An agent holding none is told so, and where connections are granted, instead of not having the tool. Every existing agent now holds it as Always, except one under a tool ceiling in a workspace that allows demoting built-ins. The briefing still lists a short grant up front.

## 0.9.9.9

### ✨ Added

- `ORKNUX_RELEASE_PIN` names the server version an installation runs, over whatever Admin -> Updates chose: a kept release that is signed and not below the schema floor, or the image's own version. A pin that cannot be honoured runs the image's own jar and says why, in the log and on Admin -> Updates; while it is set, the page cannot choose.
- `ORKNUX_HEAP_PERCENT`, `ORKNUX_NATIVE_MEMORY_MB`, `ORKNUX_MALLOC_ARENAS` and `ORKNUX_NIO_BUFFER_CACHE_KB` set the server's memory budget inside its container; see Changed for what the defaults do.
- `scripts/load/teams.py` and `scripts/load/watch.sh` are a load test of three teams' traffic against a container on one core and 2 GB, recording its memory and every restart and why.

### 🔧 Changed

- The server's heap is now the smaller of 75% of the container's memory limit and the limit less 1 GB, so a 2 GB pod runs a 1 GB heap instead of 1.5 GB. Under load the JVM needs about 650 MB beside its heap, so the 1.5 GB heap grew into memory the pod did not have and the kernel killed it at the limit (exit 137): the restarts production saw. glibc's malloc arenas are capped at 2, where it used to keep eight per host core and the memory they had freed, and the JDK keeps no I/O buffer over 256 KB per thread. An installation that sets `-Xmx` or `MaxRAMPercentage` in `JAVA_OPTS` keeps its own heap; the image's default `JAVA_OPTS` is now empty. Nothing to do on upgrade unless you had raised the memory limit to work around restarts, which is no longer needed for 2 GB.
- A container given less than about 1.3 GB now runs a 256 MB heap and says so in its log at every start, which is likely too small: give it at least 2 GB, or lower `ORKNUX_NATIVE_MEMORY_MB`.
- A run's page stops refreshing once the run has ended, and no page refreshes on its timer while its tab is hidden; it catches up when shown again. Every open tab used to ask once a second for as long as it stayed open.
- A stored release that stops starting ends on the image's own jar instead of in a crash loop, however it was chosen. The start loop now runs the launcher again when a stored release exits rather than leaving it to Docker or Kubernetes, and the release is marked failed, with the reason on Admin -> Updates, after the allowed boot attempts. A release that has run before counts only the starts that failed, so replicas restarting together never fail a healthy one.
- The plugin catalog lists Marketplace first and opens on it; Local, for a file of your own, is the second shelf. Opening the Catalog tab now asks the marketplace straight away.


### 🐛 Fixed

- A plugin function or tool that takes a connection as an argument is handed the connection itself - its address, auth kind and headers for a host of the plugin's own kind, as a connection setting is - instead of the id the agent or the workflow node wrote. A model may pass the connection's id or its name; one from another workspace, or of a kind the plugin does not use, is refused with the workspace's connections that would do, and the tool's description lists them.

## 0.9.9.8

### ✨ Added

- A kept server release can be removed from Admin -> Updates, its jar with it; the release running, the one chosen and the one it falls back to cannot.
- Every node in the workflow editor and on a run's page shows an icon: the one it was given, or else its kind's own (the picture the Add menu uses, and a speaker for text to speech). The node's Icon field shows that default greyed as Default.
- An image or decision node's model opens in the drawer beside the graph, the way an agent node opens its agent: the model page's own settings, saved in place, following the node's model picker. A ctrl-click still opens the model's page.
- An image or decision node has New beside its model, as an agent node has beside its agent: the drawer makes a model of the kind the node needs on one of the workspace's providers, the node points at it, and the drawer stays open on its settings.
- A run's page and a session's log refresh every second until somebody chooses another interval; lists still start at Off.
- Admin Settings has a Workflow runs heading with Steps running at once (default 4, 1 to 32), the most steps of one run that work at the same time.
- An agent's MCP server can be left out of an import, like one of its tools, and the agent arrives without it; a server the file names and this workspace lacks no longer blocks the import.
- Admin Settings has a Workspace copies heading with how long a copy may wait for a lock (default 60 seconds). A copy that waits longer stops and says which step it stopped at, rather than waiting for ever.
- The field picker for references and variables works from the keyboard: the arrow keys, Home and End move through the list, Enter picks and Escape closes.
- Admin Settings has a Logging heading that changes the server's log levels without a restart: the root level and any logger by name, applied on every server within 30 seconds, kept across restarts, audited, and reset to the configuration's in one press. A root set below INFO goes back on its own after 60 minutes, so a forgotten DEBUG does not fill a disk.
- Admin -> Workspaces exports a workspace to one file from its row, and Import beside Create Workspace brings such a file in as a new workspace, here or on another installation: its settings, connections, MCP servers, model providers, models and every component, without credentials or variable values, which the result lists for setting. Duplicate now also carries the workspace's timeouts, repeated-call limits and voice settings.
- A run's page folds its summary, graph and log, and a step's input and output, by a chevron at each heading; what is folded stays folded on every run's page.
- Admin -> Updates updates the server in place: Update on a release the official server lists, with its changelog, or upload a jar. Every jar must be signed with the Orknux release key the image carries and is checked again on every start, and one older than 0.9.9.8 or without the update launcher is refused from every source, since the server could not update back from it; the database keeps the last few (Admin Settings, default 3) and any of them can be rolled back to, as can the image's own jar, unless the schema has moved past what it can run on. Every server restarts on the chosen release, a release that will not start is given up on after three starts, and each update and rollback is in the audit log.
- Admin -> Updates also fetches a release from a URL, such as a company Artifactory the platform team fills: a jar's address, or a directory whose `releases.json` lists newer versions to fetch, prefilled from `ORKNUX_RELEASE_SOURCE_URL`. An optional token or `user:password` goes to that host only and is stored nowhere; the download goes through the proxy rules, is bounded by the jar size limit and Admin Settings' download time, and is verified exactly as an upload. Each source has its own switch under `ORKNUX_SELF_UPDATE`, all on by default: `ORKNUX_SELF_UPDATE_OFFICIAL`, `ORKNUX_SELF_UPDATE_UPLOAD` and `ORKNUX_SELF_UPDATE_URL`.
- A Slack connection's page shows its socket on one line - connected since when and when the last event arrived, or why it would not open - with a Reconnect button that closes the socket and opens it again on every server, and is recorded in the audit log. When another server is listening with the same Slack app the page says so ("Slack splits this app's events between N connections"), since Slack then sends that server a share of the events, and the log warns once.

### 🔧 Changed

- In-place updates are **on by default**: an administrator can run a signed release other than the image's own, without a change to the image tag. Where every version that runs must be approved, set `ORKNUX_SELF_UPDATE=false` before upgrading and the image's jar always runs. Both images now start through a small loop that chooses the jar, so PID 1 is a shell that hands `docker stop` on to the JVM; on a read-only root filesystem, mount an `emptyDir` or tmpfs at `/tmp/orknux-release` (`ORKNUX_RELEASE_DIR`).
- A release jar is about 350 MB. A reverse proxy or Ingress in front of the server - the old `orknux-ui` image included - refuses bodies that large by default, so to upload one on Admin -> Updates raise its body limit for `/api/server-releases`, or update from the official server or a URL instead.
- A node that is not a condition or a decision, drawn with lines to several nodes, now runs those paths at the same time rather than one after another. A failure on one path no longer stops the others: they finish, and the run ends FAILED. A node where paths meet still waits for all of them. A graph with no such fan-out runs exactly as before.
- The `orknux/orknux-server` image now serves the interface itself, on its own port 8080, so it is the whole product and `orknux/orknux-ui` is no longer needed; `orknux-one` has no nginx either. An installation still running `orknux-ui` keeps working, since the server answers every path it forwarded, but to move off it point the browser, published port, reverse proxy or Ingress at `orknux-server` on 8080 and remove the `orknux-ui` container (and `ORKNUX_UI_TAG`) - `deploy/README.md` and `deploy/kubernetes/README.md` have the steps.


### 🐛 Fixed

- A zoomed picture's close button sits just outside the picture's top right corner, not in the window's corner, which on a wide screen was far from it.
- Talking over a spoken answer in voice mode stops it again. The hold restarted at every gap between syllables, so ordinary speech never held long enough; a short noise such as a cough still does not interrupt.
- A Slack socket that died without the client noticing no longer stays "open" and deaf until a restart: one that has heard nothing for ten minutes (`ORKNUX_SLACK_QUIET_PERIOD`) and does not answer a ping is reopened by itself, with a log line saying why.
- Duplicating a workspace shows its progress from the first connection on, says when progress cannot be read instead of sitting on the first line, and logs every step, so a copy that stops can be found from the log.
- A model that cannot be reached says where it was called and why, such as "Could not reach http://localhost:11434/v1: connection refused", instead of "Request failed". This applies to agent steps, chats, provider checks, speech, transcription, pictures and decisions. A provider check no longer reports "No model list" for a server that is not there.
- A run started by a Slack mention, message or reply says so on the executions list and the run page ("Slack mention") instead of "Webhook", runs from before the upgrade included. The label comes from the trigger that started the run, so a run whose trigger has been removed still reads Webhook; what is stored is unchanged, so a rollback still reads every run.

## 0.9.9.7


### 🐛 Fixed

- A workflow agent on an Azure OpenAI provider retries again when Azure fails an answer it had already started, with a server error or a rate limit, up to the node's retry attempts. Since 0.9.9.5 these failures ended the step on the first try. A failure about the request itself is still not retried.

## 0.9.9.6

### ✨ Added

- A plugin that declares its own kind of connection is handed that connection's address, credential and headers, so it can call the service itself over `orknux.http`. Only for a connection in the workspace the plugin runs for; Slack and mail connections stay handles, because the server still speaks those on the plugin's behalf.

## 0.9.9.5

### ✨ Added

- An Azure OpenAI provider's page has an API select: Responses, or Chat completions (legacy). Every chat through the provider is sent through the one it names.

### 🔧 Changed

- Azure OpenAI providers send their chats through the Responses API, and every existing one is moved onto it on upgrade. A model with a reasoning effort shows its thinking there, from the summary the model writes. To go back, open the provider under Models and set API to Chat completions (legacy); nothing else needs changing.
- A model page's optional choices - Tool Calls Per Reply and Reasoning effort - name their empty state the same way, Unset: nothing set, nothing sent.


### 🐛 Fixed

- An Azure OpenAI model with a reasoning effort and tools failed on chat completions ("Function tools with reasoning_effort are not supported"); it is asked through the Responses API, and a tool loop carries the model's reasoning from one round to the next.

## 0.9.9.4

### ✨ Added

- Each `orknux_*` tool can be switched off on its own while an agent has Orknux access, so an agent can read runs without being able to start one. A hidden one is neither offered nor run, in chats, workflows and tasks; turning the grant off still takes them all.

- An Azure OpenAI chat model's page offers a Reasoning effort - default, minimal, low, medium or high - sent as `reasoning_effort` to its o-series or GPT-5 deployment; default sends nothing.
- A task's page lists the scratchpads it wrote into, opens one read-only, and keeps up as the task writes more; changing one is a link away, on its session.
- A Decision node for workflows: it asks typed questions - a choice, a score, a yes or no - about what the run carries, hands on the answers with their probabilities, and can send the run down one line per option of a choice, or down Yes or No on a yes-or-no question, with an Unsure line for an answer under the node's threshold. It runs on a decision model - Jev, TypeSafe's hosted one, or a Laya on your own hardware, added under Models as a Decision model provider whose key is optional - or on any chat model, which answers in the same shape with its own estimate of the probabilities.
- The manual shows drawing: pictures drawn in a chat and opened in the viewer, a task that drew two, one that laid its pictures out as a saved PDF, an image node and an agent that drew in a run, and the Artifacts page holding them all - photographed from a demonstration that really draws, as the screenshot installation now runs a stand-in drawing model.

### 🔧 Changed

- A chat model's page shows only the sampling settings its provider reads: Azure OpenAI and OpenAI's own API temperature and top-p, Ollama the same, Anthropic those and top-k, and a llama.cpp-style server under the OpenAI type all five. A setting the provider does not read is refused on save and no longer sent; a value already stored stays in the database until the model is next saved from its page, which clears it; an API client sending one is now refused rather than ignored.
- `finish_answer` is marked Always on every agent while the workspace keeps its built-ins fixed, and stays so whatever a save sends; only the unsafe built-in switch lets an agent hold it at Offer. Existing agents are marked on upgrade. An agent under a tool limit held it at Offer, so the one tool that brings it back was not in front of it.

- Where an agent node may wait, `finish_answer` requires `wake_after_ms`: `-1` finishes for good, a number waits. Left out, the model is asked to choose and its turn goes on; an agent had promised build checks every 10 minutes and ended with the wake-up simply left out.


### 🐛 Fixed

- Duplicating a workspace that already has a copy works: the copy takes the first free of "<name> copy", "<name> copy 2" and so on, and a copy of a copy counts on from the original. It used to be refused because "<name> copy" was taken. `duplicateWorkspace` takes its name as optional to match.

- An agent woken from a wait is told that nothing ran while it was stopped and that a repeating job goes round again now, and a wait's note is described as a note to its future self; one read its own "I have started pinging him" as work done.

- On SQLite, and so in `orknux-one`, the workspace copy's progress bar now moves: a page waiting on a long run could not get a word in until it was over, because SQLite lets whoever asks at the right moment have the database rather than whoever asked first, and the server now queues for it in order.

- An agent that asked another and ended its turn no longer sits out its whole wait when the answer lands in the moment before it parks; it is woken and reads the answer at once.

## 0.9.9.3

### ✨ Added

- On an agent's page, a tool or skill's name links to its page where it has one (a built-in does not), and hovering the row shows what it does - built-in tools included, which now say the first sentence of what the model is told.
- In the chat box, a word starting with the workspace's command marker offers the skills the chat's agent can reach, and Tab or Enter completes it in place.

- A model's provider is a select on its page, so a model can move to another of the workspace's providers and keep its id, settings and every agent pointed at it.
- A model provider can be duplicated from its row, with a copy of each of its models; its own key stays behind, and a workspace secret it reads is kept.
- A task always has `save_artifact`, whatever the agent was granted, and is told to save a file it makes there and link it in its summary; `save_artifact` takes a `contentKey`, so a PDF another tool made is saved as it is rather than typed back.

- ⏰ **An agent can set itself a reminder.** `timer_set` returns at once and the
  agent carries on; when the time is up it is told, with the note it left -
  between two steps if it is still working, or by being woken if it finished.
- 📬 **An answer an agent asked for reaches it, whether or not it waited.** An
  agent that asked another and ended its turn is woken when the answer lands: a
  workflow step waits instead of finishing, a chat answers again on its own, and
  a finished task carries on with what it had left.
- 📊 **Duplicating a workspace shows its progress** - the kind being copied,
  how many of how many, and a bar for the whole copy - so a long copy reads as
  working rather than stuck.
- 🪞 **Duplicate one thing from its list**: agents, models, actions, triggers,
  conditions, objects, skills, tools and memories each have a Duplicate button.
  The copy arrives under the next free name and points at the same functions,
  models and tools as the original.
- 🔇 **Every voice skill can be switched off**: `!caveman=off`, and the same for
  Angryman, Niceman, Jokeman, Crazyman and Rimeman.


### 🐛 Fixed

- A block of commands in a chat answer is highlighted: the command names and their flags are coloured, not only keywords and comments, and `shell`, `powershell` and `cmd` blocks are coloured too.

- A link to a saved artifact in a task, a chat or an answer shows a miniature under it: a PDF's first page, a picture itself, and a tile for anything else or a file that will not open.

- A task whose turn uses all its tool rounds takes its next turn instead of stopping as "could not answer"; the task's own turn limit is what ends one that never finishes.

- An agent asked by another now has its thinking written into its session, as a task's and a workflow node's always were.

- 🧩 **Every agent reaches the built-in skills, whatever catalogs it was granted.**
  `skill_list`, `skill_load` and `skill_search` followed the catalog ticks, so an
  agent with none could not load even `!caveman`. They are built-ins like the
  rest now, on unless hidden, and the built-in catalog is always held.
- 🤝 **Asking other agents keeps better books.** `agent_wait` takes its seconds
  written as `"300"` as well as `300` (it waited 30 instead), and `agent_asks`
  names the agent it asked rather than "an agent" and, after a restart, reports
  a failed ask as failed instead of showing its half-finished first line.
- ↔️ **A trigger's row actions are reachable at a laptop's width.** The table's
  columns added up to more than the card, so Export was drawn past its edge.
- ☑️ **"Allow unsafe built-in tool visibility" opens as it was saved.** It was
  stored all along; the settings page read every setting back but that one.

## 0.9.9.2

### 🔧 Changed

- 🕰️ **Every agent is told how its turn works.** The briefing now says, first,
  that an agent acts only during a turn and stops completely when it ends -
  so it does not promise to "check back later" with nothing to bring it back.
  `ask_agent` no longer claims to answer with what the other agent said: it
  starts the agent, and the answer has to be waited for.


### 🐛 Fixed

- 🗃️ **An upgrade to 0.9.9 no longer stops at V313** where the date plugin had
  a function returning an object. The migration left the type as it was, the
  database refused the row and the server did not start. Nothing to do: the
  rows are retyped just before V313 runs, and installations already past it are
  untouched. If you ran the manual fix, that is fine too.

## 0.9.9.1


### 🐛 Fixed

- ☁️ **A streamed answer from Azure OpenAI no longer fails with "`delta` is not
  set".** Azure's content filter can send a piece of the stream that carries only
  its verdict, and reading one failed the whole turn. It is passed over now.
  Nothing to change on the Azure side.

## 0.9.9

### ✨ Added

- 🤝 **An agent can ask another agent.** Its page lists which agents it may
  ask, and `ask_agent` puts a question to one of them in full and answers with
  what it said. The asked agent gets none of its own delegates, so the depth is
  one: a specialist answers, it does not run a project. Every ask is a
  conversation of its own, written under the session that asked and titled
  with the task, and the session page has a Sessions button at the top right
  that lists the main session and each subagent session with a green dot while
  an agent is at work in it - click one to read it. How many an agent may ask
  in one conversation is a setting: Admin → Settings carries the installation's
  number, ten to start (`ORKNUX_CHAT_MAX_SUBAGENTS`), and a workspace may set
  its own; zero takes the tool off the table.
- ⏰ **An agent can end its turn by waiting.** `finish_answer` takes a wake-up
  in seconds; the step parks and the run comes back to it when the time is up.
  Two bounds under Admin → Settings: the longest one wait may be, and how many
  in a row on one step - because the dangerous wait is not the first but the
  twentieth. Zero takes the wake-up off the tool.
- 🔎 **An agent finds the tools it needs rather than carrying all of them.**
  `find_tools` searches what the agent was granted and loads what it needs for
  the session, and a budget on the agent's page says how many it may hold at
  once. A hundred granted tools no longer cost every round a hundred
  descriptions. The same door for connections: an agent granted forty asks
  for the one it means by name or kind.
- 📝 **An agent can leave itself a note part-way through.** `note_to_self`
  writes a line down during a long task, and the session page draws the notes
  above the transcript.
- 🔑 **An agent's answer to `ask_agent` is kept under a key.** A subagent
  that wrote a page answered with the page, and the asker's only handle was
  the text - so it typed ten thousand characters back into `slack_upload`
  and the model's output cap cut them off. The answer is kept in the asker's
  session store now and comes back with a `contentKey` beside the text, to be
  passed to whichever tool takes one, the way a drawn picture is handed on.
  What the subagent's own tools kept - a picture it drew, a file it saved -
  is copied up into the asker's store when its turn ends, so a key the answer
  names works in the conversation that asked; and `save_artifact` answers a
  `contentKey` beside the url, so a saved file can be uploaded by key too.
- 🎯 **An agent node names the skills to load, and a Slack message can name
  them.** Every skill has an **id** now - letters, underscores and hyphens,
  unique in the workspace, derived from the name for the skills you already
  have and edited on the skill's page. An agent node on the graph gets a
  `skillIds` row beside its prompt: written out, or read from another node,
  and the skills those ids name are loaded for the model before it starts,
  whether or not it would have asked. The Slack trigger hands on
  `commands` - every word in the message that starts with the workspace's
  **command marker**, `!` to begin with and a box on Workspace → Settings -
  so `@orknux !review !security PR 12` lands the agent with both skills in
  front of it. The marker has an installation default in Admin -> Settings
  (`ORKNUX_COMMAND_MARKER`) that a workspace overrides. Orknux's own syntax, because Slack intercepts `/` and refuses
  a slash command it does not know. An id written on the graph that names no
  skill is refused at the save; one that arrived with a message is noted in
  the run and costs nothing else. `skill_load` takes an id as well as a name,
  and an agent's briefing lists each skill with its command and tells the
  agent to say so when asked what it can do - and to load the skill itself
  when a message carries the command.
- 🧾 **A variable can be a list, or a type a plugin defines.** Lists of
  strings, numbers or booleans, edited as one. A plugin declares a type with
  its own completion and validation, run in the sandbox: Slack 1.19 defines
  `SlackUser`, so a variable of that type is picked from the workspace's
  people with the same picker the workflow editor has, and a user id that does
  not exist is refused. Which Slack connection to ask is one of the type's own
  parameters.
- 🔀 **A condition can check a value against a list.** A Value condition takes
  no property: the node it sits on picks the value with the ordinary reference
  row, from anything the run carries, and the condition says whether it is in
  the list, equals, contains or matches.
- 🏷️ **A role names the directory groups that grant it, on the screen.** Admin →
  Roles takes the group names as they are, spaces and dots included. The only
  door used to be a mapping in the configuration file, keyed on a name the
  server had already rewritten, which an administrator could neither see nor
  change.
- 🐙 **Signing in with GitHub.** A third door beside the internal accounts and
  the directory.
- 🎙️ **Talking over an answer stops it.** Speaking while the model is speaking
  interrupts it; a workspace sets how long a voice has to carry before it
  counts, beside the other turn-taking bounds.
- 🔊 **A workflow can say something out loud.** A speech node turns a mapping
  into audio with the workspace's text-to-speech model, filed against the run
  the way a picture is.
- ⌨️ **Chat commands.** A line starting with `/` is a command the installation
  defines, listed as you type - what can be typed in a chat instead of said.
- 🔃 **Every table is ordered by whichever column somebody presses.** Twenty-odd
  lists, the workspace's and the administrator's, with the server doing the
  ordering where the list is paged. A sorted heading says the column's name
  and which way it is going.
- 🧭 **"Go to" reaches a part of a page.** The quick-actions box offers a page's
  sections, not only the page.
- 👁️ **A plugin's secret parameter can show what is being typed.** An eye on the
  box, only while something is typed - never over a stored secret, which the
  server never hands back.
- 📅 **A model's usage takes a date range.** Yesterday, last month, any window;
  thirty days was fixed.
- 🧩 **Custom objects in the editor say what their fields hold.** A field a node
  names for itself has a type - string, number, boolean, list, object - and a
  shape's fields are edited in the panel beside its node, like a trigger's.
- 🕰️ **A trigger's own page holds its history.** Every firing, with what it
  carried and what it started.
- 🏷️ **The labels offered first are the ones lately used.**
- 🗄️ **An installation can stop conversations being thrown away.** A switch
  under Admin → Settings: on some installations the session is the only record
  of a decision.
- 🌲 **Groups filed below their base can be found.**
  `ORKNUX_LDAP_GROUP_SEARCH_SUBTREE=true` searches the whole subtree under the
  group base; the default stays one level, which is what it always was.

- 📦 **An import can leave out a tool an agent points at, and name what it
  carries.** The import dialog offers Leave out on a "Not here" tool row - the
  agent arrives without that grant - beside everything the file carries, and
  Rename on every carried row: the name typed is the name the thing lands
  under, and everything in the file that pointed at it follows. A name that is
  taken is refused on the row rather than moved along, because somebody typed
  it. Templates take the same choices.

- 🗒️ **Scratchpads.** An agent keeps working files for the whole session -
  a page, a report, notes - and edits them in place instead of retyping them.
  `scratchpad_search` takes a regular expression, one pad and lines of context.
  Admin → Settings sets how much text and how much in files a session keeps.
- 🎨 **The product draws.** `diagram_render` (mermaid with subgraphs, or
  PlantUML) and `charts_render` (bar, column, line, area, pie, donut, scatter)
  answer a PNG for a chat or an SVG for a page, as a key. `pdf_fromHtml` draws
  diagram and chart blocks into a PDF, reads a linked stylesheet from its
  scratchpad, and `pdf_fromHtmlZip` lays out a report zipped with its pictures.
- 📦 **Archives both ways.** `zip_files` packs pads and keys into one archive;
  `zip_extract` unpacks one into pads.
- 👀 **An agent can look at a picture on demand.** `picture_view` shows the model
  the picture behind a key - an attachment it read, a chart it drew.
- 🧭 **Finding a tool is three tools.** `tool_find` searches by words,
  `tool_describe` shows one in full with its parameters, `tool_load` takes exact
  names; the briefing marks every tool *loaded* or *load it first*.
- 🤝 **Asking another agent does not wait.** `ask_agent` returns at once;
  `agent_wait`, `agent_asks` and `agent_list` - what each agent it may ask can
  do - go with it. A built-in *Delegating* skill says how to write the question.
- 🧠 **Memories can be corrected.** `memory_update` and `memory_delete` beside
  `memory_search` and `memory_save`.
- 📚 **Built-in skills for making things.** *Diagrams and charts*, *Complex HTML*
  and *Making a PDF*, found by `skill_search`, which looks inside skills' pages.
  And voices: *Niceman*, *Jokeman*, *Crazyman* and *Rimeman* beside *Angryman*.
- 🎛️ **A model's page sets tool calls per reply and sampling** - temperature,
  top-p, top-k, min-p, repeat penalty - each sent only when set.
- 📜 **Long sessions are summarised.** Past a size (40,000 tokens by default) the
  older turns become one summary the model reads instead; nothing is deleted.
- 🔎 **An agent can read a conversation's log** with `orknux_session` and find
  one with `orknux_sessions`, over MCP too.
- 🗂️ **Admin → Settings is in sections** - Agents, Tool calls, Tool list,
  Sessions, Scratchpads, Drawing, Commands - each reachable from Quick actions.

### 🔧 Changed

- 🔒 **The directory connection trusts what Admin → Networking trusts.** The
  certificate authorities pasted in there covered every outbound call except
  LDAPS, so a directory signed by an internal authority could not be reached
  at all and the sign-in said "invalid username or password". It is covered
  now. An installation whose directory already worked is unaffected.
- 👤 **A role given to somebody on the Users screen actually grants it.** For a
  directory user the box was saved, drawn under the name, and ignored: access
  was read from the provider's groups alone. It counts now, on top of whatever
  their groups give - which is how the first administrator of a fresh
  installation gets in, and how somebody gets one workspace for a fortnight
  without a group being made for them. A role ticked before this release and
  left there will be held after it; worth a look at Admin → Users first.
- 🔤 **A role name is matched as written and as rewritten.** A role named
  `platform.backend` now matches that directory group, as well as the
  `PLATFORM_BACKEND` the server used to turn it into.
- 🧮 **Asking other agents is bounded.** Ten per conversation where nothing was
  bounded; an agent that has spent them is told to answer with what it has.
  Raise it under Admin → Settings or per workspace.
- 📄 **PDF and charts ship as part of the product, not as plugins.** They
  used to be written into the Plugins page as built-in plugin rows: something
  the release already contained, offered for installing and removing, with an
  Uninstall button that always failed. `pdf_fromHtml`, `pdf_read`,
  `pdf_preview` and `charts_render` are now tools every agent holds by default
  the way it holds the clock, switched on its Tools list like any other
  built-in, and there is nothing on the Plugins page to install or unload. A
  workflow that calls one of them is unaffected: the function keeps its name
  and its id, so existing graphs go on running. There is no `built_in` flag on
  a plugin any more.

- 🧩 **PDF, charts, dates and markdown-to-text are the server's own code.** The
  plugins go; migrations V312–V316 re-point every workflow action that used
  them, so they keep working with nothing to do.
- 🪶 **Skills are no longer written into the system prompt.** An Always skill
  is named and loaded once per conversation, offered skills are not listed, and
  prompts are much shorter. An agent that relied on a page being inlined now
  loads it.
- 🔁 **`find_tools` is `tool_find` and `tool_load`.** Nothing stored names it,
  and the old name is still answered for sessions that remember it.
- 🖼️ **An SVG drawing answers a key, not its markup.** A workflow, which has no
  session, still gets the markup.
- 🧾 **The session store records what each key holds** - its type and whether it
  is bytes - so an upload never guesses. The Slack plugin's upload for agents
  takes only a key from Slack 1.28.0, which needs this release.
- 💾 **A session keeps 10 MB of text in scratchpads by default,** up from 1 MB,
  and files are held to their own budget. An installation that set its own
  number keeps it.
- 🧬 **Duplicating a workspace copies its connections, model providers and MCP
  servers** without their credentials, and lists which need setting. Nothing to
  do on upgrade.
- 🗃️ **55 migrations run on first start** (V272–V327), none of them applied by
  hand.


### 🐛 Fixed

- 🗜️ **`zip_files` takes the list of files however it is written.** A model
  that wrote the list out as a string - which is a shape they land on often -
  was told "files is a list", which is the one thing it believed it had sent,
  and it tried again the same way. The string is read now, and both the tool's
  description and its refusal carry a whole call written out rather than a
  sentence describing the shape.
- 📈 **A mermaid diagram this cannot draw says what can.** `pie` is real
  mermaid and gets written sooner or later; the PDF draws five kinds -
  flowchart/graph, sequenceDiagram, stateDiagram-v2, classDiagram, erDiagram -
  and used to answer by naming the headers that work, which reads as "try
  another spelling". It now says those five are the whole set and points at
  `charts_render` for a pie, donut, bar, column, line or area chart.
- 🚫 **A duplicate variable name says so where you are looking.** The server
  refused it and the page drew the refusal - as one red line at the top of the
  panel, above the catalog's name and off the screen from the add row at the
  foot of any real list, so adding a duplicate looked like a press that did
  nothing. The refused row now says so directly under itself, with what was
  typed still in it.
- 📋 **A refused sign-in says why in the log.** One WARN line naming the
  variables to check - the bind, the search bases, the group filter - where
  there was nothing at all. A directory or a database that stops answering is
  said once when it breaks and once when it mends, not on every probe.
- 🔌 **Copying an agent between workspaces is no longer refused over a plugin's
  tools.** A tool a plugin brings is in the agent's grant list like any other,
  and the importer read it as a workspace tool the target lacked - so an agent
  granted `github_pullRequest` could not be imported anywhere, and the plan
  said to create a tool that exists in every workspace. A plugin's tool is
  neither carried nor missing now: the row says which plugin brings it and
  the grant arrives intact. A plugin's skill catalog is treated the same way,
  instead of a folder of that name being made beside the plugin's own.
- 🔑 **The sign-in page offers a password reset only where the installation
  keeps the passwords.** Under a directory sign-in the Reset link led to a
  page that could do nothing about a directory's password.
- 🧯 **A group search that cannot run answers the sign-in instead of a 500.**
  An absolute DN in the group base, or a filter without `{0}`, used to escape
  as a stack trace; it is a refusal with the reason in the log now.

- 🖼️ **Pictures reach a PDF.** The layout refused every image it was given, so
  no picture was ever drawn into one, and nothing said so.
- 🧬 **Duplicating a workspace keeps what can be copied.** One component that
  could not come threw the whole copy away; now each is copied on its own, in an
  order that retries what depends on something later, and what is left behind
  is counted with a reason.
- 🔁 **A local model no longer loops on tool calls.** Its own reasoning goes back
  to it, repeated calls are answered with a pointer, a call cut off at the output
  limit is sent back whole, and an empty answer is asked again.
- 🗄️ **A fresh SQLite installation starts.** The baseline was missing a table.
- 🔒 **A long chat is compacted on SQLite without stalling.** The summary was
  asked for inside the transaction that records the message, so recording its
  usage waited thirty seconds for the lock and failed.
- 📎 **A screenshot on a Slack message reaches the agent** whichever workspace's
  connection heard the event.
- 🧜 **Mermaid subgraphs, database nodes and quoted labels draw,** and a fence or
  a `mermaid` line on top is taken off.

## 0.9.8.3


### 🐛 Fixed

- 🧠 **An agent that said it would remember something now does.** `memory_save`
  wrote its audit line as the signed-in user and failed where there is none -
  an agent answering a Slack message, running as a workflow node or working a
  task - and the memory was rolled back with it. It worked from a chat, which
  is why it looked intermittent. And a workspace could have nowhere to write at
  all: every workspace now has a memory catalog of its own, seeded for those
  that exist and made with those made since, which can be renamed but not
  deleted. The search that reads them back looks for every word of the
  question on its own and ranks by how many it carries, so "what does OPS stand
  for" finds the line that says.

## 0.9.8.2


### 🐛 Fixed

- 🔒 **A trusted certificate is trusted by everything that goes out, not only by
  MCP.** The list under Admin → Networking was read by exactly one client:
  `McpClient` fetched the context and set it itself, while every other outbound
  call - a plugin's HTTP request, a model, an action, a webhook - was built from
  `ProxyRouter.builder()` and got the JVM's roots alone. So an administrator who
  pasted their internal authority in found their MCP servers reachable and their
  Confluence plugin still failing to build a chain, with nothing on any screen to
  explain the difference. The builder attaches the context now, so everything
  built from it inherits both the proxy rules and the trust - and a plugin's
  client is rebuilt when the list changes, so an authority added while the server
  is running is picked up without a restart. Installations that have added no
  certificate are unaffected: no context is attached where there is nothing to
  attach, which is the path they were already on.

## 0.9.8.1

### 🔧 Changed

- ⏱️ **How many rounds of tool calls an agent gets is a setting.** It was eight,
  written into the code, and an agent holding twenty tools spent three of them
  listing and loading before the work began: what came back was "kept looking
  things up without reaching an answer", with everything it had gathered thrown
  away and nothing anybody could change about it. Admin → Settings now carries
  the number every agent follows, and an agent whose work is longer carries its
  own on its page - empty there means "follow the installation". Between 2 and
  100 at both doors; `ORKNUX_CHAT_MAX_ROUNDS` sets what a fresh installation
  starts on, and the quick chat panel follows the installation's number too.
  Nothing changes for an installation that leaves it alone: eight is still eight.

## 0.9.8

### ✨ Added

- 🛒 **Plugins install from a marketplace.** The Plugins screen gained a catalog
  beside the list of what is installed: a shelf of listings with icons,
  descriptions, tags and versions, browsable and searchable, installed with one
  press. A listing is fetched through the server rather than the browser, so an
  installation behind a proxy reaches it under the same rules as everything
  else, and the bytes are checked against the digest the catalog published
  before anything is loaded. The catalog outranks the zip's own manifest where
  the two disagree, an install key travels on both doors, and a release carries
  the notes its author wrote — read under a Changelog tab on the listing.

- 📦 **The plugins and the SDK moved out to `orknux-extension`.** They were
  folders in this repository, released when the server was released. They are
  now their own repository and their own package, `@orknux/plugin`, which is
  what a plugin is written against — so a plugin ships when its author ships it,
  and an installation takes a new plugin without taking a new server.

- 🧩 **A plugin brings more than functions.** Its own libraries, allowed by
  whoever loads it; skills, granted to an agent as a catalog of their own;
  object shapes its functions can return and a workflow can hold an answer to;
  and tools declared for agents apart from its functions, which appear in the
  Tools list beside the workspace's own and on the agent form's grant list. A
  plugin's function can be edited in place, and the edit survives a reload, a
  restart and a re-install.

- 🎨 **An agent can draw, and can see.** `chat_draw_picture` in a chat and
  `draw_picture` in a run, both behind a grant that can be seen in the Tools
  list and switched off; a picture already on the conversation is handed to the
  model as an image rather than described to it; and an image node draws one as
  a step of a workflow, keeping its prompt and passing the picture on beside
  whatever reached it. A drawn PNG says how big it came out, and what a picture
  tool answers is a key into the session's store — the thing another tool can
  take to *deliver* it — rather than a link into this installation.

- 🗂️ **Everything a workspace has made, in one place.** An Artifacts page, and
  `save_artifact` for an agent to add to it. A picture opens in the viewer; a
  document an agent wrote — HTML, markdown, text, PDF — opens to be read, served
  inline under a sandbox that allows it no script, no cookies and no network. An
  open artifact is in the address bar, so a link to one opens it.

- 🧾 **An AI session carries a store of its own.** A key and a JSON value per
  session, which is how one tool hands bytes to another: a plugin that makes a
  PDF, a tool that draws a picture, and whatever uploads them all speak the same
  key. It is what makes a picture deliverable without a link.

- 🔍 **Nine paged listings are searched by the database.** Tools, functions,
  conditions, actions, triggers, objects, agents, workflows and libraries: what
  is typed narrows the whole list rather than the page that happens to be on
  screen, so a match on page four is a match.

- 💬 **A chat is answered whether its reader stays or not.** A text turn is a
  record kept for whoever comes back, so closing the tab no longer loses the
  answer being written; Stop still stops it. Chat messages say when they were
  sent, a compaction carries the summary it made rather than only a count, and a
  run's transcript says what the model is thinking while it is thinking it.

- 🧰 **The sandbox learned a few things.** `orknux.encoding` for base64 both
  ways, `orknux.crypto` because the engine has none, `orknux.render` to turn a
  page or a PDF into a picture, and three more Slack doors — follow a message
  link, name a mention, write one.

- 🛑 **An agent can say the work is done and stop.** `finish_answer`, offered to
  an agent inside a run. A round ends when the model writes prose instead of
  asking for another tool, which assumes the answer *is* the prose — and an
  agent that posted its own reply to Slack has nothing left to write. Asked for
  an answer anyway it either repeated the message or answered with nothing,
  which reads as a failure, which is retried, which posts the whole thing twice.
  The step now finishes rather than failing, with whatever the agent passed —
  usually nothing, because the thing it made went somewhere the graph is not.

- 🔗 **A picture has an address when an agent asks for one.** `picture_link` in
  a run and `task_picture_link` in a task: pass the key a drawing answered with
  and get markdown back, for putting the picture at a particular point in what
  is being written. The drawing itself still answers with a key and never a
  link, because a key is what a tool that uploads a file takes; this is the
  other case, asked for on purpose. Only that run's or that task's own pictures
  resolve.

- ⏱️ **How long a plugin may run is a setting.** A plugin call is bounded by the
  number on the Settings screen rather than the one the server was started with:
  1–300 seconds, 30 by default. That page now has one Save at the top for every
  number on it, rather than one beside each.

### 🔧 Changed

- ⚠️ **A listing carries tags, not one category.** A marketplace still answering
  with a single category word has it read as a tag, so nothing breaks — but the
  shelf narrows by tag now, and a plugin can be in more than one place. Both
  catalog queries climb down a ladder of fields, asking for the newest shape
  first and falling back a rung at a time, because GraphQL fails a whole query
  over one field a server has not heard of.

- 🔌 **A capability a plugin did not ask for is a question, not a 500.** Loading
  one that reaches further than its manifest declared asks whoever is loading it
  to allow the difference, in the same modal that allows its libraries.

- 🖼️ **A picture handed to a model carries its host.** The links were relative,
  so a model that pasted one pasted a path with no host behind it. They are
  absolute now, built from the installation's own address — and what the picture
  tools answer is a key rather than a link at all, because a link pasted into a
  chat is punctuation. `save_artifact` is the one tool that still answers with
  one, and composes the markdown itself: an artifact *is* a thing at an address.

- 🔎 **The tools list is searched by name.** It was name or description, and a
  description here is a paragraph written for a model to read — so "date"
  returned every GitHub tool, because their descriptions mention a commit's
  date. Both halves of that list, the workspace's own and the plugins', narrow
  by the same rule.

- 🧹 **Run history is swept, and a deleted workspace takes its runs with it.** A
  retention the Settings screen sets, and a delete that no longer leaves rows
  nobody can reach.

- 📡 **MCP servers are checked on a timer**, not only when somebody presses the
  button — so a server that went away is marked as away before somebody's run
  finds out.

- 🧱 **A workflow name is taken only in its own workspace.** It was installation
  wide, which meant two teams could not both have a workflow called
  "Onboarding".


### 🐛 Fixed

- 📡 **A provider that ignores `stream: true` is still read.** `stream: true` is
  a request, not a guarantee, and a local server or a proxy in front of one may
  answer with the whole completion in one ordinary body. Read for frames that
  were not there, that came back as "the provider answered with no message" — a
  silence invented by the reader — and the step failed. A stream that carried
  nothing at all is now asked once more without streaming, and what that says is
  the answer.

- 📎 **A file shared in Slack reaches the agent.** It arrives with the message
  and is carried on the thread's other messages too, so "look at this" works
  when the picture came a turn earlier. A mention with no files at all is a
  mention rather than a crash.

- 🔁 **Slack sending the same event twice does not run it twice.** A retried
  delivery is recognised and dropped, so one message starts one workflow.

- 🧭 **Two nodes in one workflow may share a definition name**, and a workflow's
  own definition is named among its own rather than competing with every
  workspace's. Deleting a condition no longer raises about a workflow nobody
  named.

- 🪟 **A new node lands in view.** It was placed where the canvas was rather than
  where somebody was looking, which on a large graph meant adding a node and
  seeing nothing happen.

- 🖱️ **A picture drawn in a chat opens when clicked**, and is in the chat's
  files at once rather than after a reload — the one place in the application
  where a picture is made was the one place it was neither.

- 📛 **A plugin's tools are not named by the core.** The note on a drawn picture
  told a model to call `slack_uploadBinary`, which exists only where that plugin
  is loaded; it now says what kind of tool to look for and lets the agent read
  its own list.

## 0.9.7

### ✨ Added

- ⏱️ **How long a tool or function may run is now a setting, at three scopes.**
  Every script ran under the installation's one bound — five seconds unless the
  server was started differently — and changing it meant an environment variable
  and a restart. A tool or function can now carry a timeout of its own, in its
  editor; a workspace can set a default on its settings page; and the
  installation's bound is what remains where neither has said anything. The
  nearest number wins, it is read per call so a change decides the next run and
  never one in flight, and 1–600 seconds is the range everywhere — a timeout
  typed in milliseconds by mistake is refused rather than holding a thread for a
  fortnight.

- 🔐 **A tool can be handed the workspace's variables, the way a function is.**
  External parameters, the same arrangement functions have had: chosen by
  variable in the editor, appended by the sandbox after the parameters the tool
  declares, and never shown to the model — so a tool reaches a credential
  without the credential passing through a conversation. The signature marks
  them `(external)`, and the agent is never told they exist.

- ✏️ **Renaming a function follows into the scripts that call it by its name.**
  An import is held by id, so a rename never broke a caller — but every importer
  whose alias *was* the function's name kept spelling the old one, and the next
  person reading that code went looking for a function that does not exist. The
  alias and the `imports.name` written in the importer's code now move with the
  rename, in both languages, with a version recorded per rewritten importer. An
  alias the importer chose for itself, or one the new name would collide with,
  is left exactly as chosen.

- 🧠 **An agent can write a memory, not only read them.** `memory_save`, beside
  `memory_search` and under the same catalog grant — an agent that could only
  read was an agent whose lessons died with the conversation. A repeated title
  updates the memory rather than doubling it, the catalog may be left unsaid
  only while the agent holds exactly one, and the author is the agent's name, on
  the card and in the audit.

### 🔧 Changed

- ⚠️ **A tool's code is checked against its declared parameters when it is
  saved** — the rule functions were always held to, and the gap behind the
  strangest bug in this release: a tool whose code took three parameters while
  its details held the one legacy `input` map saved fine, and then the model
  filled `input`, whose whole object landed in the code's first argument. Code
  whose arity disagrees with the declared parameters plus externals, or that has
  no default export to call, is refused at save with both counts named. **A
  tool already carrying such a mismatch keeps running as it did, but its next
  save is refused until the code and the parameter list agree.**

- 📏 **A description has room for a worked example.** Tool and function
  descriptions were capped at 500 characters with nothing checking — a longer
  paste failed as a raw database error surfaced as INTERNAL_ERROR. Both columns
  now hold 4000, and going over is a refusal naming the count.

- 🔑 **An empty value on a variable update now clears what is stored.** It used
  to be read as "nothing was sent" and dropped, so a secret could never be set
  back to empty. Null still means "leave the stored value alone", which is what
  a form that cannot show a secret sends.


### 🐛 Fixed

- 🧵 **A condition's function gets its externals where the declaration puts
  them.** The legacy whole-payload call appended the workspace's variables right
  after one argument whatever the function declared, so a function declaring two
  parameters and an external read the payload as its first parameter and the
  external as its second. The argument list is squared to the declared count
  before the variables are appended, so a secret can never slide into a declared
  parameter's place.

- 👁 **A secret saved empty can be edited again.** It never rendered its reveal
  eye, and without the eye its box stayed read-only forever, with a tooltip
  pointing at a control that was not there. A box holding nothing has nothing to
  hide, so it stays open; the eye is drawn only where there is something to
  reveal, and a revealed secret can now be cleared by saving it empty.

## 0.9.6

### ✨ Added

- 🌐 **A function can make an HTTP request.** A workspace's JavaScript could not
  reach an outside service at all, so anything that needed one meant an action or
  an MCP server - a heavier thing to build and keep for a single call.
  `orknux.http.get`, `.post` and `.request` are made **by the server** on the
  function's behalf: the script hands over a URL and gets an answer back as data,
  so it never holds a socket. **Where it may get to is the installation's proxy
  rules**, the same ones a Slack call and an MCP call obey. An object body is
  sent as JSON and given the content type; a JSON reply arrives parsed as `json`
  beside the `body` it came from; a failure is a value with `error` on it rather
  than an exception, so a condition that could not reach a service still decides.
  Put a credential in a workspace variable, which arrives as a parameter - not in
  source that is revision-tracked and exportable.

- 🪵 **A function or a plugin can say what it is doing.** There is no `console` in
  the sandbox and `print` is turned off by name, so until now a script that
  misbehaved left nothing behind but its answer. `orknux.log.debug`, `.info`,
  `.warn` and `.error` write to the server's log under loggers of their own, so
  what scripts say can be turned up without the server getting louder with them.
  **The level is decided inside the sandbox** - `ORKNUX_SCRIPT_LOG_LEVEL` and
  `ORKNUX_PLUGIN_LOG_LEVEL`, either of them `off` - so tracing left in a function
  costs one comparison while it is turned off. A line names the workspace, the
  function, and the workflow and execution where there are any; anything that is
  not a string is logged as JSON.

- 📝 **A new function's code says what it may call.** The stub opened with an
  empty body and a sandbox whose whole surface is one global nobody has heard of,
  so the first thing anybody wrote was `fetch` and the second was a refusal.
  Four commented lines name what is there, and are deleted in one keystroke by
  anybody who already knows.

- 🧩 **An Object node with fields of its own now says so.** That mode has been
  there all along - a node with no saved shape holds whatever fields you name on
  it - but the Shape picker listed the workspace's saved objects and nothing
  else, so the mode had no name on screen: an untouched node read *Choose a
  shape…*, which is what a control somebody forgot to fill in looks like, and
  choosing a saved shape was one-way because there was no row to go back to.
  **Custom** is now a row in that list, marked apart from the saved shapes, and
  choosing it brings the fields editor back. Nothing about what is stored
  changed, so a node drawn before this reads as Custom because that is what it
  is.

- 🔁 **A workflow can be duplicated.** Trying a change to a workflow that is
  already in use meant either redrawing it node by node or editing the one that
  works. The copy button on a workflow's row takes the graph whole - every node
  with its settings, its mappings and where it sits, every edge with the branch
  it leaves by - and opens the copy's canvas. **The copy is always a draft**,
  whatever the original was, which is what makes this safe to press on a
  workflow with triggers on it: an event runs the published copy, so nothing
  starts the duplicate until somebody publishes it. The triggers are pointed at
  rather than copied, since a duplicated trigger would be a second webhook path
  nobody asked for. It is named for what it came from, numbered if that is
  taken, so pressing it twice makes a second copy instead of a refusal.

- ⚠️ **A signature edited in the code now moves the panel beside it.** The two
  are one thing with two controls, and only one direction was wired: editing a
  parameter in the panel rewrote the declaration, editing the declaration left
  the panel showing the old parameters - and it is the panel that is saved. So
  typing the change into the code, which is what anybody writing code reaches
  for, produced a function whose stored signature was whatever the panel still
  believed. It is read back after a pause rather than on each keystroke, and a
  declaration that is mid-edit leaves the panel alone rather than emptying it.

- 🔐 **A server behind a private or self-signed certificate can be reached.** It
  could not be: the failure was *unable to find certification path to requested
  target*, eight words of Java naming no server, no certificate and no remedy —
  and the only fix was the JVM's own trust store, which an administrator running
  a container image cannot reach without rebuilding it. **Admin → Networking**
  now holds the list of certificate authorities this installation trusts: give
  one a name, paste its certificate in PEM, and it is trusted **as well as** the
  roots already trusted, never instead of them, so nothing that worked before
  stops. The hostname is still checked and the chain still has to build; there is
  no trust-everything switch, deliberately. An authority that has expired says so
  on its row rather than quietly not working, and removing one takes effect on
  the next connection rather than at the next restart. A paste that is not a
  certificate is refused in words that say what to do rather than as Java's own
  *No certificate data found*.

- 🔌 **An MCP server can be asked whether it is there, and says what went
  wrong.** There was no way to check one: an address that was wrong or a token
  that had expired showed up as an agent quietly having fewer tools than its
  screen listed, with nothing anywhere saying so. Check on the server's page
  opens the same handshake and asks for the same tool list an agent does, and
  reports what it found. Every failure used to arrive as the same eight words —
  *the server did not complete the MCP handshake* — for a wrong address, a
  refused credential, a rejected protocol version and a proxy answering instead;
  each now says which, quoting what the server itself said. A handshake refused
  inside a 200, which JSON-RPC allows and which used to read as success, is
  reported as the refusal it is.

- 🔌 **An MCP server's page says which agents hold it.** It was the one
  registered thing with no *Used by* panel, because an MCP server was counted
  among the things nothing points at - and an agent names one in its grants.
  Removing a server takes that capability off every agent holding it and does
  not ask, so the page most likely to be looked at before a Remove was the page
  that said nothing about what a Remove would cost. The panel sits directly
  above the Danger Zone, and each row opens the agent that holds it. A server
  nobody was granted says so in words.

- 🔊 **A speech model can be told not to read the blank lines.** Readers do not
  agree on what an empty line is: some pause on one for far longer than the
  sentence deserves, some take it for the end of the utterance and clip what
  follows, and an answer written in paragraphs is full of them. Skip empty lines
  when reading, on the model's own card, hands the reader the lines with the
  blank ones taken out and the rest in their own order — the line breaks between
  them stay, because that is where a reader draws breath. It is a fact about the
  reader rather than about the answer, so it sits on the model and two speech
  models in one workspace can differ. Off unless it is turned on, so nothing
  reads differently until somebody asks for it.

- 🧩 **A plugin can ask the server to read a Slack thread.** Slack's message
  event carries no reply count, so *is this the first reply* — the commonest
  thing anybody gates a workflow on — cannot be answered from what arrives; the
  thread has to be read, and reading it needs the network a plugin deliberately
  does not have. So the server makes the call, under a **capability** the plugin
  declares and somebody accepts. Capabilities are a second list beside the
  permissions and are accepted separately, because the two differ in kind: a
  permission turns on a language feature and reaches nothing, while a capability
  is this server acting on the plugin's behalf. Nothing about the sandbox is
  relaxed to do it. `orknux.slack.thread(connection, channel, threadTs)` is
  declared in the plugin template, so any editor completes it — and refuses a
  connection of the wrong kind, because a `SlackConnection` carries its kind in
  its type.

- 🌐 **A plugin an administrator agrees to can make requests.** A plugin knows one
  outside service, and until now it could only ask the server about Slack. It can
  now ask for **`NETWORK_REQUEST`** — the widest thing on the capability list, and
  the summary says so where somebody reads it before accepting: *make requests to
  any address this server can reach*. Off until it is granted, granted per plugin,
  and every request goes out through the proxy rules, so an installation's own
  rules govern where it gets to — the same rules an MCP call and a Slack call obey.

  **The sandbox did not change.** There is still no socket, no `fetch` and no way
  to ask for one: a capability is a function the server implements, and what
  crosses is a url in and a status, some headers and a string back. So a package
  that calls `require('net')` is exactly as uninstallable as it was, which is
  worth knowing before reaching for this to fix one. `file:` and anything else
  that is not http is refused, and a plugin cannot set the headers that would
  make this server's request look like somebody else's.

  A workspace's **functions** do not get this one. They get the Slack call,
  because that can only reach connections belonging to the workspace the run is
  in — but a function is written by whoever can write one and runs the moment it
  is saved, and there is nobody in that story to agree to anything.

- 📦 **A package that is more than one file can now be installed.** Most
  published packages are: an entry that requires a file beside it, or a second
  package, was answered with *build a bundle and upload it* — and the person
  reading that had to go and install Node to do something the server was already
  holding the archive for. **Libraries** now offers to bundle instead. It says
  what would go in, with every package at the version its range resolved to, and
  makes them into the one file a library has to be if you say so. Choosing
  several files at once does the same thing, and asks which of them it is
  entered by rather than guessing.

  A CommonJS file goes in exactly as it arrived — nothing minified, no specifier
  rewritten — and what went in is listed on the row afterwards, because a bundle
  is an artefact **this installation assembled**: no registry published it, and
  nobody outside can hash it to the same thing. That is why it is offered rather
  than done quietly.

  **A package published only as an ES module works too.** `import` is syntax and
  a bundle has nothing to hand it, so those files are rewritten as CommonJS on
  the way in — by Babel, which does that for a living, vendored so an
  installation with no network still installs libraries. The bundle's header
  names every file that happened to, so what is the published file and what is
  not can still be told apart. The first library that needs the compiler waits
  about two and a half seconds for it to load, once, ever.

  A file reaching for Node's `fs` is still refused by name, and so is one the
  compiler cannot parse; two packages needing different versions of a third are
  refused with both versions, since one file cannot hold two. Where a package
  publishes a `browser` map — the field saying what to do with a file where there
  is no Node — it is honoured, because that is exactly the environment a library
  runs in. Nothing about the sandbox changed: a bundle is
  CommonJS and is wrapped on the way in exactly as any other CommonJS library
  is.

- 💬 **A long chat can be summarised instead of failing.** A conversation that
  outgrew its model's window stopped working, and it stopped with a number —
  *maximum context length is 128000 tokens* — which is true and useless: the
  only thing anybody could do about it was start again and lose everything.
  **Workspace → Settings → Chat Compaction** now holds a threshold: above it,
  everything but the last few turns is replaced by one summary of itself and the
  chat carries on. **Those messages are gone**, which is what compacting means —
  so it is off until somebody sets a threshold, and every workspace starts off.
  The summary's length is a setting too, and so is the model that writes it:
  summarising is a cheaper job than answering and happens once in a while, so a
  workspace talking to an expensive model can summarise with a small one.
  Compaction happens before a turn is sent rather than after one fails, and a
  summariser that will not answer leaves the conversation alone — a chat that is
  still too long is a better outcome than one whose older half was thrown away
  by a network error. The chat says so both ways round: a line while the summary
  is being written, and a note in the transcript saying how many messages were
  replaced by it - compaction that happened silently read as a turn that had
  stalled, and left a summary in the conversation nobody had been told was
  written.

- 🔗 **A Slack trigger says which connection its event arrived on, and a function
  condition can be handed arguments.** Both are what the above needs to be
  correct rather than merely possible: a workspace with two Slack connections has
  two Slacks, and a thread read through the wrong one is somebody else's. A
  condition now takes one argument per parameter its function declares — a
  written value, or a reference to a field the run carries, such as the trigger's
  thread and the connection it came in on. A condition with none behaves exactly
  as it did, so nothing written before this changes.

- 🧵 **A function can read a Slack thread, and be handed the connection to
  read it through.** The plugin could; a function written in the workspace could
  not, and a function is what most of this product is made of. `orknux.slack.thread`
  is now declared in the function editor and answered by the server on the
  function's behalf - the sandbox still has no network, so what crosses is a
  request and a page of JSON, never a client. A parameter may now be typed
  **connection**, which is what makes the call sayable: a function declaring
  `string` worked and told nobody reading it what the string was for. Both
  screens that ask for one - the Test Run window and an action's parameter
  mapping - offer the workspace's connections by name rather than asking for an
  id off another page. A thread on a connection belonging to another workspace is
  refused as though it were not there.

- ▶️ **A finished task can be told to carry on.** The only way back into one
  that had ended was to start it again from nothing, which threw away everything
  it had worked out and paid for the same reasoning twice. The box that was
  already at the foot of a finished task now sends what you write into the same
  task, with its history behind it, and the task picks up where it stopped.

### 🔧 Changed

- ⚠️ **The quick chat panel now writes down what it did.** It ran a tool loop of
  its own that nothing recorded, so a panel given permission to write could
  start a run and leave no account of having started one — the one loop here
  whose authority is a switch was the one loop with no transcript. Each round
  now goes into an LLM session, one per person per workspace, filed under
  `quick-chat`: the question, every tool it called with what it was passed and
  what came back, and the answer. It records through the same recorder every
  other loop uses, so the same redaction applies to it — a credential in a
  tool's arguments is starred out on the way in rather than by a second pass
  that could reach a different answer. The session is written and never read
  back, so the panel still has no memory of its own.

- ⚠️ **Leaving an issue now returns to the list you were on, filters and
  all.** The filters live in the address so that a narrowed tracker is a link
  somebody can send - but every way out of an issue named the list by its bare
  address, so filtering down to the handful that matter and opening one of them
  put you back at Open, newest first with the filtering to do again. The arrow,
  the leave guard and the way out after a delete all return to the list that was
  left. The issue's own address is unchanged: it carries no filters, because a
  link to an issue is what people paste to each other and two that differ only
  by somebody else's filtering would look like two different pages.

- ⚠️ **Asking for the answer again, in voice mode, is now read aloud.** It was
  not. The composer and the voice panel are two doors into the model and only
  one of them was wired to the reader, so a conversation being held out loud
  went silent at exactly the press that says the last answer was not good
  enough — the panel had never been told a turn was happening, and sat there
  listening while an answer nobody would hear was written behind it. The press
  now goes through the panel, which reads the second answer the way it reads
  every other, and cuts short the reading of the one being replaced rather than
  finishing it first.

- ⚠️ **A workflow with two triggers now runs only the branch belonging to the
  trigger that fired.** It used to run both. A trigger node has nothing pointing
  at it, so every one of them counted as a beginning: one message arrived, both
  branches went, both agents were charged, and the send that succeeded belonged
  to the trigger that had not fired — with no way to tell which message would be
  the one that went out. **Republish the workflow to get the new behaviour**: a
  published copy is what an event runs and is never rewritten, so one published
  before this release goes on running both branches until it is published again.
  Runs nobody triggered — a person pressing Run, an API asking for the workflow
  itself — still begin at every trigger, since nothing says which half to prefer.
  Repeating a run repeats the half the original ran.

- 💾 **The workspace settings page has one Save, at the foot of it.** Some
  cards had a Save of their own and some did not, so whether a change was kept
  depended on which card it was in - and there was no way to tell by looking
  which kind you were in front of. Every control on the page is now a draft until
  the one button at the bottom is pressed. It writes only the fields that were
  actually touched, which matters more than it sounds: saving everything on the
  page would have quietly put back whatever somebody else had changed elsewhere
  since it was opened.


### 🐛 Fixed

- 🧩 **Looking at a saved shape no longer throws away an Object node's own
  fields.** Naming fields under **Custom**, glancing at a saved shape and coming
  back left the node holding the shape's fields and yours gone. They are set
  aside while a shape has the panel and restored when Custom is chosen again.

- ⚖️ **A condition's parameters are filled in on the node, with the ordinary
  pickers.** They were on the condition's own settings page, which has no graph
  behind it - so a reference had to be typed from memory into a plain box - and
  they were one shared list, so two nodes asking the same question about
  different threads had to be two conditions. They belong to the node now, drawn
  with the same Value/Reference switch and field picker every other parameter
  uses. **A condition that already carries arguments keeps them**, so no graph
  changed meaning.

- 🔎 **The field picker's search stopped keeping whole groups.** It matched the
  group's heading as well as the field, so a graph with a *Slack reply received*
  trigger and an *Azure* agent answered `re` with every field of both - a search
  box that appeared to do nothing.

- 📄 **A list goes back to the first page when the workspace changes.** Standing
  on page 3 of Triggers and switching workspace asked for page 3 of the next one,
  which answered truthfully with nothing: an empty list on a workspace that has
  triggers. Every paged list on a workspace had it.

- 🔌 **An agent's MCP servers are chosen from a list.** They were chips and a box
  to type a name into, so granting one meant knowing its name by heart and
  nothing on screen said which existed. They are the same list as Tools now, with
  a search and a count; **a grant naming a server this workspace does not have is
  still shown**, marked, and can be revoked.

- ✏️ **Renaming a function in its code moves the panel beside it.** The Name
  field rewrote the declaration and the declaration did not rewrite the Name
  field, so a rename typed where a programmer types one left the panel - and what
  is saved - on the old name.

- 🔔 **A trigger firing says which workflows it started.** The line carried a
  count, so working out what a message set off meant opening Executions and
  matching on the clock, and a firing that started one of three said nothing
  about the one. It names them, with their ids, and says why each of the others
  did not run.

- 💬 **The quick chat panel knows what the sandbox offers.** Its briefing listed
  every prohibition and never mentioned `orknux`, so asked how to count the
  messages in a Slack thread it answered `messages.length` - the length of the
  page that was fetched, which also counts the parent - instead of `replies`.

- ✅ **A validation line the interface could finish.** *Saved, and valid — the
  code compiles and the sandbox's parser ac* now reads **Saved and valid**.

- ⌨️ **The function editor no longer loses what you typed.** A save landing
  while somebody was mid-word put the stored version back over the top of it, so
  a rewritten declaration reverted to what it had been a second earlier - about
  one edit in two, with nothing on screen to say it had happened. The editor's
  loader now stops caring about an answer it no longer needs, so a reply to a
  request that has been overtaken is dropped rather than drawn.

- 💬 **A chat opened by its own address is about its own workspace.** The chat
  screen never asked which workspace the open conversation belonged to: it took
  whichever workspace the browser had last looked at, and the first one in the
  list when it had looked at none. So a chat reached from a link, a bookmark or
  a reload was drawn under somebody else's workspace - the agents offered in the
  picker, the models voice mode needs, where an attachment goes and every link
  out of the page, including one naming a stranger's agent as the one answering.
  Switching workspace from a chat still moves you, and now waits for the move to
  land: the list of conversations no longer flickers back to the workspace you
  just left.

- 📝 **Twelve editors and settings pages stopped losing what you typed.** The
  same fault #324 fixed in the function editor was everywhere a page fills its
  form from a load and never cancels that load: the answer arrives after you
  have started, puts the stored version back over the state behind the boxes,
  and nothing on screen says so - the fields still show what you typed, because
  it is the state that was replaced and the state is what Save sends. Three of
  them were reported separately. A model's **Context Window** could be typed,
  saved, and stored as empty. **Renaming the parameter a tool arrives with**
  reverted, and the save stored the signature the panel had been put back to. A
  provider's **Checked every few minutes** switch could be turned off and saved
  with nothing changing. Rather than wait for the fourth report the rest were
  looked for: providers, connections, objects, MCP servers, skills, memories,
  workflow settings, admin settings, certificate authorities and both workspace
  settings pages. It also fixes the quieter half - opening one record and then
  another no longer draws the first one's values under the second one's name.

## 0.9.5

### ✨ Added

- 🔌 **A local model server no longer answers every other call with "unexpected
  end of stream".** llama.cpp and most self-hosted servers close an idle
  connection after five seconds; the HTTP client held one for five minutes and
  wrote its next request into a socket the server had already closed. Chats,
  titles and provider checks all failed on it, and the second attempt worked,
  which made it look intermittent. Connections are now dropped before any
  server drops them.

- 🔌 **A provider is asked for its models where it actually keeps them.** The
  check behind "Test Connection" built its own address, and for an Azure
  endpoint written through to `/openai/v1` that came out one path too deep -
  so a provider that answered every message reported that it could not be
  reached, and the card sent you to check the one field that was right. The
  listing goes through the model SDK now, which knows where each of Azure's two
  surfaces keeps it; a server answering in a shape the SDK cannot read is still
  read the old way.

- 🧪 **A model becomes an agent in one press.** Beside every chat model on
  Models there is now a "Make an agent on this model" action: it creates an agent
  on that model, named after it, and takes you to its settings page. The agent is
  granted **nothing** — no tools, no skills, no MCP servers, no catalogues, no
  shell — because granting is a deliberate act; it is a bare agent to dress, and
  it is what makes "I have just added a model, does it work" a short path again.
  Pressing it twice makes a second agent with a number after the name rather than
  failing on the one that is taken.

- 🐙 **GitHub, as a plugin rather than as a connection type.**
  `plugins/github/github.js` guards a webhook trigger with GitHub's HMAC
  signature and names what arrived, so pull requests, review comments and
  pushes start workflows. Load it, accept `TEXT_ENCODING`, point its
  `webhookSecret` at one of the workspace's variables, and add the trigger's URL
  to the repository. Nothing about GitHub is in the server: a host that changes
  its signature scheme is a new version of that file, not a release.

- 💬 **A working task can be told something.** A box on its page takes a message
  while the agent is mid-turn, and the agent picks it up **between the tools it
  is running** — so a correction reaches it within seconds rather than at the end
  of a turn, and a report can become a table without the task being stopped and
  started again with a better prompt. A task cannot finish while something said
  to it is still unread: `task_done` with a message above it earns another turn
  instead of ending. Until it has been read the page says so, and a message that
  was never read — on a task that failed or was stopped — stays on the page
  saying that, rather than disappearing with the box.

- 💼 **Microsoft Teams, as a plugin** — `plugins/teams/teams.js`, loaded on the
  Plugins screen. A message in Teams starts a workflow by way of a Teams outgoing
  webhook pointed at a webhook trigger, with the plugin checking the signature
  Teams sends; a workflow answers with an HTTP request action against Graph. No
  new connection type, and nothing to upgrade the server for. Teams has no
  equivalent of Slack's socket, so the receiving half needs this installation to
  be reachable from Microsoft, and the Graph token lives in a workspace variable
  that has to be refreshed about hourly. The README has the setup.

- 🖼 **A task can draw.** Where the workspace has chosen a text-to-image model,
  an agent working a task is offered a tool that draws from a description, and
  every picture it drew is shown under the task's outcome — including on a task
  that ran out of turns before it finished. The picture opens larger when it is
  clicked.

- 🎨 **A chat agent can draw.** Ask for a diagram in the conversation and the
  agent draws one, where the workspace has chosen a text-to-image model. The
  picture is filed as an attachment on the chat and appears in the thread, so it
  is still there when the chat is reopened. A workspace with no image model
  chosen offers no such tool, and no agent is told it could have drawn.

- 🧹 **A task that was never picked up is picked up.** Something now looks every
  few minutes for tasks left sitting at Queued and hands them over again, so a
  hand-over lost to a restart at the wrong moment — or, on Temporal, to a
  workflow that started and could not run — no longer leaves a task nothing will
  ever look at. A task a worker already has is never handed over twice. How long
  a task may sit is a field on Admin → Settings for an installation carrying its
  own tasks, five minutes by default; one running Temporal takes it from
  `ORKNUX_TASK_SWEEP_MINUTES` and is shown no field.

- 🔕 **A provider can be told not to be checked on a timer.** The sweep asks
  every configured provider every few minutes so that "Connected" means today,
  which is right for a provider an installation pays for and wrong for the one
  somebody keeps configured against a box that is only sometimes running — a
  laptop's model server, an endpoint started for an afternoon. There it produced
  a failed row and a page of connection-refused in the log every five minutes
  about a state nobody thought was wrong. **Automatic checks** on the provider's
  own page turns that off; every provider that exists today has it on. It stops
  the timer and nothing else — Test Connection still runs, and so does every
  chat and task the provider serves.

- ⏱ **A task page can be told to catch up on a timer.** The page follows a task
  on a stream, so nothing here waits on a refresh — but a stream can stop
  without saying so, and from the reader's side that looks exactly like a model
  thinking for four minutes. The same interval control the Executions and Audit
  screens carry is now beside the word that says whether the stream is up, Off
  by default and sharing the one setting those screens share. A task that has
  finished is not offered it, having nothing left to change.

- ↩️ **A finished task can be told to carry on.** "Make the third stanza
  shorter" is not a new piece of work, it is this one continued — and the only
  thing that knows how is the agent that did it. The box on a task's page stays
  after it ends, reading **Carry on**: what is typed there sets the same task
  working again on the same session, so the agent has the poem it wrote, the
  pictures it drew and the files it read, and does not have to be told the whole
  job by somebody who just watched it be done. Starting a fresh task was the
  only route before, and a fresh task opens on nothing. The turn and time
  allowances are taken again from the settings as they stand and the counts
  start from zero, so a task that stopped *because* it ran out can still be
  asked for more; the outcome it wrote is cleared and the next one replaces it,
  with what it said still in the log.

### 🔧 Changed

- 🪵 **A provider that cannot be reached is one line in the log rather than a
  page of it.** The stack trace behind a connection refused was printed at WARN
  every time, twice per attempt since the listing tries the SDK and then a
  hand-built request — sixty frames of okhttp and Spring proxies for the
  ordinary answer that a box is switched off. The sentence is kept at WARN and
  the stack moves to DEBUG; what the check found is still written on the
  provider's own row, which is where somebody reads it.

- ⚠️ **A new chat or task can no longer be started on a bare model.** Both
  used to offer a choice between an agent and a model, and it was never a choice:
  a bare model is an agent with the tools, the skills, the grants, the memory and
  the system prompt taken off, and it was sitting beside them as though it were a
  peer. **An existing installation loses the ability to start a chat or a task on
  a bare model.** The Models half of the picker above a chat is gone and so are
  the two calls that moved a chat back onto one; the task form asks for an agent;
  and `startChat` and `startTask` refuse a model on their own. The chats and
  tasks that were started that way are untouched — they open, they render, they
  answer, and a chat can be handed to an agent whenever somebody wants it to be.
  What is new is a workspace with no agent at all: chat and tasks now say so and
  offer the way to add one, where before a bare model quietly filled the gap. A
  workspace nobody had chatted in used to open its first chat on a bare model
  whatever the interface offered; it now opens on the first agent that can answer.

- 🔌 **Custom is no longer a provider type; those providers are OpenAI now.** The
  type named who was at the other end where every other one names what the
  endpoint speaks, so it promised that any wire format would be handled and sent
  an OpenAI request every time — it branched on nothing anywhere in the server.
  **On upgrade** every Custom provider becomes an OpenAI provider with its
  endpoint, its key, its authentication and its models untouched, and the calls
  it makes are the ones it was already making. Google's OpenAI-compatible
  endpoint, a local server or a gateway is an **OpenAI** provider pointed at its
  own address, which is what it was doing under the old name. If you script
  against the API, `CUSTOM` is gone from `ProviderType`.

- 🏁 **A task started on an installation without Temporal now actually runs.**
  Every task started from the Tasks page or from an issue sat at Queued doing
  nothing until the server was restarted: the work was handed to a worker a
  moment before the task itself was written down, so the worker went looking for
  it and found nothing. Nothing is handed over now until the task is there to be
  read — which also covers an approval, an answer or a message, all of which
  reached a task the same way.

- 🖌 **The picture button is gone from the chat composer**, replaced by the
  agent's own drawing tool above. Asking for a picture is now something said in
  the conversation rather than a mode the composer is switched into and the
  description retyped in. Pictures drawn before it went are untouched: they are
  attachments with a line in the thread, and they still show. A chat on a bare
  model rather than an agent can no longer draw at all — a bare model is offered
  no tools.

- 📨 **A webhook run is handed the request's headers**, under `webhook`, beside
  what the body brought — because several senders say which event a delivery is
  in a header and not in the JSON, and a workflow given only the body could not
  tell one apart from another. The body still wins where both name a field, and
  the headers HTTP has names for carrying a credential are left out of the row,
  so nothing changes for a workflow already written against a webhook.

- ⏱ **A shell command is no longer stopped after a minute, and its output no
  longer loses the end.** The command timeout ships at ten minutes and the kept
  output at 256 KiB, and both can be set per machine on Admin → Shell, where
  leaving a box empty means the installation's own default. Output over the
  allowance keeps **both ends** now rather than the first bytes only, with a line
  between them saying how much went — so a build that fails after a long
  download shows the error rather than the download. An installation that was
  relying on the old minute will find commands running longer before they are
  stopped.

- 🔒 **A credential on a shell command line is no longer audited in the clear.**
  A password in a git remote, a `curl -u`, an `Authorization` header, a
  `--token=` or an exported `…_TOKEN` is replaced by `***` before the row is
  written — rows written before this are left as they are, and any credential
  already in them should be treated as disclosed.

- 🔒 **A credential in a tool call is no longer kept in the session
  transcript.** What an agent passed a tool is redacted the same way an audit
  line is, so a password in a `git push` URL is `***` on the chat and task
  pages and in the table behind them; what a tool *returned* is stripped only of
  the things that are a credential on sight — GitHub, Slack, AWS and similar
  tokens, and private keys — because replacing every `password` and `--token` in
  a build log would cost the agent the output it works from. A secret in command
  output with no recognisable shape is still stored, and rows written before
  this are left as they are.

- 🔒 **A chat watched live now shows the same redacted lookup a reload does.**
  The stored copy of a tool call was stripped of its credentials and the frames
  streamed to the chat window were not, so one `git push` read `alice:***@host`
  after a reload and `alice:s3cr3t@host` while it was running; both are now the
  one redacted string, under the same two strengths, and the agent goes on being
  handed the command as it was written.

- 💬 **What an agent says on its way to a lookup is kept.** A model may answer
  with a message and tool calls in the same reply — "let me read the skill
  first" — and that message was thrown away: off the task and chat pages, and
  gone from the agent's own memory by its next turn, so a task whose progress
  was reported that way lost the only copy of it. It is now written into the
  session above the calls it came with, under the agent's name. A round that
  said nothing writes nothing, which is nearly all of them.

- 🔌 **An Anthropic model no longer refuses a turn that put two of a role
  together.** That API takes its messages strictly alternating, and a round that
  called several tools threaded a result back per message — so the request was
  refused outright and the agent got a provider error rather than an answer.
  Consecutive turns are now joined into one message, as separate parts, when the
  Anthropic request is built; every other provider is sent exactly what it was
  sent before.

- 🧠 **A task's thinking closes when the model starts answering**, rather than
  staying open until the turn ends — a long answer no longer leaves the block
  counting up with the reasoning stopped mid-sentence.

- 🛑 **Interrupting a chat now stops the model, rather than only stopping
  listening to it.** Pressing the big circle in voice mode put the panel back to
  Listening and left the request exactly where it was: the model went on writing
  an answer nobody would ever hear, every word of it was charged for, and the
  next thing said raced a turn that had never ended. The interruption now aborts
  the request, and the server hangs up on the provider when the reader goes —
  which it could not previously notice at all while the model was thinking,
  because nothing was being written to find out on. The composer has a **Stop**
  beside the send button that does the same thing for a typed turn. An answer
  that was stopped is not written to the history: the chat keeps the question and
  no answer, rather than half a sentence attributed to the model.

## 0.9.4

### ✨ Added

- 🤖 **Tasks: an agent given a problem, working at it until it is done.** Its own
  section, its own page, and a log that fills in as the model works — what it is
  thinking, what it called, what came back.
- 🚀 **Start by AI on an issue**, which hands the issue's own agent the title, the
  kind, the labels, the description and the thread, picks the issue up, and says
  so in the thread with a link to the task.
- ❓ **A task can stop and ask** — a question, or permission for a capability —
  and waits for an answer rather than guessing.
- 🎛 **A workspace decides how many turns a task may take.** Empty means the
  installation's own number.
- 🏷 **Issue types, decided per workspace**, rather than a fixed list.
- 💬 **Slack triggers on a message and on a reply to one of our own bots** —
  a reply is matched by the author of the thread it hangs under.
- 📦 **A library can be installed from npm**, fetched once into the database and
  served from there; CommonJS packages included.
- ▶ **A function can be test-run from its editor**, down the path a workflow runs
  it on, with a field per parameter — and the workspace's variables can be given
  by hand for the run.
- 🔍 **Where a component is used, asked in one place** — every function, tool,
  skill, agent, action and condition says what depends on it before you remove it.
- 🎨 **A fourth kind of model, one that draws**, and a picture button in the chat.
- 🇵🇱 **Polish**, chosen per person — including what the server refuses and why.
- 💰 **What a chat has spent**, as a running total kept on the chat itself.
- 🧠 **What the model thought before it answered**, in a chat and on a task,
  arriving while it is being thought rather than after.
- 🗑 **A comment can be taken off an issue**, and off everywhere it was copied to.
- 📄 **An action is edited on a page of its own**, the way a condition is.
- 🔔 **A bell that rings for a task**, and news about one.
- 🧭 **The top bar remembers where you have been.**

### 🔧 Changed

- 📡 **A Slack trigger belongs to the app, not to one connection row.** One app
  opens one socket per row and Slack delivers each event to exactly one of them,
  so a trigger bound to a single row fired on a fraction of what it was set up
  for. Every row of that app now hears it — *including rows in other workspaces*,
  each still answering for its own token and its own scopes.
- 🛡 **One trigger failing no longer stops the others** that were waiting on the
  same event.
- 🔑 **A bot token that gains a scope is noticed at once**, rather than after ten
  minutes of the old answer.
- 🧰 **A function's wiring is a page of its own**, off the editor's column.
- ⌨ **A Slack connection trigger needs the event subscribed in the Slack app**,
  not only the scope granted — the manual and the Action picker now say which
  events and where.


### 🐛 Fixed

- 📜 **A chat opens on its newest turn** rather than at the top of the thread.
- ⏳ **A task's turn streams.** It was one blocking call per round, so nothing
  reached the page between one turn and the next.
- 🧵 **A page joining mid-thought is told the rest of it**, instead of watching a
  line that never finishes.
- 👯 **A line on a task's page is drawn once**, not twice.
- 🏁 **A task's stream drains before it says it has ended**, so nothing is lost
  at the last frame.
- ⚙ **A task's worker is given the activity its workflow calls** — Tasks did not
  run at all without it.
- 📝 **Switching workspace while filing an issue keeps you on the form**, rather
  than dropping you on the next workspace's issue list.
- 🔇 **A reply trigger says once that something reached it** and was not what it
  asked for, so silence can be told from nothing arriving.
- 🖼 **The Test Run window no longer flashes its own explanation** as it opens.

## 0.9.3

### ✨ Added

- 🔓 **Authentication can be turned off**, `ORKNUX_AUTH_METHOD=NONE`, for an
  installation already behind a gate of its own — every request then administers
  it, and the interface says so on every page.
- ☸ **Orknux runs on Kubernetes from a manifest kept in this repository.**
  `deploy/kubernetes/orknux.yaml` is `deploy/compose.yaml`'s five services
  written as Kubernetes objects, with a README for what differs.
- 🔑 **Every stored credential can reference a workspace secret**, per field, so
  a connection can hold one token and reference another.
- 🧩 **A function or a tool can call another function**, declared in the editor
  and resolved by the host rather than by the sandbox.
- 📚 **Libraries: JavaScript an installation loads once and its scripts import**,
  administered centrally and refusing removal while something depends on it.
- 🔒 **A plugin says which JavaScript it needs, and loading it asks you to
  agree.** Five named builtins; there is no name for a file, a socket or a Java
  class, so none can be asked for.
- ⏻ **A trigger can be switched on and off from the two screens that define
  one**, not only from the list.
- 🎙 **Voice mode keeps listening while it is thinking and while it is talking**,
  and holds what you said until the turn comes round.
- ⌨ **You can type as well as speak in voice mode**, and Send queues rather than
  drops while the model is busy.
- 🔊 **Where an answer is cut for the speech model is a workspace setting** —
  None, Sentence or Paragraph, on the Voice card.
- 🔁 **A chat's last answer can be asked for again**, and the one it replaces is
  kept as a take you can step back to.
- 📏 **A model's context window can be set** on the model's own page, which is
  the screen the refusal about it already named.

### 🔧 Changed

- 🗣 **An answer read aloud is the answer as it is drawn**, not the markdown
  behind it; a code block is announced rather than read.
- ⏩ **Reading an answer aloud starts on its first sentences** instead of waiting
  for the whole answer to be synthesised.
- 🔒 **A plugin no longer gets `console` or `Intl` for free.** GraalJS turns both
  on by default; a plugin that uses them must now declare them and be re-loaded.
- 🤖 **The picker above a chat offers agents before models.**
- 💬 **Switching workspace while in a chat leaves you in the chat**, rather than
  sending you to the Flow section.

- ✂ **The Create Trigger dialog dropped the sentence explaining what a trigger
  is**, above a form whose first field is called Trigger Name.
- 🏷 **A trigger of the connection kind is called Connection**, not Incoming
  Connection; there is no outgoing one to tell it apart from.
- 🔗 **The node panel opens a definition by the same mark every other form
  uses**, rather than by the words "Open definition".


### 🐛 Fixed

- 🔑 **A function reached through `imports` is handed its own workspace
  variables.** It read them as `undefined` - a wrong answer rather than a
  failure - while the editor promised the sandbox would supply them.
- ⏳ **The editor knows `imports.f(...)` gives back a promise.** It was annotated
  as the bare return type, so a call without `await` type-checked and then
  handed back a promise at run time.
- 📚 **A library whose export is a class instance lists what it offers.** Only
  its own fields were read, so a bundle keeping its API on a prototype showed
  its internals and none of its methods. Running one was never affected.
- 🕸 **A run's graph drawn as boxes with nothing between them.** Every rebuild
  threw away the handle positions every line is drawn from.
- 🎙 **Voice mode no longer says it is speaking before anything has been
  spoken**; the caption follows the audio.
- ⏳ **A conversation held by voice says the model is working**, in the
  transcript and not only in the voice panel.
- 🔗 **An agent's settings point at everything they name** — the model, the
  catalogs, the tools and the MCP servers, in both frames.
- 💾 **The trigger settings page can be saved more than once per visit.** Save
  stayed disabled after the first press until the page was reloaded.

## 0.9.2

### ✨ Added

- 🎚 **A workspace decides when voice mode has heard enough.** Three settings on
  a Voice card: how long a pause ends your turn, how far above the room's own
  noise a sound must stand, and how long an open microphone stays open.
- 🔑 **A model provider's key can be a reference to a workspace secret.**
  **Value** or **Reference** beside the field itself, held by id, so renaming
  the variable or moving it disturbs nothing.
- 💬 **A Slack action's target can be picked from what the connection can see,
  and is judged when it is typed.** Users and channels filtered as you type, in
  both places a target is set, and still free text.
- ⌨ **Publishing a workflow has a keystroke.** Ctrl+Enter, rebindable in
  Preferences, refusing exactly where the button refuses.


### 🐛 Fixed

- 🎙 **Voice mode stops when you have finished, not when you go quiet.** The
  threshold is measured from the room now, the 1.2-second pause is 2.5, and the
  thirty-second cap is ten minutes.
- 🏷 **A Slack action's target no longer asks which kind it is.** Nothing read it
  when sending - and removing it turned up that `@alice` reached nobody, before
  this change as much as after.
- 🦙 **A provider of type Ollama is spoken to in Ollama's dialect.** It was asked
  for `/models`, which Ollama does not serve, so a correct address answered *"No
  model list - check the endpoint"*.
- 📇 **Somebody who signs in through the directory is written down again.** The
  event that puts an external user on the Users page was never published for the
  directory door.
- 🗄 **Monitoring names the database the installation actually stores in.** It
  said Postgres to everybody, including every `orknux-one`, which stores in
  SQLite.
- 📝 **A new issue is written on a blank form.** Opening Create issue from an
  issue carried that issue's title, description and labels into it.
- ✍ **Switching workspace no longer throws away a half-written issue.** It still
  leaves, but it asks, and offers to file the issue where it was written.
- 🕸 **A run's graph is drawn even when its size arrives a moment late.** Nodes
  declare their size now, rather than being drawn invisible until something took
  a fresh measurement.
- 🧾 **An audit feed written in one moment comes back in one order.** Both audit
  queries sorted on the timestamp alone.

## 0.9.1

### ✨ Added

- 🧠 **A workspace sets what its agents default to.** The same memory share
  slider on an **Agents** card, used by every agent that sets none of its own.
- ⏰ **A cron expression says what it does, under the field it is typed in.** It
  follows what is typed rather than what was saved, and one that can never come
  round says so in those words.
- 🧠 **How much conversation an agent carries is now a setting, and it is one
  number.** A **Session Memory** share of the model's context window replaces
  five constants in the source; an agent that sets nothing carries what it did.
- 📖 **A picture in the manual opens at the size it was taken.** Clicking one
  opens it over the page, with Escape, click-away and the focus kept inside.
- 🔍 **"Go to" offers things to do, as well as everywhere to go.** Create issue,
  function and condition, marked with a plus, in a box now called **Quick
  actions**.
- 🕸 **The lines in a workflow point where the run goes.** An edge a run travels
  ends in an arrowhead at the target, red on the failure branch; the dashed
  dependency lines deliberately keep none.
- 🤖 **An agent can put a name on an issue.** `orknux_update_issue` takes an
  `assignee` by the name somebody would say, `"nobody"` hands it back, and a
  name matching nobody is refused rather than ignored.

### 🔧 Changed

- 🧰 **Removing an MCP server now takes the grant off the agents that held it.**
  It used to leave the name behind, so registering that name again handed every
  agent still holding the grant whatever now answered at the new address.


### 🐛 Fixed

- 💬 **The text in the chat composer sits in the middle of its box.** The row
  aligned its contents to the floor, which put the whole difference between a
  line of text and a 32px button above the text and none of it below.
- 🕸 **The control in a node's corner wears a rotate arrow, and no longer crowds
  the node.** It was the two-arrow glyph that means refresh everywhere else, and
  it sat inside the corner among the resize handles.
- 🧪 **CI runs both databases now, side by side.** The build tested one engine,
  and the untested one is what `orknux-one` ships with; both legs run in parallel
  and both must pass before an image is built.
- 💬 **An installation with chat turned off stops offering a chat's settings.**
  The workspace's Chat card did not honour the switch; the Quick Chat model stays,
  in a card of its own.
- 📖 **A screenshot in the manual is no longer dimmed in the light theme.** The
  rule that darkens icon files was catching every picture in the documentation.
- 🗄 **An agent's tools work in a chat on SQLite.** Every tool call came back as
  `Unable to commit against JDBC Connection`; the chat now writes what was said,
  asks the model outside any transaction of its own, and writes the answer after.
- 🧰 **Renaming an MCP server carries the grants with it.** They are held by
  name, so a rename left every agent holding a grant that matched nothing and was
  dropped in silence.
- ⏰ **A cron of seconds is now a schedule this actually keeps.** The tick ran
  once a minute; it now runs on `ORKNUX_SCHEDULER_TICK_INTERVAL` and starts every
  occurrence that came due, with catching up bounded to a minute.
- ⏰ **A schedule that can never come round is refused when it is saved.**
  `0 0 30 2 *` is well-formed, saved, and was skipped on every tick for ever.
- ⌨ **Shift + Enter grows the message box, and it grows all the way to the top.**
  The two-hundred-pixel cap is measured rather than chosen now: the composer
  takes what the conversation above it can spare.
- 💬 **The send button no longer says "Sending" once the message has been sent.**
  It reads *Waiting…* and then *Answering…*, off the same condition the
  conversation's own row uses.
- 💬 **The chat selector is no longer cropped, and links to what it names.** A
  `max-width` beat its `width`, so a panel meant to be 560 pixels wide drew its
  tabs outside a ninety-pixel box; it opens leftwards now.
- 🤖 **The status that says somebody has started is no longer hidden from the
  agents.** `orknux_set_issue_status` accepted `IN_PROGRESS` all along and
  described itself as taking two values.
- 🧾 **An issue somebody picked up is no longer audited as reopened.** Both doors
  wrote two answers to a question with three; the wording lives beside the enum
  now, decided once for all three.
- 🧠 **An agent no longer answers a later question out of its own summary of a
  lookup.** A call and what it returned are one line of the session now, with a
  budget of their own, and a chat with an agent keeps a session to hold them.
- 📝 **The issue tools no longer answer about the first two hundred issues as
  though it were the tracker.** `orknux_issue_labels` counted a page rather than
  the tracker, and `labels` and `assignee` filtered after fetching one.

## 0.9.0

### ✨ Added

- 🔁 **A node's retry policy is a policy, not a checkbox.** Attempts and a single
  wait with a "double it" tick have become attempts, an initial wait, a
  multiplier, a ceiling, jitter and a total budget; a graph you already have does
  exactly what it did.
- 🌐 **An HTTP action's headers are built as rows, and a value may name a
  variable.** They were a JSON blob typed by hand, so a bearer token was pasted
  in as a literal, stored unencrypted, into a field that is not a credential
  field.
- 🎨 **Three times as many icons to label a node with**, 94 to 291, chosen by
  what the nodes in this product actually reach - tickets, source control,
  infrastructure, storage, security, money, documents, logistics.
- 📋 **The workflow list can be sorted, and shows as many rows as you ask for.**
  Name, last run or switched on, in either direction, ordered by the server, with
  the order kept in the address.
- 🤖 **An agent's definition opens beside the graph** rather than instead of it,
  the way every other kind already did.
- 💾 **The four editors ask before unsaved work is walked away from.** Function,
  tool, object and skill, and only where there is a change to lose.
- 🧾 **Creating and closing an issue is written to the audit log** whichever door
  it came through; the tools an agent uses recorded nothing.
- 🛟 **A node can be told what to do when it fails.** A retry policy and a second
  way out, drawn as a red **If fails** line beside the green one - and every
  attempt is another billed call.
- 🔍 **The chat shows the lookups an agent made**, not only the words it said.
  What the model is sent is unchanged.
- 💬 **A turn carried into a chat says who said it**, which matters once a
  session holds both an agent's turns and a person's.
- 🕸 **Turning a node is offered on the node**, above the selected one beside its
  resize handles.
- 🔗 **The object a function parameter names is one link away**, beside the
  selector.
- 🕰 **Functions, tools, skills and agents keep what they were.** Every save keeps
  the version it replaced, with a **History** panel that puts one back; nothing
  from before the upgrade is recovered.
- ♻ **A workflow's publications are kept, and one can be put back into service.**
  They used to be one row per workflow, overwritten on every Publish; restoring
  leaves the draft alone, and variables are deliberately not versioned.
- ⏳ **How long that history is kept is an Admin setting**, fourteen days by
  default (`ORKNUX_REVISION_RETENTION_DAYS`).
- 🔑 **A Slack connection's app-level token can be read back.** It could be typed
  and never seen again.

### 🔧 Changed

- 🔌 **Google AI is no longer a provider type; use Custom.** It never worked;
  stored providers become Custom with their endpoint and key untouched, and
  `GOOGLE_AI` is gone from `ProviderType`.
- 🧭 **The Ollama endpoint hint points at `/v1`.** The form suggested
  `http://localhost:11434`, and anyone who took the hint at its word got a 404.
- 🧩 **There is one Slack connection type, not two.** Outgoing only and Socket
  Mode were one integration under two names; connections carry across, and
  `SLACK_SOCKET_MODE` is gone from `ConnectionType`.
- 🛑 **Deleting an issue asks first.** It used to delete on the click that
  reached it.
- ⏱ **The loader waits three seconds before it appears**, everywhere it is used.
  It was five, which no screen ever reached.
- ✏ **A line in the workflow editor takes as many bend points as you put on it.**
  Double-click the line to add one, double-click a point or press Delete to take
  it off; arrangements already made are read and written unchanged.
- 🚫 **Deleting something that is still in use is refused, and says what is using
  it.** Actions, agents, conditions, triggers, tools, skill catalogs and memory
  catalogs; objects are the deliberate exception.
- 🏷 **Toggling a tool's or a skill's Active badge no longer discards the draft.**
  It applied the whole stored copy over the form.
- 🪝 **"Webhook" no longer names two opposite things.** A trigger of that kind is
  incoming; the outgoing connection kind is now **HTTP**, with existing
  connections carried across.
- 🧹 **Jira and GitHub are no longer offered as connection kinds.** Nothing
  implemented either; both become HTTP connections, which is what they were.
- 👁 **A secret is revealed by the same control everywhere.** Every one is now the
  eye, it toggles, and it says which state it is in.
- 📖 **The readmes name the other three addresses** the site answers to.


### 🐛 Fixed

- 🔍 **The magnifier above a conversation searches the conversation.** It searched
  the list of chat titles, which is the sidebar's question.
- 🔢 **The footer says which version of Orknux this is.** It named the product,
  the copyright holder, the licence and the source, and not the one thing anybody
  is asked for first.
- 🗑 **Deleting a chat asks first.** The trash button removed the chat and every
  message in it on one press, with nothing said.
- 🔦 **The chat's search button searches.** It used to focus a hidden read-only
  input that existed only to be focused.
- 🖱 **The whole message box takes a click.** Only the narrow line of text did, so
  a press on the padding went nowhere.
- 📐 **The chat's title bar is one row.** The model or agent answering sat in a
  bar of its own below the title, carrying one word.
- 👆 **Every icon control in the product answers the pointer**, not only the ones
  on the four pages this was first noticed on.
- 📋 **The Add menu in the workflow editor keeps the two LLM kinds together.** Its
  order came from the order somebody had declared the labels in.
- 💡 **The small square at the end of a row lights up under the pointer, and does
  it the same way on every page.** It had been declared sixteen times in sixteen
  stylesheets, four ways.
- ❓ **A dialog explains itself behind the (?) beside its title**, rather than in
  a paragraph above the form.
- ⌨ **Typing quickly in a code editor no longer scrambles what you typed.** The
  editor wrote stale text back into the document a keystroke later, and what was
  saved was the scrambled text.
- 💾 **An editor no longer asks about unsaved work on a function nobody touched.**
  The guard fired by counting renders and the rewrite happened on a later one; it
  is asked by value now.
- 🔤 **The workflow list's first column no longer says "Template name"** on a list
  of workflows.
- ✏ **A line in the workflow editor accepts extra bend points even when it
  carries a label.** The label sat on the first point as its only handle,
  covering the part of the line you would aim at.
- 〰 **The line from a session node is drawn as a dependency**, dashed, like every
  other line that says "this uses that" rather than "this runs next".
- ✖ **The editor's side panel can be closed from its top-right corner.** The only
  way out was at the bottom, past the whole form.
- 🗄 **A workspace can be deleted on SQLite, which is what the one-container image
  runs.** Any workspace holding an action that calls a function could not be
  deleted at all; Postgres was never affected.
- 🖌 **Twenty-seven backgrounds across the interface were painted with a colour
  that does not exist.** They were transparent, showing whatever happened to be
  behind them.
- 📡 **A list that could not be fetched no longer says the workspace is empty.**
  Pickers and grant lists turned a failed request into "there are none yet".
- 🖼 **Pictures sent to an Anthropic model now arrive.** They did not: a turn
  carrying a screenshot reached the model as words alone, and one that genuinely
  cannot be carried now fails naming the format.
- 🚢 **The one-container image works on whatever port you publish it on.** nginx
  forwarded the Host header with the port removed, so every ordinary call was
  treated as cross-origin and refused.
- 🛡 **The proxy rules now cover the calls that were going round them.** A host
  was resolved here before the rules were consulted, and OIDC sign-in and mail
  went round them too; LDAP still cannot be routed, and the page says so.
- 🧵 **A chat turn no longer disappears because a tool call failed.** The tracker
  tools ran inside the chat's transaction; they open one of their own now, so a
  tool call that succeeded is kept even if the turn is not.
- ✂ **An issue title too long for the tracker is refused in words.** A model now
  hears which field was too long and what the limit is - 200 characters for a
  title, 60 for a label.
- ⏰ **One unpublished workflow stopped every scheduled trigger.** The round that
  fires due triggers ran in one transaction, so a draft rolled back every
  trigger's run and its "last fired"; each fires in its own now.
- 🔒 **Slack went round the proxy rules entirely.** Its SDK's own HTTP client and
  websocket stack dialled out directly; an `HTTPS_PROXY` in the environment no
  longer reaches Slack, so write it as a rule.
- 🩺 **The diagnostics page could not say anything on SQLite** - every check
  answered with an error, because one query asked for a table SQLite does not
  have and was the one part not wrapped in a catch.
- 🩺 **The stored-secrets check could never fail.** It compared a decryption
  against itself, so it reported everything readable whatever the truth was.
- ⛔ **An agent's failures were retried three times by the platform underneath
  it**, including the ones that could only fail the same way.
- 📐 **The foot of the preferences page fell outside what scrolled** when the
  frame was held to the window, taking the last card's clearance with it.
- 👤 **Choosing "No one" for an issue's assignee** now clears it.
- 🧰 **A condition, an action and a webhook can call a plugin's function.** The
  pickers offered them and the save refused them.
- 📂 **Runs of a workflow you removed can be found, and no longer offer a link
  into an error.** The Workflow filter is built from the workflows the runs name,
  with removed ones marked **(removed)**.

## 0.8.0

### ✨ Added

- 📤 **A whole component travels, not only the self-contained ones.** Agents,
  workflows, actions and triggers join the five kinds that could already be
  exported and imported, and what a component points at comes with it.
- 🧠 **An LLM session: a conversation that outlives the run that started it.** An
  agent node given a session key records its turn against it, two runs computing
  the same key share one history, and a session can be continued in chat.
- 🔑 **What cannot travel is asked for on arrival.** A model, a connection and an
  MCP server sit beside a credential, so the import plan reports each one it
  cannot satisfy and asks which row is meant rather than guessing.
- 🔌 **Nothing arrives switched on.** A trigger is created disabled, a workflow
  arrives as a draft, and an agent granted shell or Orknux access says so in the
  plan before anything is written.
- 🔗 **An issue can be linked to another** - relates to, blocks, duplicates -
  showing on both ends, recorded in both histories, and being blocked is news.
- 🗂 **A field of an object can say what it means**, and the sentence reaches the
  model as well as the reader.
- 📊 **A Prometheus endpoint**, at `/actuator/prometheus`, carrying the JVM's own
  measures and three counters worth alerting on: runs started, finished, failed.


### 🐛 Fixed

- 📐 **A page that is still reading says so.** Fifteen settings and editor screens
  drew a whole blank form while the record was still on its way, and anything
  typed into one was overwritten when the real values landed.
- 📜 **A workspace script that ran out of memory is told that, rather than being
  told it ran too many statements.** The two arrive as the same flag and mean
  opposite things to whoever has to fix the script.
- 🧰 **An action or a webhook may call a function a plugin declared.** Both
  refused a choice their own picker had just offered.
- 🎙 **Interrupting voice mode no longer silences it for the rest of the
  session.** Cutting in stopped that sentence and every one after it, with
  nothing said.
- 🖥 **A shell's account is optional, the way it is at `ssh`.** Leaving it out
  means the account the server runs as, and the Shell page names which.
- 🚢 **The all-in-one image stops offering single sign-on it does not run.** It
  claimed LDAP, so it advertised a directory that was never there and reported
  itself degraded for failing to reach one.
- 📜 **A script that threw is not run twice more to watch it throw again.** Every
  script failure was retryable, so a runaway burned its whole budget three times
  over.
- 🔒 **The script sandbox denies the one thing `HostAccess.NONE` leaves open.** It
  still permitted mutable target mappings; no exploit was found.
- 📡 **A workspace that cannot be read says why.** Its settings page kept the
  message inside a form that a failed load never reached.

## 0.7.0

### ✨ Added

- 🧭 **The top bar carries four sections** - AI, Workflow, Workspace and Chat -
  each with its own menu, rather than one Workspace section holding nineteen
  pages. No page changed address.
- 📧 **Issue news is sent by email as well as shown in the bell**, to anybody
  whose account has an address, with a switch in Preferences for turning it off.
- 📤 **Templates: a component published once, for every workspace to take.** An
  Admin page holds exported components and every catalogue page gains **Use
  template**; publishing is an administrator's, using one is anybody's, and a
  template holds a copy and follows nothing.
- 📧 **The tracker can write to you.** The same news from the same desk, sending
  only where `ORKNUX_MAIL_HOST` and `ORKNUX_MAIL_FROM` are set, with the subject
  naming who did what to which issue and never a word of what was written.
- 🔐 **A role can now administer one workspace without administering the
  installation.** An *Administers* tick beside a role on the workspace's settings
  form; nothing installation-wide comes with it.
- 🚢 **`orknux/orknux-one`: the whole thing in one container.** The interface, the
  server and a SQLite file under `/var/lib/orknux`; not a deployment, and its
  Docker Hub page says why rather than leaving it to be discovered.
- 🤖 **The assistant can read and rewrite a workspace tool.** There was no
  tool-reading tool at all, so on a tool's address it looked for a function with
  that id and listed the functions.
- ✏ **A condition is edited on a page of its own**, at `/conditions/new` and
  `/conditions/<id>`, rather than in a modal.
- 📝 **An issue has a History tab**, holding what has happened to it with changes
  made through the MCP tools in the same list; a label changing and an issue
  changing hands were recorded nowhere before.
- 🕸 **A node can be duplicated in the workflow editor**, with `Ctrl+D`, carrying
  its definition, icon and facing and a deep copy of its mappings; edges are not
  copied.
- 🕸 **An edge can be dragged by either end onto another handle.** Reconnecting,
  not bending - dropping onto nothing snaps back, and onto existing wiring is
  refused.
- 🕸 **Open definition opens in the editor's left panel** for triggers, actions
  and conditions, rather than leaving the graph you were editing.
- 🧭 **The browser tab says what is open** - the workflow, the issue, the agent -
  with the product name last.
- 🔗 **A link from a function's external parameters to the workspace's
  variables**, which the hint there described without offering.
- 🔔 **An issue being opened is news.** Filing one told the assignee and nobody
  else, so a finding filed with nobody named wrote into an empty room.

### 🔧 Changed

- 🧭 **The top bar carries the workspace selector, Docs and Admin**, on the right
  beside the account; the selector is on more screens than it was, not fewer.
- 🎨 **Every select is drawn by this application rather than by the operating
  system.** A transparent control is what makes a white menu open over a dark
  page.
- 📐 **The menu's collapse control sits on its first row**, at the column's edge,
  instead of down in the attribution strip below the fold on a laptop screen.
- 🔒 **A workspace id you cannot see now reads as one that does not exist.** The
  last of what 0.5.0 closed; the cost is real, since a mistyped id now reads as
  absent rather than as somebody else's.
- 🎙 **Voice mode moved into the message composer**, beside the microphone, drawn
  as a waveform rather than a speaker.
- 🧭 **Switching workspace keeps your place where that means anything.** A list
  page stays a list page; a page about one particular thing falls back to its
  list.
- 🔗 **The Orknux logo goes to orknux.ai**, in a new tab. It led nowhere before.
- 🖱 **Clicking a model provider row opens it**, rather than only the settings
  icon; the models on that page open the same way.
- 🗂 **A new variable stays where it was added** until the page is opened again,
  rather than sorting itself away from under the cursor.
- 📖 **The Docker Hub description is published by CI**, from `DOCKERHUB.md`, and
  the build fails if the file passes the 25,000 bytes Docker Hub accepts.


### 🐛 Fixed

- 🎙 **Voice mode releases the microphone on every way out.** It held one open
  stream per entry, and the composer's own button only ever released on stop.
- 💬 **The chat's composer sits at the bottom of the frame again.** The room every
  page was given for the floating assistant launcher was room the one page whose
  last element touches the bottom did not want.
- 📐 **The two collapse controls are the same control.** They collapsed by
  different gestures, with different icons, and the catalogue column was 80
  pixels shorter than the menu.
- 📐 **The last button on a page is no longer under the floating assistant
  launcher.** On a settings page that is the Danger Zone's delete button, which
  it overlapped by 31 by 19 pixels.
- 🔐 **The Admin button is offered only to administrators.** The flag that decides
  defaulted to on, and eleven pages never set it.
- 📐 **The preferences page could not reach its own end.** 611 pixels of it were
  unreachable at 900 tall, so every shortcut below Turn Node could not be seen or
  rebound.
- 🕸 **The trigger picker's list was clipped to 68 pixels** in a 240 pixel field,
  cutting option names to `Se` and `Sla`.
- 🤖 **Accepting a suggested function change dropped half of it.** The accept sent
  only the source, so a new parameter in the declaration was lost and the save
  was refused; the parameter list is read from the code being accepted now.
- 🗂 **A variable created while a page was open is now offered by it**, rather
  than after a reload.
- 🕸 **The node panel could not be scrolled.** A dialog is `height: fit-content`
  in the browser's own stylesheet, which over-constrained a panel that sets both
  top and bottom.

## 0.6.0

### ✨ Added

- 🗄 **Orknux runs on SQLite**, as well as Postgres, decided by `ORKNUX_DB_URL`
  and nothing else - no second container and a backup that is one file. Postgres
  is still what a deployment should use, and the README lists what differs.
- 🖥 **An agent can run commands on a machine.** An Admin → Shell page holds SSH
  targets; a granted agent opens a session, gets a working directory of its own
  and loses it on close, and what contains this is the machine rather than
  anything in the application.
- 🛡 **One address can be reached through a proxy without sending everything
  through it.** An Admin → Networking page holds ordered rules matched against
  the request URL, covering every outbound call except mail.
- 🔐 **An installation can be entered without a directory.**
  `ORKNUX_BOOTSTRAP_ADMIN_USERNAME` and `ORKNUX_BOOTSTRAP_ADMIN_PASSWORD` create
  one internal administrator at startup; it only ever creates, and a password in
  a variable is a way in to be undone rather than a credential to keep.

### 🔧 Changed

- 🗄 **The migrations moved into a directory per database**, `db/migration/postgresql`
  with the SQLite baseline alongside. Nothing changes for an existing
  installation; it matters to anyone writing one, since a schema change is now
  written twice.
- 🔒 **An id that is not yours reads as one that is not real, whether you read it
  or change it.** Sixty-five mutations now throw exactly what the absent case
  threw, so a client that treated the refusal as "ask an administrator" will see
  "not found" instead.


### 🐛 Fixed

- 🔒 **The Entra ID token endpoint is checked before the client secret is posted
  to it.** It was the last outbound call not asked where it was going, and it is
  a POST carrying the application's client secret.

## 0.5.0

### ✨ Added

- 📝 **An issue can be moved to another workspace**, administrators only, taking
  its comments, labels, links, observers and files but not its number - so the
  old address stops working, and the move is written into the issue, both
  workspaces' activity and everybody following it.
- 🔔 **Observers on an issue**, below its labels: anybody in a workspace can watch
  one in a press, an administrator can put somebody else on the list, and a model
  cannot observe because it has nowhere to read its news.
- 🤖 **`orknux_open_issue` takes observers**, so an assistant can put a finding in
  front of somebody without assigning them the work.
- 📧 **Forgotten passwords can be reset by mail.** A link that works once, stops
  after an hour and signs the account out everywhere; internal accounts only, and
  it needs `ORKNUX_MAIL_HOST`, `ORKNUX_MAIL_FROM` and `ORKNUX_BASE_URL`.
- 🔗 **Links can be added while an issue is being written**, rather than only
  after it exists.
- 📋 **Sorting a list of issues by last comment**, which is not the same as by
  last change: closing, relabelling and assigning all move the change time.
- 👤 **An address on a user**, taken from the directory or the OIDC provider at
  sign-in and refreshed from there until somebody types their own.
- ▶ **A run says which run it was started from**, for both kinds of re-run, and
  links back to it.
- ▶ **Run, in the workflow editor**, which starts the graph in front of you and
  takes you to the run it made; it uses the draft, deliberately.

### 🔧 Changed

- ▶ **A workflow switched off now stays off.** Nothing that starts a run ever read
  the switch, so on upgrade a workflow left off some time ago and quietly running
  anyway will stop the moment this is installed.
- 🔐 **An OIDC bearer token is now checked against who it was issued for, and this
  one can lock people out.** Only the issuer was checked; a token must now name
  this installation in `aud`, or `ORKNUX_OIDC_AUDIENCES` must say what the tokens
  actually carry.


### 🐛 Fixed

- 🔔 **Waiting for tracker news no longer costs a thread.** `orknux_news` sat on
  the request thread for up to five minutes, so a couple of hundred such calls
  took the server off the air; `ORKNUX_ASYNC_REQUEST_TIMEOUT` bounds how long a
  request answered this way may stay open.
- 🔒 **A webhook body has a size limit.** An anonymous caller chose the size of
  five copies of it; `ORKNUX_WEBHOOK_MAX_BODY_SIZE` defaults to `1MB` and refuses
  anything larger with 413 before it is read.
- 🔒 **Signing in can no longer be tried without limit.** Wrong passwords are
  counted per username and per address, with a pause that doubles and then stops;
  nothing locks, and a successful sign-in clears the count.
- 📎 **The files sent into a chat are as private as the chat.** Attachments were
  checked against the workspace, so anybody who could see it could list and
  download somebody else's.
- 🔒 **A refusal no longer names the workspace it is protecting.** "You do not
  have access to workspace "frontend"" answered a question nobody may ask, and
  GraphQL reports errors with a 200, so trying every id was a script.
- 💬 **The `@` mention list appeared at the bottom of the whole editor box**
  rather than at the mention, which in the comment box put it off the window with
  only two names reachable.
- 📋 **The sort control's options did not name the field they sorted on** -
  "Newest" sorted by number and read as a date, so a correct order looked wrong
  against the times beside it.

## 0.4.0

### ✨ Added

- 🔗 **Links on an issue.** An address gets a row of its own rather than a
  sentence in the description, a GitHub one shown as `owner/repo#123` worked out
  from the address alone; only `http` and `https` are kept.
- ▶ **A run can be started again from one of its steps**, rather than only from
  the beginning: the steps ahead appear as what they were, marked carried over,
  and it refuses where that cannot honestly be done.
- 📦 **A compose file that brings up a whole Orknux**, at `deploy/compose.yaml` -
  the published images, the database, a directory and Temporal on one published
  port.


### 🐛 Fixed

- 📝 **An issue in a list read "opened by alice - 18 minutes ago" beside the time
  it last changed**, so down a correctly ordered list the times ran in no order
  at all. It shows when the issue was opened.
- 🔒 **Spring Boot 4.0.7**, which closes an unauthenticated LDAP bind on exactly
  the mechanism this product signs people in with, and a Tomcat request smuggling
  hole across the boundary people authenticate over.
- 📎 **The volume example for the server image mounted a path the image does not
  contain**, so it was created owned by root and no attachment could be written;
  move the volume to `/home/orknux` and set `ORKNUX_ATTACHMENTS_LOCATION`.

## 0.3.0

### ✨ Added

- 📝 **An issue tracker in every workspace.** Open, In progress and Closed, one
  search across titles, descriptions and labels, filters that live in the
  address, and issues carrying comments, `@` mentions and pasted screenshots.
- 🔔 **A notification bell**, beside the account menu, reporting issues you filed
  changing state, comments on issues that concern you, and your name written in
  one, across every workspace you can see.
- 📧 **Mail.** An SMTP connection holds the server details, its password
  encrypted like every other credential, and a Send Email action takes a
  recipient, subject, body, cc and reply-to.
- 🧰 **The tracker over MCP**: an assistant can list, read, open, comment on,
  label and close issues, and wait on a feed of what has happened.
- 🔐 **Internal users with passwords, and `orkx_` access tokens** for reaching the
  API and the MCP endpoint as a named person.
- 🕸 **A workflow editor that can be undone.** Undo and redo, rebindable
  keystrokes, pickers you type into, components created beside the canvas rather
  than over it, and nodes that can be turned.
- 🎙 **Voice mode says what it is doing** - listening, thinking or speaking - and
  can be interrupted mid-answer.

### 🔧 Changed

- ▶ **Publishing means something now, and this is the one to read twice.** A
  trigger, a schedule or the API runs the published copy; a workflow that was
  never published, and was running because nothing checked, will stop - publish
  it once.
- ▶ **Re-running a run repeats the graph that ran**, rather than whatever is being
  edited now.
- 🔗 **A link into the interface no longer opens in a new tab**; a modified click
  still does, because these are real links now.


### 🐛 Fixed

- 🔐 **Deleting a role a workspace depended on removed it silently**, taking
  access with it. It is refused, and names the workspaces in the way.
- 🔐 **The admin settings page was offered to anybody signed in.** Administrators
  only, as every other admin page already was.
- ✏ **"No errors", "Formatting valid" and "Schema compile healthy" were what those
  editors opened with**, before anything had been checked, and survived every edit
  after; they start as "not checked yet" now.
- 📎 **An oversized upload, or one to an installation with attachments switched
  off, answered 500 and "Internal Server Error".** Both now say what happened.
- 🕸 **The workflow editor's mapping labels could not be dragged** - the node
  beneath took the press - and a label that did move left its line behind.
- 🤖 **An agent node's output was named `reply` by a placeholder and by nothing
  else**, so the node declared nothing and nothing downstream could point at it.
- 📐 **Long pages grew instead of scrolling**, pushing the attribution bar off the
  bottom.
- 📋 **Sorting a list of issues by title failed outright**, because the query
  joined the labels and Postgres will not order a distinct select by an
  expression outside its select list.

## 0.2.0 and earlier

Not written down. The changelog starts here, which is the honest place to start
it: reconstructing releases from their commits afterwards produces something
that reads like a changelog and is nobody's account of what happened.
