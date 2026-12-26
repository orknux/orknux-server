# My GPT in Orknux

Talk to your own Codex from an [Orknux](https://orknux.ai) chat. Codex runs on
your computer, signed in with your own ChatGPT account; this carries the
messages between the two. Orknux never sees your ChatGPT sign-in, and nothing
listens on your computer: it asks your server for your messages.

The Orknux desktop app does all of this by itself, under Preferences › My GPT.
This is for a computer without it.

## Start

You need Node.js 20 or newer, and Codex, signed in:

```
npm install -g @openai/codex
codex login
```

In Orknux choose **My GPT** in a chat, send a message, and press **Make the
command**. Run it in the folder Codex should work in:

```
npx @orknux/codex https://orknux.example.com/pair/K7P-4QX
```

The link works once. After that, `npx @orknux/codex` in that folder connects
again. It stays connected while it runs.

## What it may do

Codex reads files, and asks you in the chat before anything else: **Allow**,
**Allow in this chat**, **Always allow commands like this**, **Refuse**.

| | |
| --- | --- |
| `--write` | it may also change files in the folder |
| `--read` | back to reading only |
| `--auto-review` | Codex's own reviewer decides, instead of you |
| `--ask` | back to asking you |

## Rules

*Always allow* keeps a regular expression, after you have read and changed it.
It has to match the **whole** command, and where commands are joined with `&&`,
`|` or `;`, each of them needs a match. A command that runs or writes something
it does not spell out - `$(...)`, a redirection, a script - is always asked
about, whatever the rules say. Rules work while you approve; with
`--auto-review` Codex does not ask Orknux, so they are not used.

Rules, the folder and this computer's credential are in
`~/.orknux/codex/config.json`, readable by you alone. A rule with `"then":
"ask"` always asks, and wins over every other. `ORKNUX_CODEX_DIR` puts the file
elsewhere.

## Disconnecting

Ctrl+C ends it. To take its credential away, disconnect it in Orknux under
Preferences › Connected clients.

## Tests

`npm test` runs it between a stand-in Orknux and the real `codex app-server`,
whose model is a script on the same machine, so no account is used. Without
Codex installed those tests are skipped; `ORKNUX_CODEX_REQUIRED=true` makes that
a failure.
