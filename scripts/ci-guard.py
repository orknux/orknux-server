#!/usr/bin/env python3
"""Pre-merge collision and hygiene guard for orknux-server (#109).

Parallel pull requests collide on shared registries in ways each branch never
sees on its own: duplicate OrknuxTools registrations, colliding Flyway
migration numbers, duplicate test class names, stray committed screenshots,
and unresolved git conflict markers. Running this guard before Maven builds
lets CI fail in seconds instead of minutes.

Zero external dependencies (Python 3 stdlib only). Each check is a pure
function over a repository root so scripts/test-ci-guard.py can exercise every
failure and edge case against temporary fixture trees.
"""

from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys
from collections import defaultdict
from pathlib import Path
from typing import Iterable

MCP_DIR = Path("app/src/main/kotlin/io/mszymanski/orknux/server/mcp")
MIGRATION_ROOT = Path("app/src/main/resources/db/migration")
MIGRATION_ENGINES = ("postgresql", "sqlite")

CONST_RE = re.compile(
    r"""(?:^|[^\w])(?:const\s+)?val\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?::\s*String\s*)?=\s*"([^"]+)" """,
    re.VERBOSE,
)
TOOL_SPEC_RE = re.compile(r"\bToolSpec\s*\(")
VALUE_EXPR_RE = re.compile(r"""^(?:"([^"]+)"|([A-Za-z_][A-Za-z0-9_.]*))$""")
NAMED_NAME_ARG_RE = re.compile(
    r"""^name\s*=\s*(?:"([^"]+)"|([A-Za-z_][A-Za-z0-9_.]*))$"""
)


def extract_call_args(text: str, open_paren_end: int) -> list[str]:
    """Extract top-level comma-separated arguments starting right after '('."""
    args: list[str] = []
    buf: list[str] = []
    depth = 1
    i = open_paren_end
    n = len(text)
    in_string = False
    in_raw_string = False
    while i < n and depth > 0:
        ch = text[i]
        if in_raw_string:
            if text.startswith('"""', i):
                buf.append('"""')
                i += 3
                in_raw_string = False
            else:
                buf.append(ch)
                i += 1
            continue
        if in_string:
            buf.append(ch)
            if ch == "\\" and i + 1 < n:
                buf.append(text[i + 1])
                i += 2
                continue
            if ch == '"':
                in_string = False
            i += 1
            continue
        if text.startswith('"""', i):
            buf.append('"""')
            i += 3
            in_raw_string = True
            continue
        if ch == '"':
            buf.append(ch)
            i += 1
            in_string = True
            continue
        if ch in "([{":
            depth += 1
            buf.append(ch)
        elif ch in ")]}":
            depth -= 1
            if depth == 0:
                arg = "".join(buf).strip()
                if arg:
                    args.append(arg)
                break
            buf.append(ch)
        elif ch == "," and depth == 1:
            args.append("".join(buf).strip())
            buf = []
        else:
            buf.append(ch)
        i += 1
    return args


def resolve_tool_spec_name(
    args: list[str],
    local_consts: dict[str, str],
    qualified_consts: dict[str, str],
    global_consts: dict[str, str],
) -> str | None:
    """Resolve the tool name from named `name = ...` at any position, or positional arg 0."""
    for arg in args:
        nm = NAMED_NAME_ARG_RE.match(arg)
        if nm:
            literal, ident = nm.group(1), nm.group(2)
            if literal is not None:
                return literal
            return (
                local_consts.get(ident)
                or qualified_consts.get(ident)
                or global_consts.get(ident)
            )
    if args and "=" not in args[0]:
        vm = VALUE_EXPR_RE.match(args[0])
        if vm:
            literal, ident = vm.group(1), vm.group(2)
            if literal is not None:
                return literal
            return (
                local_consts.get(ident)
                or qualified_consts.get(ident)
                or global_consts.get(ident)
            )
    return None
MIGRATION_RE = re.compile(r"^V([0-9]+(?:[._][0-9]+)*)__.+\.sql$")
TEST_CLASS_RE = re.compile(
    r"(?m)^(?:(?:public|internal|open|abstract|final)\s+)*class\s+([A-Za-z_][A-Za-z0-9_]*Test)\b"
)
SHOT_RE = re.compile(r"(^|/)(?:\.shots|suite/shots)/[^/]+\.png$")
CONFLICT_MARKERS = (
    (re.compile(r"^<{7}(?: |$)"), "<<<<<<<"),
    (re.compile(r"^={7}$"), "======="),
    (re.compile(r"^>{7}(?: |$)"), ">>>>>>>"),
)


