/**
 * The person's rules for commands: a regular expression and what to do where it matches.
 *
 * A rule is read against one command at a time, and has to match all of it. `git status && rm -rf x` is two
 * commands, so allowing the first says nothing about the second; and a command this cannot take apart with
 * certainty - a substitution, a redirection, a script - is never allowed by a rule. Every doubt ends in asking.
 */
'use strict';

const ALLOW = 'allow';
const ASK = 'ask';
const LONGEST = 4000;

/** Programs whose arguments are programs: a pattern over the first word would allow anything at all. */
const RUNNERS = new Set(['bash', 'sh', 'zsh', 'dash', 'fish', 'pwsh', 'powershell', 'cmd', 'python', 'python3', 'node', 'deno', 'bun', 'ruby', 'perl', 'php',
  'sudo', 'su', 'doas', 'env', 'xargs', 'eval', 'exec', 'nohup', 'time', 'timeout', 'ssh', 'docker', 'podman', 'kubectl', 'npx', 'uvx', 'find', 'rm', 'dd', 'curl', 'wget']);

/** The script inside `bash -lc '...'`, as Codex wraps what it runs, and whether the shell is a POSIX one; the command itself where it is not wrapped. */
function unwrap(command) {
  const text = command.trim();
  const posix = /^(?:\S*\/)?(?:bash|sh|zsh|dash)\s+-l?c\s+([\s\S]+)$/.exec(text);
  if (posix) {
    const words = wordsOf(posix[1]);
    return words !== null && words.length === 1 ? { script: words[0], posix: true } : { script: null, posix: true };
  }
  const windows = /^"?(?:[^"]*[\\/])?(?:pwsh|powershell)(?:\.exe)?"?\s+(?:-NoProfile\s+)?-Command\s+([\s\S]+)$/i.exec(text);
  if (windows) {
    const inner = windows[1].trim();
    const quoted = /^"([^"]*)"$/.exec(inner) ?? /^'([^']*)'$/.exec(inner);
    return { script: quoted ? quoted[1] : inner, posix: false };
  }
  return { script: text, posix: process.platform !== 'win32' };
}

/** The words of a string of quoted and plain parts, unquoted; null where a quote is left open. */
function wordsOf(text) {
  const words = [];
  let word = null;
  let quote = null;
  for (let at = 0; at < text.length; at += 1) {
    const c = text[at];
    if (quote === "'") {
      if (c === "'") quote = null; else word += c;
    } else if (quote === '"') {
      if (c === '"') quote = null;
      else if (c === '\\' && '"\\$`'.includes(text[at + 1] ?? '')) { word += text[at + 1]; at += 1; }
      else word += c;
    } else if (c === "'" || c === '"') {
      quote = c; word = word ?? '';
    } else if (c === '\\') {
      if (at + 1 >= text.length) return null;
      word = (word ?? '') + text[at + 1]; at += 1;
    } else if (/\s/.test(c)) {
      if (word !== null) words.push(word);
      word = null;
    } else {
      word = (word ?? '') + c;
    }
  }
  if (quote !== null) return null;
  if (word !== null) words.push(word);
  return words;
}

/**
 * The commands `command` runs, each as written; null where that cannot be said for certain. Joined by `&&`,
 * `||`, `;`, `|`, `&` or a new line they are taken apart; anything that runs or writes something not spelled
 * out - `$(...)`, backticks, `<(...)`, `>`, `<`, a group, a variable set first - is null.
 */
function commandsOf(command) {
  if (typeof command !== 'string' || command.length > LONGEST) return null;
  const { script, posix } = unwrap(command);
  if (script === null || script.trim() === '') return null;
  // Outside a POSIX shell the quoting is somebody else's, so only a plain command is taken at its word.
  if (!posix) return /[;&|`$()<>{}@%^\r\n]/.test(script) ? null : [script.trim()];
  const parts = [];
  let part = '';
  let quote = null;
  for (let at = 0; at < script.length; at += 1) {
    const c = script[at];
    if (quote === "'") {
      part += c;
      if (c === "'") quote = null;
      continue;
    }
    if (c === '`' || c === '$') return null;
    if (c === '\\') { part += c + (script[at + 1] ?? ''); at += 1; continue; }
    if (quote === '"') {
      part += c;
      if (c === '"') quote = null;
      continue;
    }
    if (c === "'" || c === '"') { quote = c; part += c; continue; }
    if ('<>(){}'.includes(c)) return null;
    // A comment hides what follows it from a reader, and `!` turns history into a command.
    if ((c === '#' || c === '!') && (part === '' || /\s$/.test(part))) return null;
    if (';&|\n'.includes(c)) {
      parts.push(part);
      part = '';
      while (';&|\n'.includes(script[at + 1] ?? 'x')) at += 1;
      continue;
    }
    part += c;
  }
  if (quote !== null) return null;
  parts.push(part);
  const commands = parts.map((one) => one.trim()).filter((one) => one !== '');
  if (commands.length === 0 || commands.some((one) => /^[A-Za-z_][A-Za-z0-9_]*=/.test(one))) return null;
  return commands;
}

/** The rule as a matcher of whole commands; null where it is not a regular expression. */
function matcher(pattern) {
  try {
    return new RegExp(`^(?:${pattern})$`, 's');
  } catch {
    return null;
  }
}

/** Why `pattern` cannot be kept as a rule, in words; null where it can. */
function refusal(pattern) {
  if (typeof pattern !== 'string' || pattern.trim() === '') return 'Write the pattern of the rule.';
  if (pattern.length > 1000) return 'The pattern is too long.';
  return matcher(pattern) === null ? 'That is not a regular expression.' : null;
}

/** ALLOW where every command is allowed by a rule and none is to be asked about; ASK otherwise. */
function decide(rules, command) {
  const commands = commandsOf(command);
  if (commands === null) return ASK;
  const usable = rules.map((rule) => ({ then: rule.then, matches: matcher(rule.pattern) })).filter((rule) => rule.matches !== null);
  const asks = usable.filter((rule) => rule.then !== ALLOW);
  const allows = usable.filter((rule) => rule.then === ALLOW);
  if (commands.some((one) => asks.some((rule) => rule.matches.test(one)))) return ASK;
  return commands.every((one) => allows.some((rule) => rule.matches.test(one))) ? ALLOW : ASK;
}

const escaped = (text) => text.replace(/[\\^$.*+?()[\]{}|]/g, '\\$&');

/** A rule to offer for commands like this one: its program and what it is told to do, or this very command where that would allow too much; null where a rule could not match it. */
function suggest(command) {
  const commands = commandsOf(command);
  if (commands === null || commands.length !== 1) return null;
  const words = commands[0].split(/\s+/);
  const program = words[0].split('/').pop();
  if (RUNNERS.has(program.replace(/\.exe$/i, '').toLowerCase()) || !/^[\w./-]+$/.test(words[0])) return escaped(commands[0]);
  const verb = words[1] !== undefined && /^[a-z][\w-]*$/.test(words[1]) ? ` ${escaped(words[1])}` : '';
  if (verb === '' && words.length > 1) return escaped(commands[0]);
  return `${escaped(words[0])}${verb}( .*)?`;
}

/** The command as a person reads it, and as their rules are matched: without the shell Codex always puts around it. */
function shown(command) { return unwrap(command).script ?? command; }

module.exports = { ALLOW, ASK, shown, commandsOf, decide, refusal, suggest };
