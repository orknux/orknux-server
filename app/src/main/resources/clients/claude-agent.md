---
version: 1
client: CLAUDE
---
# Set up Orknux in Claude Code

You are setting up the Orknux channel plugin on this computer, so the person
can talk to Claude Code from their Orknux at {{server}}. Do the steps in order,
on this machine. Ask before installing anything, and say what each command
does. Use PowerShell commands on Windows and the bash ones everywhere else.
The person gave you a pairing link of the form {{server}}/pair/ABC-DEF in the
message that sent you here; it works once and for about ten minutes, so do not
dawdle between step 3 and step 5.

## 1. Bun

The plugin runs on Bun. Check: `bun --version`. If that fails, ask the person,
then install it:

- macOS, Linux: `curl -fsSL https://bun.sh/install | bash`
- Windows (PowerShell): `powershell -c "irm bun.sh/install.ps1 | iex"`

A new terminal finds it; in this one, use the path the installer printed.

## 2. The plugin

Add Orknux's plugin marketplace (github.com/orknux/orknux-claude) and install
the plugin `orknux` from it. If `claude plugin --help` lists `marketplace` and
`install`, run:

```
claude plugin marketplace add orknux/orknux-claude
claude plugin install orknux@orknux
```

If this Claude Code has no `claude plugin` command, ask the person to type
these two lines into this session instead, one at a time:

```
/plugin marketplace add orknux/orknux-claude
/plugin install orknux@orknux
```

Check: the plugin's folder exists under
`~/.claude/plugins/cache/orknux/orknux/` (Windows:
`$HOME\.claude\plugins\cache\orknux\orknux\`).

## 3. Point it at this Orknux

Write the file `~/.claude/channels/orknux/.env` (Windows:
`$HOME\.claude\channels\orknux\.env`), creating the folders, with exactly two
lines - the server, and the pairing code from the link (the part after
`/pair/`):

```
ORKNUX_URL={{server}}
ORKNUX_TOKEN=ABC-DEF
```

On macOS and Linux make it readable only by the person: `chmod 600` it. The
plugin trades the code for a credential of its own the first time it starts
and writes that back into this file; nothing else holds it.

## 4. A way to start Claude Code with the channel

Channels are a research preview, and until Orknux's is on Anthropic's approved
list Claude Code has to be started with a development flag, and asks once per
start. Give the person one short command for it:

- macOS, Linux: create `~/.local/bin/orknux-claude` containing
  ```
  #!/bin/sh
  exec claude --dangerously-load-development-channels plugin:orknux@orknux "$@"
  ```
  make it executable, and check `~/.local/bin` is on PATH (say so if not).
- Windows: add to the person's PowerShell profile (`$PROFILE`, creating it if
  missing):
  ```
  function orknux-claude { claude --dangerously-load-development-channels plugin:orknux@orknux @args }
  ```

## 5. Tell the person what is left

Say, in this order:

1. Leave this session, and start Claude Code with `orknux-claude` from now on
   (a new terminal on Windows, so the profile is read).
2. Confirm the warning Claude Code shows about the development channel.
3. Within half a minute, Orknux shows Claude Code as connected; then pick
   **My Claude Code** in a chat there.
4. If more than ten minutes pass before the first start, the pairing code runs
   out: make a new pairing link in Orknux ({{server}}, Preferences ›
   Connected clients › Connect a client) and paste it into the new session,
   or put its code into the .env file in place of the old one.

## If it does not connect

Run the plugin by hand, in a terminal:

- macOS, Linux: `bun "$(ls -d ~/.claude/plugins/cache/orknux/orknux/*/dist/server.js | tail -1)"`
- Windows: `bun (Get-ChildItem "$HOME\.claude\plugins\cache\orknux\orknux\*\dist\server.js" | Select-Object -Last 1).FullName`

If it prints something, that is the cause. If it stays silent and Orknux shows
Claude Code as connected, everything works and Claude Code is not starting it:
start Claude Code with `orknux-claude` from that same terminal. Stop it with
Ctrl+C.