def strip_kotlin_comments(text: str) -> str:
    """Replace // and /* ... */ comments with spaces while preserving newlines."""
    out: list[str] = []
    i = 0
    n = len(text)
    in_string = False
    in_raw_string = False
    while i < n:
        ch = text[i]
        if in_raw_string:
            if text.startswith('"""', i):
                out.append('"""')
                i += 3
                in_raw_string = False
            else:
                out.append(ch)
                i += 1
            continue
        if in_string:
            out.append(ch)
            if ch == "\\" and i + 1 < n:
                out.append(text[i + 1])
                i += 2
                continue
            if ch == '"':
                in_string = False
            i += 1
            continue
        if text.startswith('"""', i):
            out.append('"""')
            i += 3
            in_raw_string = True
            continue
        if ch == '"':
            out.append(ch)
            i += 1
            in_string = True
            continue
        if text.startswith("//", i):
            while i < n and text[i] != "\n":
                out.append(" ")
                i += 1
            continue
        if text.startswith("/*", i):
            depth = 1
            out.append("  ")
            i += 2
            while i < n and depth > 0:
                if text.startswith("/*", i):
                    depth += 1
                    out.append("  ")
                    i += 2
                elif text.startswith("*/", i):
                    depth -= 1
                    out.append("  ")
                    i += 2
                else:
                    out.append("\n" if text[i] == "\n" else " ")
                    i += 1
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def check_duplicate_orknux_tools(root: Path) -> tuple[list[str], int]:
    """Fail if two ToolSpec registrations in server/mcp share the same tool name."""
    mcp_dir = root / MCP_DIR
    if not mcp_dir.is_dir():
        return [], 0

    kt_files = sorted(mcp_dir.glob("*.kt"))
    stripped_by_file: dict[Path, str] = {}
    local_consts: dict[Path, dict[str, str]] = {}
    qualified_consts: dict[str, str] = {}
    global_consts: dict[str, str] = {}

    for path in kt_files:
        text = strip_kotlin_comments(path.read_text(encoding="utf-8", errors="replace"))
        stripped_by_file[path] = text
        consts: dict[str, str] = {}
        stem = path.stem
        for m in CONST_RE.finditer(text):
            consts[m.group(1)] = m.group(2)
            qualified_consts[f"{stem}.{m.group(1)}"] = m.group(2)
            global_consts.setdefault(m.group(1), m.group(2))
        local_consts[path] = consts

    locations: dict[str, list[str]] = defaultdict(list)
    for path in kt_files:
        text = stripped_by_file[path]
        rel = path.relative_to(root).as_posix()
        consts = local_consts[path]
        for m in TOOL_SPEC_RE.finditer(text):
            args = extract_call_args(text, m.end())
            name = resolve_tool_spec_name(
                args, consts, qualified_consts, global_consts
            )
            if not name:
                continue
            line = text.count("\n", 0, m.start()) + 1
            locations[name].append(f"{rel}:{line}")

    problems: list[str] = []
    for name in sorted(locations):
        locs = locations[name]
        if len(locs) > 1:
            problems.append(
                f"duplicate OrknuxTools registration '{name}' at {', '.join(locs)}"
            )
    return problems, len(locations)


def check_flyway_migrations(root: Path) -> tuple[list[str], dict[str, int]]:
    """Fail if two Flyway migrations in the same engine directory share a version."""
    problems: list[str] = []
    counts: dict[str, int] = {}
    for engine in MIGRATION_ENGINES:
        mig_dir = root / MIGRATION_ROOT / engine
        if not mig_dir.is_dir():
            counts[engine] = 0
            continue
        by_version: dict[tuple[int, ...], list[str]] = defaultdict(list)
        for path in sorted(mig_dir.glob("V*.sql")):
            m = MIGRATION_RE.match(path.name)
            if not m:
                continue
            version_key = tuple(int(part) for part in re.split(r"[._]", m.group(1)))
            by_version[version_key].append(path.relative_to(root).as_posix())
        counts[engine] = len(by_version)
        for version_key in sorted(by_version):
            paths = by_version[version_key]
            if len(paths) > 1:
                ver_str = ".".join(str(p) for p in version_key)
                problems.append(
                    f"colliding Flyway {engine} migration V{ver_str}: {', '.join(paths)}"
                )
    return problems, counts


def check_duplicate_test_classes(root: Path) -> tuple[list[str], int]:
    """Fail if two Kotlin test files declare the same top-level *Test class name."""
    test_roots: list[Path] = []
    app_test = root / "app/src/test/kotlin"
    if app_test.is_dir():
        test_roots.append(app_test)
    modules_dir = root / "modules"
    if modules_dir.is_dir():
        for candidate in sorted(modules_dir.glob("*/src/test/kotlin")):
            if candidate.is_dir():
                test_roots.append(candidate)

    by_class: dict[str, list[str]] = defaultdict(list)
    by_filename: dict[str, list[str]] = defaultdict(list)
    for test_root in test_roots:
        for path in sorted(test_root.rglob("*.kt")):
            rel = path.relative_to(root).as_posix()
            if path.name.endswith("Test.kt"):
                by_filename[path.name].append(rel)
            text = strip_kotlin_comments(
                path.read_text(encoding="utf-8", errors="replace")
            )
            for m in TEST_CLASS_RE.finditer(text):
                line = text.count("\n", 0, m.start()) + 1
                by_class[m.group(1)].append(f"{rel}:{line}")

    problems: list[str] = []
    seen_pairs: set[tuple[str, ...]] = set()
    for cls in sorted(by_class):
        locs = by_class[cls]
        if len(locs) > 1:
            problems.append(
                f"duplicate test class '{cls}' declared at {', '.join(locs)}"
            )
            seen_pairs.add(tuple(loc.split(":", 1)[0] for loc in locs))
    for fn in sorted(by_filename):
        paths = by_filename[fn]
        if len(paths) > 1 and tuple(paths) not in seen_pairs:
            problems.append(
                f"duplicate test file name '{fn}' at {', '.join(paths)}"
            )
    return problems, len(by_class)


def list_tracked_files(root: Path) -> list[str]:
    """Return git-tracked paths relative to root (NUL-delimited, unquoted), or walk files if not a git repo."""
    if (root / ".git").exists():
        res = subprocess.run(
            ["git", "ls-files", "-z"],
            cwd=root,
            capture_output=True,
            check=True,
        )
        return [
            raw.decode("utf-8", errors="surrogateescape")
            for raw in res.stdout.split(b"\x00")
            if raw
        ]
    tracked: list[str] = []
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = [
            d for d in dirnames if d not in {".git", "target", "node_modules"}
        ]
        for fn in filenames:
            tracked.append(Path(dirpath, fn).relative_to(root).as_posix())
    return sorted(tracked)


def check_stray_shots(tracked_files: Iterable[str]) -> list[str]:
    """Fail if any .shots/*.png or suite/shots/*.png is tracked in git."""
    problems: list[str] = []
    for rel in tracked_files:
        if SHOT_RE.search(rel):
            problems.append(
                f"stray screenshot committed: {rel} - remove it and keep .shots/ out of git"
            )
    return problems


def check_conflict_markers(root: Path, tracked_files: Iterable[str]) -> list[str]:
    """Fail if any tracked text file contains unresolved git conflict markers."""
    problems: list[str] = []
    for rel in tracked_files:
        path = root / rel
        if not path.is_file():
            continue
        data = path.read_bytes()
        if b"\x00" in data:
            continue
        text = data.decode("utf-8", errors="replace")
        for idx, line in enumerate(text.splitlines(), start=1):
            for regex, marker in CONFLICT_MARKERS:
                if regex.match(line):
                    problems.append(
                        f"unresolved conflict marker ({marker}) at {rel}:{idx}"
                    )
                    break
    return problems


def run_guards(root: Path, tracked_files: list[str] | None = None) -> dict[str, object]:
    files = tracked_files if tracked_files is not None else list_tracked_files(root)
    tool_problems, tool_count = check_duplicate_orknux_tools(root)
    migration_problems, migration_counts = check_flyway_migrations(root)
    test_problems, test_count = check_duplicate_test_classes(root)
    shot_problems = check_stray_shots(files)
    conflict_problems = check_conflict_markers(root, files)
    return {
        "counts": {
            "orknux_tools": tool_count,
            "migrations": migration_counts,
            "test_classes": test_count,
        },
        "guards": {
            "orknux_tools": tool_problems,
            "flyway_migrations": migration_problems,
            "test_classes": test_problems,
            "stray_screenshots": shot_problems,
            "conflict_markers": conflict_problems,
        },
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--root",
        type=Path,
        default=Path("."),
        help="Repository root to check (defaults to current working directory).",
    )
    args = parser.parse_args(argv)
    result = run_guards(args.root.resolve())
    guards: dict[str, list[str]] = result["guards"]  # type: ignore[assignment]
    counts: dict[str, object] = result["counts"]  # type: ignore[assignment]

    total = 0
    for name, problems in guards.items():
        if not problems:
            continue
        total += len(problems)
        print(f"ci-guard: {name}:", file=sys.stderr)
        for problem in problems:
            print(f"  - {problem}", file=sys.stderr)

    if total == 0:
        migs: dict[str, int] = counts["migrations"]  # type: ignore[assignment]
        print(
            "ci-guard: all guards pass "
            f"({counts['orknux_tools']} OrknuxTools specs, "
            f"{migs.get('postgresql', 0)} PG + {migs.get('sqlite', 0)} SQLite migrations, "
            f"{counts['test_classes']} test classes, "
            "no stray screenshots, no conflict markers)."
        )
        return 0

    noun = "problem" if total == 1 else "problems"
    print(f"ci-guard: FAIL - {total} {noun} found.", file=sys.stderr)
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
